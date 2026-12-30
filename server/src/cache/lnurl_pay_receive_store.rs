//! LUD-12/18 payer data for LNURL-pay receives, kept in Redis until it expires (see
//! docs/lnurl_pay.md).
//!
//! A record is reserved before barkd is asked for an invoice, finalized with that invoice, and
//! made ready when the recipient's mailbox delivers the forwarded VTXOs. An Ark payment the payer
//! reports (`reportMethod=vtxo`) gets an `awaiting_report` record at the callback instead. It
//! becomes ready once the payer has reported the VTXOs its payment created and the mailbox has
//! delivered exactly those, in either order. The app lists ready records until they expire.
//!
//! Every key expires on its own, so nothing needs cleaning up:
//! - a reservation waiting for barkd's invoice, and its place in the quota: `RESERVATION_TTL`;
//! - a record waiting for its payment or its report, and its place in the quota: `CORRELATION_TTL`
//!   after its callback;
//! - a ready record: `READY_TTL` after its callback;
//! - a report URL's token: `READY_TTL` after the callback, so the same report sent again is still
//!   accepted while the record is listed;
//! - the VTXOs a report named: `CORRELATION_TTL` after the callback while waiting, extended to
//!   `READY_TTL` once the delivery matches, so an unmatched report's bindings expire with its record;
//! - a mailbox delivery the worker stored, the records its scan checked, and its place among the
//!   deliveries kept for a late report: `CORRELATION_TTL` after the worker first saw it. Only
//!   records created before it can match it, so none of them still waits by then.
//!
//! A recipient's indexes (sorted sets of record IDs) expire a full window after their last write,
//! so they outlive every record in them, and drop members past their window when written.
//!
//! Changes that touch several keys run as Lua scripts, so each is atomic. Dragonfly runs a script
//! only on the keys it declares, so each script takes every key it touches in KEYS. Times and
//! scores are this server's clock in milliseconds; keys get relative TTLs, so Redis's own clock
//! doesn't need to agree with it.

use std::{collections::HashSet, sync::LazyLock};

use anyhow::{Context, anyhow};
use base64::Engine;
use bitcoin::hashes::{Hash, sha256};
use chrono::{DateTime, Duration, Utc};
use deadpool_redis::redis::Script;
use rand::Rng;
use uuid::Uuid;

use super::{keyspace::RedisKey, redis_client::RedisClient};
use crate::types::{LnurlPayReceiveMetadata, LnurlPayReceivePayerData, LnurlPayReceiveTarget};

/// How long a reservation may wait for barkd's invoice.
const RESERVATION_TTL: Duration = Duration::minutes(2);
/// LNURL-pay invoices are paid right away; a payment after this arrives without metadata.
pub(crate) const CORRELATION_TTL: Duration = Duration::hours(1);
/// How long the app can list a ready record, from its callback. Never extended.
const READY_TTL: Duration = Duration::days(7);
/// Public callbacks would otherwise grow one recipient's barkd lookups without bound.
pub(crate) const MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT: usize = 128;
/// Random bytes in a report URL's token: well over the 128 bits the design asks for.
const REPORT_TOKEN_BYTES: usize = 32;

/// Takes a place in the recipient's quota and stores a new record.
/// KEYS: active quota, record, [awaiting_report index, report token].
/// ARGV: now, quota, record ID, place expires at, record TTL, index TTL, token TTL, then the
/// record's fields and values.
static RESERVE: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local unpack = table.unpack or unpack
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then
  return 0
end
redis.call('ZADD', KEYS[1], ARGV[4], ARGV[3])
redis.call('PEXPIRE', KEYS[1], ARGV[6])
redis.call('HSET', KEYS[2], unpack(ARGV, 8))
redis.call('PEXPIRE', KEYS[2], ARGV[5])
if #KEYS == 4 then
  redis.call('ZADD', KEYS[3], ARGV[1], ARGV[3])
  redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', tonumber(ARGV[1]) - tonumber(ARGV[6]))
  redis.call('PEXPIRE', KEYS[3], ARGV[6])
  redis.call('SET', KEYS[4], ARGV[3])
  redis.call('PEXPIRE', KEYS[4], ARGV[7])
end
return 1
",
    )
});

/// Binds barkd's invoice to a reservation that hasn't expired.
/// KEYS: record, active quota, awaiting_payment index.
/// ARGV: record ID, recipient, now, reservation TTL, correlation TTL, ready TTL, invoice expires
/// at, invoice, payment hash.
static FINALIZE: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local r = redis.call('HMGET', KEYS[1], 'recipient', 'state', 'created_ms')
if r[1] ~= ARGV[2] or r[2] ~= 'awaiting_invoice' then
  return 'inactive'
end
local created = tonumber(r[3])
local now = tonumber(ARGV[3])
if now >= created + tonumber(ARGV[4]) then
  return 'inactive'
end
-- A later reservation may already have pruned its place and taken the freed slot.
if not redis.call('ZSCORE', KEYS[2], ARGV[1]) then
  return 'inactive'
end
if tonumber(ARGV[7]) > created + tonumber(ARGV[6]) then
  return 'outlives'
end
local window_end = created + tonumber(ARGV[5])
redis.call('HSET', KEYS[1], 'state', 'awaiting_payment', 'invoice', ARGV[8], 'payment_hash', ARGV[9])
redis.call('PEXPIRE', KEYS[1], math.max(1, window_end - now))
redis.call('ZADD', KEYS[2], window_end, ARGV[1])
redis.call('PEXPIRE', KEYS[2], ARGV[5])
redis.call('ZADD', KEYS[3], created, ARGV[1])
redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', now - tonumber(ARGV[5]))
redis.call('PEXPIRE', KEYS[3], ARGV[5])
return 'ok'
",
    )
});

/// KEYS: record, active quota. ARGV: record ID.
static DELETE_RESERVATION: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
if redis.call('HGET', KEYS[1], 'state') ~= 'awaiting_invoice' then
  return 0
end
redis.call('DEL', KEYS[1])
redis.call('ZREM', KEYS[2], ARGV[1])
return 1
",
    )
});

/// Whether a delivery could match a record: the recipient has one waiting, or the worker stored
/// this delivery before (a replay). KEYS: active quota, observation. ARGV: now.
static MAY_CORRELATE: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
if redis.call('ZCOUNT', KEYS[1], '(' .. ARGV[1], '+inf') > 0 then
  return 1
end
return redis.call('EXISTS', KEYS[2])
",
    )
});

/// Stores a delivery unless this checkpoint already has one, and returns the stored one.
/// KEYS: observation. ARGV: now, TTL, output VTXO IDs, ancestor VTXO IDs, delivered amount.
static STORE_OBSERVATION: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
if redis.call('EXISTS', KEYS[1]) == 0 then
  redis.call('HSET', KEYS[1], 'first_seen_ms', ARGV[1], 'output_vtxo_ids', ARGV[3],
    'ancestor_vtxo_ids', ARGV[4], 'delivered_amount_sat', ARGV[5])
  redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
return redis.call('HMGET', KEYS[1], 'first_seen_ms', 'output_vtxo_ids', 'ancestor_vtxo_ids',
  'delivered_amount_sat', 'metadata_id')
",
    )
});

/// KEYS: observation, kept index. ARGV: kept member, Ark address, now, correlation TTL.
static KEEP_FOR_REPORT: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local o = redis.call('HMGET', KEYS[1], 'first_seen_ms', 'metadata_id')
if not o[1] or o[2] then
  return 0
end
redis.call('HSET', KEYS[1], 'kept_ark_address', ARGV[2])
redis.call('ZADD', KEYS[2], o[1], ARGV[1])
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', tonumber(ARGV[3]) - tonumber(ARGV[4]))
redis.call('PEXPIRE', KEYS[2], ARGV[4])
return 1
",
    )
});

/// Records a report once: the first report for a record binds each VTXO it names, unless another
/// record's report named it first. Bindings live for the record's correlation window and are
/// extended to `READY_TTL` when `MARK_READY` matches the delivery.
/// KEYS: record, then each reported VTXO's binding.
/// ARGV: record ID, reported VTXO IDs (sorted JSON), now, correlation TTL.
static RECORD_REPORT: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local r = redis.call('HMGET', KEYS[1], 'state', 'created_ms', 'reported_vtxo_ids')
if not r[1] then
  return 'unknown'
end
if r[3] then
  if r[3] == ARGV[2] then
    return 'same'
  end
  return 'conflict'
end
local created = tonumber(r[2])
if r[1] ~= 'awaiting_report' or tonumber(ARGV[3]) >= created + tonumber(ARGV[4]) then
  return 'unknown'
end
for i = 2, #KEYS do
  local holder = redis.call('GET', KEYS[i])
  if holder and holder ~= ARGV[1] then
    return 'conflict'
  end
end
local ttl = math.max(1, created + tonumber(ARGV[4]) - tonumber(ARGV[3]))
for i = 2, #KEYS do
  redis.call('SET', KEYS[i], ARGV[1], 'PX', ttl)
end
redis.call('HSET', KEYS[1], 'reported_vtxo_ids', ARGV[2])
return 'recorded'
",
    )
});

/// Makes a record ready for a delivery and binds the delivery to it, so neither matches again.
/// Returns the record's payer data and comment, or nil when the record can't take this delivery.
/// KEYS: record, observation, active quota, awaiting_payment, awaiting_report, ready, kept, then
/// each output VTXO's reported-VTXO binding (extended when `awaiting_report` becomes ready).
/// ARGV: record ID, recipient, output VTXO IDs (sorted JSON), delivered sats, delivered msats,
/// now, correlation TTL, ready TTL, the observation's kept member.
static MARK_READY: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local r = redis.call('HMGET', KEYS[1], 'recipient', 'state', 'created_ms', 'amount_msat',
  'reported_vtxo_ids')
if r[1] ~= ARGV[2] then
  return false
end
local created = tonumber(r[3])
local now = tonumber(ARGV[6])
if now >= created + tonumber(ARGV[7]) then
  return false
end
if r[2] == 'awaiting_report' then
  if r[5] ~= ARGV[3] or r[4] ~= ARGV[5] then
    return false
  end
elseif r[2] ~= 'awaiting_payment' then
  return false
end
local o = redis.call('HMGET', KEYS[2], 'output_vtxo_ids', 'delivered_amount_sat', 'metadata_id')
if o[1] ~= ARGV[3] or o[2] ~= ARGV[4] or (o[3] and o[3] ~= ARGV[1]) then
  return false
end
local ready_ttl = math.max(1, created + tonumber(ARGV[8]) - now)
redis.call('HSET', KEYS[1], 'state', 'ready', 'amount_msat', ARGV[5], 'target_vtxo_ids', ARGV[3])
redis.call('HDEL', KEYS[1], 'invoice', 'payment_hash')
redis.call('PEXPIRE', KEYS[1], ready_ttl)
if r[2] == 'awaiting_report' then
  for i = 8, #KEYS do
    redis.call('SET', KEYS[i], ARGV[1], 'PX', ready_ttl)
  end
end
redis.call('ZREM', KEYS[3], ARGV[1])
redis.call('ZREM', KEYS[4], ARGV[1])
redis.call('ZREM', KEYS[5], ARGV[1])
redis.call('ZADD', KEYS[6], created, ARGV[1])
redis.call('ZREMRANGEBYSCORE', KEYS[6], '-inf', now - tonumber(ARGV[8]))
redis.call('PEXPIRE', KEYS[6], ARGV[8])
redis.call('HSET', KEYS[2], 'metadata_id', ARGV[1])
redis.call('ZREM', KEYS[7], ARGV[9])
return redis.call('HMGET', KEYS[1], 'payer_data', 'comment')
",
    )
});

/// Records one page of a delivery's scan and says whether records remain unchecked. Pending,
/// failed-lookup and expired records rotate with the page while the retry flag keeps the mailbox
/// checkpoint from advancing after the pass. A page that makes the match ambiguous records
/// nothing, so a replay checks it again and finds the ambiguity again.
/// KEYS: observation, checked, awaiting_payment index.
/// ARGV: now, correlation TTL, matched record ID or '', '1' to retry, then the checked IDs.
static FINISH_PAGE: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local unpack = table.unpack or unpack
local o = redis.call('HMGET', KEYS[1], 'first_seen_ms', 'metadata_id', 'matched_metadata_id',
  'requires_retry')
if not o[1] or o[2] then
  return {'gone', 0, '', 0}
end
local first_seen = tonumber(o[1])
local window_start = tonumber(ARGV[1]) - tonumber(ARGV[2])
local function active(id)
  local created = redis.call('ZSCORE', KEYS[3], id)
  return created and tonumber(created) > window_start and tonumber(created) <= first_seen
end
local existing = o[3]
if existing == '' or (existing and not active(existing)) then
  existing = false
end
local matched = ARGV[3]
if matched == '' or not active(matched) then
  matched = false
end
if existing and matched and existing ~= matched then
  return {'several', 0, '', 0}
end
matched = existing or matched
if #ARGV > 4 then
  redis.call('SADD', KEYS[2], unpack(ARGV, 5))
  redis.call('PEXPIRE', KEYS[2], math.max(1, first_seen + tonumber(ARGV[2]) - tonumber(ARGV[1])))
end
local retry = o[4] == '1' or ARGV[4] == '1'
redis.call('HSET', KEYS[1], 'matched_metadata_id', matched or '', 'requires_retry',
  retry and '1' or '0')
local has_more = 0
for _, id in ipairs(redis.call('ZRANGEBYSCORE', KEYS[3], '(' .. window_start, first_seen)) do
  if redis.call('SISMEMBER', KEYS[2], id) == 0 then
    has_more = 1
    break
  end
end
return {'ok', has_more, matched or '', retry and 1 or 0}
",
    )
});

/// KEYS: observation, checked.
static RESET_SCAN: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
redis.call('DEL', KEYS[2])
if redis.call('EXISTS', KEYS[1]) == 1 then
  redis.call('HSET', KEYS[1], 'matched_metadata_id', '', 'requires_retry', '0')
end
return 1
",
    )
});

/// KEYS: observation, checked, kept index. ARGV: the observation's kept member.
static DELETE_OBSERVATION: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
if redis.call('HGET', KEYS[1], 'metadata_id') then
  return 0
end
redis.call('DEL', KEYS[1], KEYS[2])
redis.call('ZREM', KEYS[3], ARGV[1])
return 1
",
    )
});

/// Returns up to `limit + 1` `(record_id, created_ms)` pairs from the ready index, newest first,
/// strictly after `(cursor_ms, cursor_id)` when a cursor is given.
/// KEYS: ready index.
/// ARGV: min_exclusive_ms, limit, cursor_ms or '', cursor_id or ''.
static LIST_READY_PAGE: LazyLock<Script> = LazyLock::new(|| {
    Script::new(
        r"
local min_score = '(' .. ARGV[1]
local limit = tonumber(ARGV[2])
local need = limit + 1
if ARGV[3] == '' then
  return redis.call('ZREVRANGEBYSCORE', KEYS[1], '+inf', min_score, 'WITHSCORES', 'LIMIT', 0, need)
end
local cursor_ms = tonumber(ARGV[3])
local cursor_id = ARGV[4]
if cursor_ms <= tonumber(ARGV[1]) then
  return {}
end
local out = {}
local same = redis.call('ZREVRANGEBYSCORE', KEYS[1], ARGV[3], ARGV[3])
for _, id in ipairs(same) do
  if id < cursor_id then
    out[#out + 1] = id
    out[#out + 1] = ARGV[3]
    if #out >= need * 2 then
      return out
    end
  end
end
local remaining = need - (#out / 2)
if remaining > 0 then
  local older = redis.call('ZREVRANGEBYSCORE', KEYS[1], '(' .. ARGV[3], min_score, 'WITHSCORES',
    'LIMIT', 0, remaining)
  for i = 1, #older do
    out[#out + 1] = older[i]
  end
end
return out
",
    )
});

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LiveCorrelation {
    pub metadata_id: Uuid,
    pub invoice: String,
    pub payment_hash: String,
    pub amount_msat: u64,
    pub ark_address: String,
}

#[derive(Debug)]
pub enum CorrelationCandidate {
    Live(LiveCorrelation),
    /// Expired, or matched another delivery, since the page was listed.
    Gone {
        metadata_id: Uuid,
    },
}

impl CorrelationCandidate {
    pub fn metadata_id(&self) -> Uuid {
        match self {
            Self::Live(correlation) => correlation.metadata_id,
            Self::Gone { metadata_id } => *metadata_id,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CorrelationPageState {
    pub has_more: bool,
    pub matched_metadata_id: Option<Uuid>,
    pub requires_retry: bool,
}

/// One mailbox Arkoor delivery the worker stored, named by its recipient's mailbox checkpoint.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArkoorObservation {
    recipient: String,
    mailbox_id: String,
    checkpoint: i64,
    pub output_vtxo_ids: Vec<String>,
    pub delivered_amount_sat: u64,
    /// When the worker first stored this delivery; a replay keeps it.
    pub first_seen_at: DateTime<Utc>,
    /// The record this delivery made ready, on a replay.
    pub metadata_id: Option<Uuid>,
}

impl ArkoorObservation {
    pub fn checkpoint(&self) -> i64 {
        self.checkpoint
    }

    fn key(&self) -> RedisKey {
        RedisKey::lnurl_pay_receive_observation(
            &self.recipient,
            "observation",
            &self.mailbox_id,
            self.checkpoint,
        )
    }

    fn checked_key(&self) -> RedisKey {
        RedisKey::lnurl_pay_receive_observation(
            &self.recipient,
            "checked",
            &self.mailbox_id,
            self.checkpoint,
        )
    }

    /// Its member in the recipient's `kept` index.
    fn kept_member(&self) -> String {
        format!("{}:{}", self.mailbox_id, self.checkpoint)
    }
}

/// A record waiting for its payer's report, as the mailbox worker matches a delivery against it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReportCandidate {
    pub metadata_id: Uuid,
    pub amount_msat: u64,
    pub ark_address: String,
    /// What the payer reported, sorted. `None` until the report comes.
    pub reported_vtxo_ids: Option<Vec<String>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReportOutcome {
    /// Recorded, or the same report again.
    Accepted,
    /// No such report URL, or its record can no longer be matched.
    Unknown,
    /// The record already has a different report, or another record has one of these VTXOs.
    Conflict,
}

/// What a ready record tells its recipient besides the amount.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ReadyPayerData {
    pub payer_data: Option<LnurlPayReceivePayerData>,
    pub comment: Option<String>,
}

/// Exact integer range of IEEE-754 double, matching Redis ZSET and Lua scores.
const MAX_CURSOR_MS: i64 = (1_i64 << 53) - 1;

/// Positional cursor into a recipient's ready index, ordered newest first.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadyListCursor {
    created_ms: i64,
    id: Uuid,
}

impl ReadyListCursor {
    pub fn parse(raw: &str) -> Option<Self> {
        let (created_ms, id_str) = raw.split_once(':')?;
        let created_ms: i64 = created_ms.parse().ok()?;
        if !(0..=MAX_CURSOR_MS).contains(&created_ms) {
            return None;
        }
        let id = Uuid::parse_str(id_str).ok()?;
        if id.to_string() != id_str {
            return None;
        }
        Some(Self { created_ms, id })
    }

    pub fn encode(&self) -> String {
        format!("{}:{}", self.created_ms, self.id)
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ReadyListPage {
    pub items: Vec<LnurlPayReceiveMetadata>,
    pub next_cursor: Option<String>,
}

#[derive(Clone, Copy)]
enum Index {
    /// Records that count towards the quota, scored by when their place expires.
    Active,
    /// Records waiting for a forwarded payment, scored by their callback time.
    AwaitingPayment,
    /// Records waiting for a reported Ark payment, scored by their callback time.
    AwaitingReport,
    /// Ready records, scored by their callback time.
    Ready,
    /// Deliveries kept for a late report (`<mailbox_id>:<checkpoint>`), scored by when the worker
    /// first saw them.
    Kept,
}

fn index(recipient: &str, index: Index) -> RedisKey {
    let name = match index {
        Index::Active => "active",
        Index::AwaitingPayment => "awaiting_payment",
        Index::AwaitingReport => "awaiting_report",
        Index::Ready => "ready",
        Index::Kept => "kept",
    };
    RedisKey::lnurl_pay_receive_index(recipient, name)
}

fn record_key(id: Uuid) -> RedisKey {
    RedisKey::lnurl_pay_receive_record(&id)
}

/// The report URL is a capability, so only its token's hash is stored.
fn report_token_key(token: &str) -> RedisKey {
    RedisKey::lnurl_pay_receive_report_token(&sha256::Hash::hash(token.as_bytes()).to_string())
}

fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

fn ms(duration: Duration) -> String {
    duration.num_milliseconds().to_string()
}

fn parse_payer_data(value: Option<String>) -> anyhow::Result<Option<LnurlPayReceivePayerData>> {
    value
        .map(|value| serde_json::from_str(&value).context("stored payer data is invalid"))
        .transpose()
}

/// A stored record, as far as reports need it.
struct ReportedRecord {
    recipient: String,
    state: String,
    created_ms: i64,
    amount_msat: u64,
    ark_address: Option<String>,
    target_vtxo_ids: Option<String>,
}

#[derive(Clone)]
pub struct LnurlPayReceiveStore {
    client: RedisClient,
}

impl LnurlPayReceiveStore {
    pub fn new(client: RedisClient) -> Self {
        Self { client }
    }

    /// Reserves a correlation slot before barkd issues an invoice. `None` when the recipient
    /// already has the maximum number of pending records.
    pub async fn reserve(
        &self,
        recipient: &str,
        amount_msat: u64,
        payer_data: Option<LnurlPayReceivePayerData>,
        comment: Option<String>,
        ark_address: &str,
    ) -> anyhow::Result<Option<Uuid>> {
        let id = Uuid::new_v4();
        let now = now_ms();
        let mut args = vec![
            now.to_string(),
            MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT.to_string(),
            id.to_string(),
            (now + RESERVATION_TTL.num_milliseconds()).to_string(),
            ms(RESERVATION_TTL),
            ms(CORRELATION_TTL),
            String::new(),
        ];
        args.extend(new_record(
            recipient,
            "awaiting_invoice",
            now,
            amount_msat,
            payer_data.as_ref(),
            comment,
            ark_address,
        )?);
        let reserved: i64 = self
            .client
            .run_script(
                &RESERVE,
                &[&index(recipient, Index::Active), &record_key(id)],
                &args,
            )
            .await?;
        Ok((reserved == 1).then_some(id))
    }

    /// Returns the report token and the internal record ID for a separate verification URL.
    /// `None` when the recipient already has the maximum number of pending records.
    pub async fn reserve_report(
        &self,
        recipient: &str,
        amount_msat: u64,
        payer_data: Option<LnurlPayReceivePayerData>,
        comment: Option<String>,
        ark_address: &str,
    ) -> anyhow::Result<Option<(String, Uuid)>> {
        let id = Uuid::new_v4();
        let now = now_ms();
        let mut token = [0u8; REPORT_TOKEN_BYTES];
        rand::rng().fill_bytes(&mut token);
        let token = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(token);
        let mut args = vec![
            now.to_string(),
            MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT.to_string(),
            id.to_string(),
            (now + CORRELATION_TTL.num_milliseconds()).to_string(),
            ms(CORRELATION_TTL),
            ms(CORRELATION_TTL),
            ms(READY_TTL),
        ];
        args.extend(new_record(
            recipient,
            "awaiting_report",
            now,
            amount_msat,
            payer_data.as_ref(),
            comment,
            ark_address,
        )?);
        let reserved: i64 = self
            .client
            .run_script(
                &RESERVE,
                &[
                    &index(recipient, Index::Active),
                    &record_key(id),
                    &index(recipient, Index::AwaitingReport),
                    &report_token_key(&token),
                ],
                &args,
            )
            .await?;
        Ok((reserved == 1).then_some((token, id)))
    }

    /// Binds barkd's invoice to a reservation, which then waits for the payment.
    pub async fn finalize(
        &self,
        id: Uuid,
        recipient: &str,
        invoice: &str,
        payment_hash: &str,
        invoice_expires_at: DateTime<Utc>,
    ) -> anyhow::Result<()> {
        let outcome: String = self
            .client
            .run_script(
                &FINALIZE,
                &[
                    &record_key(id),
                    &index(recipient, Index::Active),
                    &index(recipient, Index::AwaitingPayment),
                ],
                &[
                    id.to_string(),
                    recipient.to_string(),
                    now_ms().to_string(),
                    ms(RESERVATION_TTL),
                    ms(CORRELATION_TTL),
                    ms(READY_TTL),
                    invoice_expires_at.timestamp_millis().to_string(),
                    invoice.to_string(),
                    payment_hash.to_string(),
                ],
            )
            .await?;
        match outcome.as_str() {
            "ok" => Ok(()),
            "outlives" => anyhow::bail!("barkd invoice outlives receive metadata retention"),
            _ => anyhow::bail!("LNURL-pay receive reservation is no longer active"),
        }
    }

    pub async fn delete_reservation(&self, id: Uuid, recipient: &str) -> anyhow::Result<bool> {
        let deleted: i64 = self
            .client
            .run_script(
                &DELETE_RESERVATION,
                &[&record_key(id), &index(recipient, Index::Active)],
                &[id.to_string()],
            )
            .await?;
        Ok(deleted == 1)
    }

    pub async fn has_capacity(&self, recipient: &str) -> anyhow::Result<bool> {
        let active = self
            .client
            .zcount_above(&index(recipient, Index::Active), now_ms())
            .await?;
        Ok(active < MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT)
    }

    /// Whether a mailbox delivery could match anything: the recipient has a record waiting, or
    /// this checkpoint's delivery was stored before. Spares every other delivery the writes.
    pub async fn may_correlate(
        &self,
        recipient: &str,
        mailbox_id: &str,
        checkpoint: i64,
    ) -> anyhow::Result<bool> {
        let observation = RedisKey::lnurl_pay_receive_observation(
            recipient,
            "observation",
            mailbox_id,
            checkpoint,
        );
        let found: i64 = self
            .client
            .run_script(
                &MAY_CORRELATE,
                &[&index(recipient, Index::Active), &observation],
                &[now_ms().to_string()],
            )
            .await?;
        Ok(found == 1)
    }

    /// Stores one mailbox Arkoor delivery, or returns the one already stored for this checkpoint.
    pub async fn store_arkoor_observation(
        &self,
        recipient: &str,
        mailbox_id: &str,
        mailbox_checkpoint: i64,
        output_vtxo_ids: &[String],
        ancestor_vtxo_ids: &[String],
        delivered_amount_sat: u64,
    ) -> anyhow::Result<ArkoorObservation> {
        let outputs = serde_json::to_string(output_vtxo_ids)?;
        let ancestors = serde_json::to_string(ancestor_vtxo_ids)?;
        let key = RedisKey::lnurl_pay_receive_observation(
            recipient,
            "observation",
            mailbox_id,
            mailbox_checkpoint,
        );
        let stored: Vec<Option<String>> = self
            .client
            .run_script(
                &STORE_OBSERVATION,
                &[&key],
                &[
                    now_ms().to_string(),
                    ms(CORRELATION_TTL),
                    outputs.clone(),
                    ancestors.clone(),
                    delivered_amount_sat.to_string(),
                ],
            )
            .await?;
        let [
            first_seen_ms,
            stored_outputs,
            stored_ancestors,
            stored_amount,
            metadata_id,
        ]: [Option<String>; 5] = stored
            .try_into()
            .map_err(|_| anyhow!("unexpected Ark observation reply"))?;
        if stored_outputs.as_deref() != Some(outputs.as_str())
            || stored_ancestors.as_deref() != Some(ancestors.as_str())
            || stored_amount != Some(delivered_amount_sat.to_string())
        {
            anyhow::bail!("mailbox checkpoint is already bound to a different Ark observation");
        }
        Ok(ArkoorObservation {
            recipient: recipient.to_string(),
            mailbox_id: mailbox_id.to_string(),
            checkpoint: mailbox_checkpoint,
            output_vtxo_ids: output_vtxo_ids.to_vec(),
            delivered_amount_sat,
            first_seen_at: parse_ms(first_seen_ms.as_deref())?,
            metadata_id: metadata_id.as_deref().map(Uuid::parse_str).transpose()?,
        })
    }

    /// Whether the stored delivery can still match a record: not expired, and not bound to one.
    async fn is_unbound(&self, observation: &ArkoorObservation) -> anyhow::Result<bool> {
        let [row] = self
            .client
            .hmget_each(&[observation.key()], &["first_seen_ms", "metadata_id"])
            .await?
            .try_into()
            .map_err(|_| anyhow!("unexpected Ark observation reply"))?;
        Ok(matches!(row.as_slice(), [Some(_), None]))
    }

    /// The records waiting for a report that this observation could be the payment for: the
    /// recipient's, created before the delivery and still matchable.
    pub async fn list_report_candidates(
        &self,
        observation: &ArkoorObservation,
    ) -> anyhow::Result<Vec<ReportCandidate>> {
        if !self.is_unbound(observation).await? {
            return Ok(Vec::new());
        }
        let ids = self
            .waiting_ids(
                observation,
                Index::AwaitingReport,
                Some(MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT),
            )
            .await?;
        let keys: Vec<RedisKey> = ids.iter().copied().map(record_key).collect();
        let rows = self
            .client
            .hmget_each(
                &keys,
                &["state", "amount_msat", "ark_address", "reported_vtxo_ids"],
            )
            .await?;
        let mut candidates = Vec::with_capacity(ids.len());
        for (metadata_id, row) in ids.into_iter().zip(rows) {
            let [state, amount_msat, ark_address, reported]: [Option<String>; 4] =
                row.try_into()
                    .map_err(|_| anyhow!("unexpected record reply"))?;
            // Expired since it was listed, or ready already.
            if state.as_deref() != Some("awaiting_report") {
                continue;
            }
            candidates.push(ReportCandidate {
                metadata_id,
                amount_msat: parse_u64(amount_msat.as_deref())?,
                ark_address: ark_address.context("reported record has no Ark address")?,
                reported_vtxo_ids: reported
                    .map(|reported| serde_json::from_str(&reported))
                    .transpose()
                    .context("stored report is invalid")?,
            });
        }
        Ok(candidates)
    }

    /// Keeps a delivery that fits a record still waiting for its report after the mailbox moves
    /// on, for as long as a record could still match it.
    pub async fn keep_arkoor_observation_for_report(
        &self,
        observation: &ArkoorObservation,
        ark_address: &str,
    ) -> anyhow::Result<()> {
        let kept: i64 = self
            .client
            .run_script(
                &KEEP_FOR_REPORT,
                &[
                    &observation.key(),
                    &index(&observation.recipient, Index::Kept),
                ],
                &[
                    observation.kept_member(),
                    ark_address.to_string(),
                    now_ms().to_string(),
                    ms(CORRELATION_TTL),
                ],
            )
            .await?;
        if kept != 1 {
            anyhow::bail!("Ark observation disappeared before it could be kept for a report");
        }
        Ok(())
    }

    /// Records the VTXOs a payer reported for the record behind `token`, sorted, then binds a
    /// delivery the mailbox worker kept for it, if it has already come.
    pub async fn record_report(
        &self,
        token: &str,
        vtxo_ids: &[String],
    ) -> anyhow::Result<ReportOutcome> {
        if vtxo_ids.is_empty() {
            anyhow::bail!("a report names at least one VTXO");
        }
        let Some(id) = self
            .client
            .get::<Option<String>>(&report_token_key(token))
            .await?
        else {
            return Ok(ReportOutcome::Unknown);
        };
        let id = Uuid::parse_str(&id).context("stored report token names no record")?;
        let Some(record) = self.reported_record(id).await? else {
            return Ok(ReportOutcome::Unknown);
        };
        let reported = serde_json::to_string(vtxo_ids)?;
        let record_key = record_key(id);
        let bindings: Vec<RedisKey> = vtxo_ids
            .iter()
            .map(|vtxo_id| RedisKey::lnurl_pay_receive_reported_vtxo(&record.recipient, vtxo_id))
            .collect();
        let keys: Vec<&RedisKey> = std::iter::once(&record_key).chain(&bindings).collect();
        let outcome: String = self
            .client
            .run_script(
                &RECORD_REPORT,
                &keys,
                &[
                    id.to_string(),
                    reported.clone(),
                    now_ms().to_string(),
                    ms(CORRELATION_TTL),
                ],
            )
            .await?;
        match outcome.as_str() {
            "unknown" => return Ok(ReportOutcome::Unknown),
            "conflict" => return Ok(ReportOutcome::Conflict),
            // The same report again, as when the payer didn't get the first response.
            "same" if record.state != "awaiting_report" => return Ok(ReportOutcome::Accepted),
            "same" | "recorded" => {}
            _ => anyhow::bail!("unexpected report outcome"),
        }

        // The report is stored first: a worker keeping the delivery right now checks the records
        // again afterwards, so one of the two always sees the other.
        self.bind_kept_observation(id, &record, &reported).await?;
        Ok(ReportOutcome::Accepted)
    }

    /// Only MARK_READY binds the reported outputs to a matching mailbox delivery. Hash its
    /// sorted output list so a checkout gets one stable reference without the raw VTXO IDs.
    pub async fn reported_settlement(
        &self,
        id: Uuid,
    ) -> anyhow::Result<Option<(String, Option<String>)>> {
        let Some(record) = self.reported_record(id).await? else {
            return Ok(None);
        };
        let address = record
            .ark_address
            .context("reported record has no Ark address")?;
        let reference = match record.state.as_str() {
            "awaiting_report" => None,
            "ready" => {
                let ids = record
                    .target_vtxo_ids
                    .context("ready record has no outputs")?;
                Some(sha256::Hash::hash(ids.as_bytes()).to_string())
            }
            _ => anyhow::bail!("unexpected reported record state"),
        };
        Ok(Some((address, reference)))
    }

    async fn reported_record(&self, id: Uuid) -> anyhow::Result<Option<ReportedRecord>> {
        let [row] = self
            .client
            .hmget_each(
                &[record_key(id)],
                &[
                    "recipient",
                    "state",
                    "created_ms",
                    "amount_msat",
                    "ark_address",
                    "target_vtxo_ids",
                ],
            )
            .await?
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        let [
            recipient,
            state,
            created_ms,
            amount_msat,
            ark_address,
            target_vtxo_ids,
        ]: [Option<String>; 6] = row
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        let (Some(recipient), Some(state)) = (recipient, state) else {
            return Ok(None);
        };
        Ok(Some(ReportedRecord {
            recipient,
            state,
            created_ms: parse_i64(created_ms.as_deref())?,
            amount_msat: parse_u64(amount_msat.as_deref())?,
            ark_address,
            target_vtxo_ids,
        }))
    }

    /// Makes a reported record ready for a delivery the mailbox worker kept because the report
    /// hadn't come yet. Its push went out without payer data; the app lists the record instead.
    /// Only a delivery seen after the record's callback can be its payment, as for the worker's
    /// own match.
    async fn bind_kept_observation(
        &self,
        metadata_id: Uuid,
        record: &ReportedRecord,
        reported: &str,
    ) -> anyhow::Result<()> {
        let members = self
            .client
            .zrangebyscore_from(&index(&record.recipient, Index::Kept), record.created_ms)
            .await?;
        let observations: Vec<(String, i64)> = members
            .iter()
            .filter_map(|member| {
                let (mailbox_id, checkpoint) = member.rsplit_once(':')?;
                Some((mailbox_id.to_string(), checkpoint.parse().ok()?))
            })
            .collect();
        let keys: Vec<RedisKey> = observations
            .iter()
            .map(|(mailbox_id, checkpoint)| {
                RedisKey::lnurl_pay_receive_observation(
                    &record.recipient,
                    "observation",
                    mailbox_id,
                    *checkpoint,
                )
            })
            .collect();
        let rows = self
            .client
            .hmget_each(
                &keys,
                &[
                    "first_seen_ms",
                    "output_vtxo_ids",
                    "delivered_amount_sat",
                    "kept_ark_address",
                    "metadata_id",
                ],
            )
            .await?;
        for ((mailbox_id, checkpoint), row) in observations.into_iter().zip(rows) {
            let [first_seen_ms, outputs, delivered, kept_ark_address, bound]: [Option<String>; 5] =
                row.try_into()
                    .map_err(|_| anyhow!("unexpected Ark observation reply"))?;
            let (Some(first_seen_ms), Some(outputs), Some(delivered)) =
                (first_seen_ms, outputs, delivered)
            else {
                continue;
            };
            let delivered_amount_sat = parse_u64(Some(&delivered))?;
            if bound.is_some()
                || outputs != reported
                || kept_ark_address.is_none()
                || kept_ark_address != record.ark_address
                || delivered_amount_sat.checked_mul(1000) != Some(record.amount_msat)
            {
                continue;
            }
            let observation = ArkoorObservation {
                recipient: record.recipient.clone(),
                mailbox_id,
                checkpoint,
                output_vtxo_ids: serde_json::from_str(&outputs)
                    .context("stored Ark observation is invalid")?,
                delivered_amount_sat,
                first_seen_at: parse_ms(Some(&first_seen_ms))?,
                metadata_id: None,
            };
            self.mark_ready(metadata_id, &observation).await?;
            return Ok(());
        }
        Ok(())
    }

    /// One page of the recipient's pending records this observation's scan hasn't checked yet,
    /// newest first.
    pub async fn list_unchecked_correlations(
        &self,
        observation: &ArkoorObservation,
        limit: usize,
    ) -> anyhow::Result<Vec<CorrelationCandidate>> {
        if !self.is_unbound(observation).await? {
            return Ok(Vec::new());
        }
        let checked: HashSet<String> = self
            .client
            .smembers(&observation.checked_key())
            .await?
            .into_iter()
            .collect();
        let ids: Vec<Uuid> = self
            .waiting_ids(observation, Index::AwaitingPayment, None)
            .await?
            .into_iter()
            .filter(|id| !checked.contains(&id.to_string()))
            .take(limit)
            .collect();
        let keys: Vec<RedisKey> = ids.iter().copied().map(record_key).collect();
        let rows = self
            .client
            .hmget_each(
                &keys,
                &[
                    "state",
                    "invoice",
                    "payment_hash",
                    "amount_msat",
                    "ark_address",
                ],
            )
            .await?;
        ids.into_iter()
            .zip(rows)
            .map(|(metadata_id, row)| {
                let [state, invoice, payment_hash, amount_msat, ark_address]: [Option<String>; 5] =
                    row.try_into()
                        .map_err(|_| anyhow!("unexpected record reply"))?;
                if state.as_deref() != Some("awaiting_payment") {
                    return Ok(CorrelationCandidate::Gone { metadata_id });
                }
                Ok(CorrelationCandidate::Live(LiveCorrelation {
                    metadata_id,
                    invoice: invoice.context("pending record has no invoice")?,
                    payment_hash: payment_hash.context("pending record has no payment hash")?,
                    amount_msat: parse_u64(amount_msat.as_deref())?,
                    ark_address: ark_address.context("pending record has no Ark address")?,
                }))
            })
            .collect()
    }

    /// The recipient's records in `waiting` created before the delivery and still in their
    /// correlation window, newest first.
    async fn waiting_ids(
        &self,
        observation: &ArkoorObservation,
        waiting: Index,
        limit: Option<usize>,
    ) -> anyhow::Result<Vec<Uuid>> {
        self.client
            .zrevrangebyscore(
                &index(&observation.recipient, waiting),
                observation.first_seen_at.timestamp_millis(),
                now_ms() - CORRELATION_TTL.num_milliseconds(),
                limit,
            )
            .await?
            .iter()
            .map(|id| Uuid::parse_str(id).context("index names an invalid record"))
            .collect()
    }

    /// Records one scan page and reports whether this observation has more candidates.
    pub async fn finish_correlation_page(
        &self,
        observation: &ArkoorObservation,
        checked_metadata_ids: &[Uuid],
        matched_metadata_id: Option<Uuid>,
        requires_retry: bool,
    ) -> anyhow::Result<CorrelationPageState> {
        let mut args = vec![
            now_ms().to_string(),
            ms(CORRELATION_TTL),
            matched_metadata_id
                .map(|id| id.to_string())
                .unwrap_or_default(),
            if requires_retry { "1" } else { "0" }.to_string(),
        ];
        args.extend(checked_metadata_ids.iter().map(Uuid::to_string));
        let (status, has_more, matched, retry): (String, i64, String, i64) = self
            .client
            .run_script(
                &FINISH_PAGE,
                &[
                    &observation.key(),
                    &observation.checked_key(),
                    &index(&observation.recipient, Index::AwaitingPayment),
                ],
                &args,
            )
            .await?;
        match status.as_str() {
            "ok" => {}
            "several" => {
                anyhow::bail!("mailbox Ark observation matched several LNURL-pay receives")
            }
            _ => anyhow::bail!("Ark observation disappeared during correlation"),
        }
        Ok(CorrelationPageState {
            has_more: has_more == 1,
            matched_metadata_id: (!matched.is_empty())
                .then(|| Uuid::parse_str(&matched))
                .transpose()?,
            requires_retry: retry == 1,
        })
    }

    /// Starts this observation's scan over, for a retry after a pending or failed lookup.
    pub async fn reset_correlation_scan(
        &self,
        observation: &ArkoorObservation,
    ) -> anyhow::Result<()> {
        let _: i64 = self
            .client
            .run_script(
                &RESET_SCAN,
                &[&observation.key(), &observation.checked_key()],
                &[],
            )
            .await?;
        Ok(())
    }

    /// Makes a record ready for the delivered outputs and binds the delivery to it, so a replay of
    /// the mailbox message finds it bound. Returns the record's payer data and comment, or `None`
    /// when the record can no longer be matched (its correlation window closed).
    pub async fn mark_ready(
        &self,
        metadata_id: Uuid,
        observation: &ArkoorObservation,
    ) -> anyhow::Result<Option<ReadyPayerData>> {
        if observation.output_vtxo_ids.is_empty() {
            return Err(anyhow!("Ark output target must not be empty"));
        }
        // The recipient received the forwarded amount, after barkd's fee.
        let delivered_amount_msat = observation
            .delivered_amount_sat
            .checked_mul(1000)
            .context("delivered Ark amount is too large")?;
        let recipient = &observation.recipient;
        let record_k = record_key(metadata_id);
        let observation_k = observation.key();
        let active_k = index(recipient, Index::Active);
        let awaiting_payment_k = index(recipient, Index::AwaitingPayment);
        let awaiting_report_k = index(recipient, Index::AwaitingReport);
        let ready_k = index(recipient, Index::Ready);
        let kept_k = index(recipient, Index::Kept);
        let reported_vtxos: Vec<RedisKey> = observation
            .output_vtxo_ids
            .iter()
            .map(|vtxo_id| RedisKey::lnurl_pay_receive_reported_vtxo(recipient, vtxo_id))
            .collect();
        let mut keys: Vec<&RedisKey> = vec![
            &record_k,
            &observation_k,
            &active_k,
            &awaiting_payment_k,
            &awaiting_report_k,
            &ready_k,
            &kept_k,
        ];
        keys.extend(&reported_vtxos);
        let ready: Option<(Option<String>, Option<String>)> = self
            .client
            .run_script(
                &MARK_READY,
                &keys,
                &[
                    metadata_id.to_string(),
                    recipient.clone(),
                    serde_json::to_string(&observation.output_vtxo_ids)?,
                    observation.delivered_amount_sat.to_string(),
                    delivered_amount_msat.to_string(),
                    now_ms().to_string(),
                    ms(CORRELATION_TTL),
                    ms(READY_TTL),
                    observation.kept_member(),
                ],
            )
            .await?;
        ready
            .map(|(payer_data, comment)| {
                Ok(ReadyPayerData {
                    payer_data: parse_payer_data(payer_data)?,
                    comment,
                })
            })
            .transpose()
    }

    /// A ready record's payer data and comment, for a replayed delivery it was made ready with.
    /// `None` once it has expired.
    pub async fn ready_payer_data(
        &self,
        metadata_id: Uuid,
    ) -> anyhow::Result<Option<ReadyPayerData>> {
        let [row] = self
            .client
            .hmget_each(
                &[record_key(metadata_id)],
                &["state", "payer_data", "comment"],
            )
            .await?
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        let [state, payer_data, comment]: [Option<String>; 3] = row
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        if state.as_deref() != Some("ready") {
            return Ok(None);
        }
        Ok(Some(ReadyPayerData {
            payer_data: parse_payer_data(payer_data)?,
            comment,
        }))
    }

    /// Drops an observation that matched no record. `false` when a record already holds it.
    pub async fn delete_arkoor_observation(
        &self,
        observation: &ArkoorObservation,
    ) -> anyhow::Result<bool> {
        let deleted: i64 = self
            .client
            .run_script(
                &DELETE_OBSERVATION,
                &[
                    &observation.key(),
                    &observation.checked_key(),
                    &index(&observation.recipient, Index::Kept),
                ],
                &[observation.kept_member()],
            )
            .await?;
        Ok(deleted == 1)
    }

    /// One page of the recipient's ready records that haven't expired, newest first.
    pub async fn list_ready(
        &self,
        recipient: &str,
        limit: usize,
        cursor: Option<&ReadyListCursor>,
    ) -> anyhow::Result<ReadyListPage> {
        if limit == 0 {
            return Ok(ReadyListPage::default());
        }
        let (cursor_ms, cursor_id) = match cursor {
            Some(cursor) => (cursor.created_ms.to_string(), cursor.id.to_string()),
            None => (String::new(), String::new()),
        };
        let entries: Vec<String> = self
            .client
            .run_script(
                &LIST_READY_PAGE,
                &[&index(recipient, Index::Ready)],
                &[
                    (now_ms() - READY_TTL.num_milliseconds()).to_string(),
                    limit.to_string(),
                    cursor_ms,
                    cursor_id,
                ],
            )
            .await?;
        if entries.len() % 2 != 0 {
            anyhow::bail!("unexpected ready index reply");
        }
        let mut pairs: Vec<(Uuid, i64)> = entries
            .chunks_exact(2)
            .map(|pair| {
                let id =
                    Uuid::parse_str(&pair[0]).context("ready index names an invalid record")?;
                let created_ms: i64 = pair[1]
                    .parse()
                    .context("ready index has an invalid score")?;
                Ok((id, created_ms))
            })
            .collect::<anyhow::Result<Vec<_>>>()?;
        let has_more = pairs.len() > limit;
        pairs.truncate(limit);
        let next_cursor = has_more
            .then(|| {
                pairs.last().map(|(id, created_ms)| {
                    ReadyListCursor {
                        created_ms: *created_ms,
                        id: *id,
                    }
                    .encode()
                })
            })
            .flatten();
        let keys: Vec<RedisKey> = pairs.iter().map(|(id, _)| record_key(*id)).collect();
        let rows = self
            .client
            .hmget_each(
                &keys,
                &[
                    "state",
                    "amount_msat",
                    "target_vtxo_ids",
                    "payer_data",
                    "comment",
                ],
            )
            .await?;
        let mut items = Vec::with_capacity(rows.len());
        for row in rows {
            let [state, amount_msat, target, payer_data, comment]: [Option<String>; 5] = row
                .try_into()
                .map_err(|_| anyhow!("unexpected record reply"))?;
            // Expired since it was listed.
            if state.as_deref() != Some("ready") {
                continue;
            }
            let vtxo_ids = serde_json::from_str(&target.context("ready record has no target")?)
                .context("stored target is invalid")?;
            items.push(LnurlPayReceiveMetadata {
                amount_sat: parse_u64(amount_msat.as_deref())? / 1000,
                target: LnurlPayReceiveTarget::ArkOutputVtxos { vtxo_ids },
                payer_data: parse_payer_data(payer_data)?,
                comment,
            });
        }
        Ok(ReadyListPage { items, next_cursor })
    }
}

/// A new record's fields and values, for `RESERVE`.
fn new_record(
    recipient: &str,
    state: &str,
    created_ms: i64,
    amount_msat: u64,
    payer_data: Option<&LnurlPayReceivePayerData>,
    comment: Option<String>,
    ark_address: &str,
) -> anyhow::Result<Vec<String>> {
    let mut fields = vec![
        "recipient".to_string(),
        recipient.to_string(),
        "state".to_string(),
        state.to_string(),
        "created_ms".to_string(),
        created_ms.to_string(),
        "amount_msat".to_string(),
        amount_msat.to_string(),
        "ark_address".to_string(),
        ark_address.to_string(),
    ];
    if let Some(payer_data) = payer_data {
        fields.push("payer_data".to_string());
        fields.push(serde_json::to_string(payer_data)?);
    }
    if let Some(comment) = comment {
        fields.push("comment".to_string());
        fields.push(comment);
    }
    Ok(fields)
}

fn parse_i64(value: Option<&str>) -> anyhow::Result<i64> {
    value
        .context("stored number is missing")?
        .parse()
        .context("stored number is invalid")
}

fn parse_u64(value: Option<&str>) -> anyhow::Result<u64> {
    value
        .context("stored amount is missing")?
        .parse()
        .context("stored amount is invalid")
}

fn parse_ms(value: Option<&str>) -> anyhow::Result<DateTime<Utc>> {
    DateTime::from_timestamp_millis(parse_i64(value)?).context("stored time is out of range")
}

#[cfg(test)]
impl LnurlPayReceiveStore {
    async fn raw(&self) -> anyhow::Result<deadpool_redis::Connection> {
        self.client.raw_connection().await
    }

    /// The recipient's records and their states, oldest first.
    pub async fn states_for_test(&self, recipient: &str) -> anyhow::Result<Vec<(Uuid, String)>> {
        let mut ids = Vec::new();
        for kind in [Index::Active, Index::Ready] {
            ids.extend(
                self.client
                    .zrangebyscore_from(&index(recipient, kind), i64::MIN)
                    .await?,
            );
        }
        let ids = ids
            .iter()
            .map(|id| Ok(Uuid::parse_str(id)?))
            .collect::<anyhow::Result<Vec<_>>>()?;
        let keys: Vec<RedisKey> = ids.iter().copied().map(record_key).collect();
        let rows = self
            .client
            .hmget_each(&keys, &["created_ms", "state"])
            .await?;
        let mut states = Vec::new();
        for (id, row) in ids.into_iter().zip(rows) {
            if let [Some(created_ms), Some(state)] = row.as_slice() {
                states.push((created_ms.parse::<i64>()?, id, state.clone()));
            }
        }
        states.sort();
        Ok(states
            .into_iter()
            .map(|(_, id, state)| (id, state))
            .collect())
    }

    pub async fn payer_data_and_comment_for_test(
        &self,
        id: Uuid,
    ) -> anyhow::Result<ReadyPayerData> {
        let [row] = self
            .client
            .hmget_each(&[record_key(id)], &["payer_data", "comment"])
            .await?
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        let [payer_data, comment]: [Option<String>; 2] = row
            .try_into()
            .map_err(|_| anyhow!("unexpected record reply"))?;
        Ok(ReadyPayerData {
            payer_data: parse_payer_data(payer_data)?,
            comment,
        })
    }

    /// How long the record has left, in milliseconds.
    pub async fn record_ttl_for_test(&self, id: Uuid) -> anyhow::Result<i64> {
        Ok(deadpool_redis::redis::cmd("PTTL")
            .arg(record_key(id).as_str())
            .query_async(&mut self.raw().await?)
            .await?)
    }

    /// How long the delivery the worker stored for `checkpoint` has left, in milliseconds.
    pub async fn observation_ttl_for_test(
        &self,
        recipient: &str,
        mailbox_id: &str,
        checkpoint: i64,
    ) -> anyhow::Result<i64> {
        let key = RedisKey::lnurl_pay_receive_observation(
            recipient,
            "observation",
            mailbox_id,
            checkpoint,
        );
        Ok(deadpool_redis::redis::cmd("PTTL")
            .arg(key.as_str())
            .query_async(&mut self.raw().await?)
            .await?)
    }

    /// Lets the record expire now, as its TTL would.
    pub async fn expire_for_test(&self, id: Uuid) -> anyhow::Result<()> {
        let _: i64 = deadpool_redis::redis::cmd("PEXPIRE")
            .arg(record_key(id).as_str())
            .arg(1)
            .query_async(&mut self.raw().await?)
            .await?;
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        Ok(())
    }

    /// Lets a reservation's place in the quota expire now; the next reservation prunes it.
    pub async fn expire_quota_place_for_test(
        &self,
        recipient: &str,
        id: Uuid,
    ) -> anyhow::Result<()> {
        use deadpool_redis::redis::AsyncCommands;
        let _: i64 = self
            .raw()
            .await?
            .zadd(index(recipient, Index::Active).as_str(), id.to_string(), 0)
            .await?;
        Ok(())
    }

    /// Replaces one of a record's fields and returns what it held.
    pub async fn swap_field_for_test(
        &self,
        id: Uuid,
        field: &str,
        value: &str,
    ) -> anyhow::Result<Option<String>> {
        let mut connection = self.raw().await?;
        let key = record_key(id);
        let previous: Option<String> = deadpool_redis::redis::cmd("HGET")
            .arg(key.as_str())
            .arg(field)
            .query_async(&mut connection)
            .await?;
        let _: i64 = deadpool_redis::redis::cmd("HSET")
            .arg(key.as_str())
            .arg(field)
            .arg(value)
            .query_async(&mut connection)
            .await?;
        Ok(previous)
    }

    /// Moves the recipient's records and deliveries `seconds` into the past, together, so a
    /// delivery stays later than the records it can match.
    pub async fn backdate_for_test(&self, recipient: &str, seconds: i64) -> anyhow::Result<()> {
        use deadpool_redis::redis::{AsyncCommands, cmd};
        let delta = seconds * 1000;
        let mut connection = self.raw().await?;
        for (id, _) in self.states_for_test(recipient).await? {
            let _: i64 = connection
                .hincr(record_key(id).as_str(), "created_ms", -delta)
                .await?;
            for kind in [Index::AwaitingPayment, Index::AwaitingReport, Index::Ready] {
                let key = index(recipient, kind);
                let score: Option<f64> = connection.zscore(key.as_str(), id.to_string()).await?;
                if score.is_some() {
                    let _: f64 = connection
                        .zincr(key.as_str(), id.to_string(), -delta)
                        .await?;
                }
            }
        }
        let pattern = RedisKey::lnurl_pay_receive_observation(recipient, "observation", "*", 0);
        let pattern = pattern.as_str().trim_end_matches(":0");
        let observations: Vec<String> = cmd("KEYS")
            .arg(format!("{pattern}:*"))
            .query_async(&mut connection)
            .await?;
        for key in observations {
            let _: i64 = connection.hincr(&key, "first_seen_ms", -delta).await?;
        }
        let kept = index(recipient, Index::Kept);
        let members: Vec<String> = connection.zrange(kept.as_str(), 0, -1).await?;
        for member in members {
            let _: f64 = connection.zincr(kept.as_str(), member, -delta).await?;
        }
        Ok(())
    }

    /// How long a reported VTXO binding has left, in milliseconds.
    pub async fn reported_vtxo_ttl_for_test(
        &self,
        recipient: &str,
        vtxo_id: &str,
    ) -> anyhow::Result<i64> {
        let key = RedisKey::lnurl_pay_receive_reported_vtxo(recipient, vtxo_id);
        Ok(deadpool_redis::redis::cmd("PTTL")
            .arg(key.as_str())
            .query_async(&mut self.raw().await?)
            .await?)
    }

    /// A ready record for `recipient`, as if a forwarded payment had matched it.
    pub async fn insert_ready_for_test(&self, recipient: &str) -> anyhow::Result<Uuid> {
        self.insert_ready_at_for_test(recipient, now_ms(), &format!("{}:0", "11".repeat(32)))
            .await
    }

    /// A ready record at a specific callback timestamp and output VTXO ID.
    pub async fn insert_ready_at_for_test(
        &self,
        recipient: &str,
        created_ms: i64,
        vtxo_id: &str,
    ) -> anyhow::Result<Uuid> {
        use deadpool_redis::redis::AsyncCommands;
        let id = Uuid::new_v4();
        let mut connection = self.raw().await?;
        let mut fields = new_record(
            recipient,
            "ready",
            created_ms,
            1_000_000,
            None,
            Some("test comment".to_string()),
            "",
        )?;
        fields.extend([
            "target_vtxo_ids".to_string(),
            serde_json::to_string(&[vtxo_id])?,
        ]);
        let pairs: Vec<(String, String)> = fields
            .chunks(2)
            .map(|pair| (pair[0].clone(), pair[1].clone()))
            .collect();
        let _: () = connection
            .hset_multiple(record_key(id).as_str(), &pairs)
            .await?;
        let _: i64 = connection
            .zadd(
                index(recipient, Index::Ready).as_str(),
                id.to_string(),
                created_ms,
            )
            .await?;
        Ok(id)
    }
}
