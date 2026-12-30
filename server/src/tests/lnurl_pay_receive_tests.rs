//! LUD-12/18 receive metadata on barkd-forwarded and payer-reported payments: the LNURL-pay
//! endpoint stores it, the mailbox worker matches the delivery to it, and the app lists it until
//! it expires.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use ark::{Address, ProtocolEncoding, Vtxo, VtxoId, test_util::VTXO_VECTORS, vtxo::Full};
use async_trait::async_trait;
use axum::Router;
use axum::body::Body;
use axum::http::{self, Request, StatusCode};
use bitcoin::hashes::{Hash, sha256};
use chrono::Utc;
use http_body_util::BodyExt;
use lightning_invoice::Bolt11Invoice;
use serde_json::{Value, json};
use server_rpc::protos::mailbox_server::{ArkoorMessage, MailboxMessage, mailbox_message::Message};
use tokio::sync::mpsc::UnboundedReceiver;
use tokio_util::sync::CancellationToken;
use tower::ServiceExt;
use uuid::Uuid;

use crate::{
    AppState,
    barkd_client::{
        ForwardedArkDestination, ForwardedReceiveHistory, ForwardedReceiveStatus,
        ForwardingInvoice, ForwardingInvoiceProvider,
    },
    cache::lnurl_pay_receive_store::{
        ArkoorObservation, CorrelationCandidate, LnurlPayReceiveStore,
        MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT,
    },
    config::Config,
    db::{
        mailbox_authorization_repo::MailboxAuthorizationRepository,
        push_token_repo::PushTokenRepository,
    },
    mailbox_worker::{MailboxSessionContext, process_mailbox_message},
    push::PushNotificationData,
    tests::common::{
        TestDbGuard, TestUser, create_test_user, setup_test_app_with_push, test_invoice,
    },
    types::PushProvider,
};

const AMOUNT_MSAT: u64 = 10_000_000;
const PAYER_DATA: &str = r#"{"name":"Alice Payer","identifier":"Alice@Example.com"}"#;
const COMMENT: &str = "Thanks for the coffee";
const MAILBOX_ID: &str = "deadbeef";
const HOUR_MS: i64 = 60 * 60 * 1000;
const DAY_MS: i64 = 24 * HOUR_MS;

/// barkd: one forwarding invoice, and the receive movement it reports for that invoice.
struct ForwardingBarkd {
    invoice: Option<String>,
    history: Mutex<Option<ForwardedReceiveHistory>>,
    invoice_calls: Mutex<u32>,
}

impl ForwardingBarkd {
    fn new(invoice: Option<String>) -> Arc<Self> {
        Arc::new(Self {
            invoice,
            history: Mutex::new(None),
            invoice_calls: Mutex::new(0),
        })
    }

    fn report(&self, history: ForwardedReceiveHistory) {
        *self.history.lock().unwrap() = Some(history);
    }

    fn invoice_calls(&self) -> u32 {
        *self.invoice_calls.lock().unwrap()
    }
}

#[async_trait]
impl ForwardingInvoiceProvider for ForwardingBarkd {
    async fn check_readiness(&self) -> anyhow::Result<()> {
        Ok(())
    }

    async fn create_invoice_for_address(
        &self,
        _address: &str,
        _amount_sat: u64,
        _description: Option<&str>,
    ) -> anyhow::Result<ForwardingInvoice> {
        *self.invoice_calls.lock().unwrap() += 1;
        match &self.invoice {
            Some(invoice) => Ok(ForwardingInvoice {
                invoice: invoice.clone(),
            }),
            None => anyhow::bail!("test barkd failure"),
        }
    }

    async fn lookup_forwarded_receive(
        &self,
        _invoice: &str,
    ) -> anyhow::Result<Option<ForwardedReceiveHistory>> {
        Ok(self.history.lock().unwrap().clone())
    }
}

/// The VTXO barkd delivers: a test vector Arkoor VTXO.
pub(super) fn delivered_vtxo() -> &'static Vtxo<Full> {
    &VTXO_VECTORS.arkoor2_vtxo
}

/// The recipient's Ark address, which the delivered VTXO pays.
fn recipient_address(vtxo: &Vtxo<Full>) -> Address {
    let blinded_id = ark::mailbox::BlindedMailboxIdentifier::from_pubkey(
        vtxo.user_pubkey().expect("test vector has a user key"),
    );
    Address::builder()
        .testnet(true)
        .server_pubkey(vtxo.server_pubkey())
        .policy(vtxo.policy().clone())
        .delivery(ark::address::VtxoDelivery::ServerMailbox { blinded_id })
        .into_address()
        .unwrap()
}

struct Recipient {
    app: Router,
    state: AppState,
    user: TestUser,
    pubkey: String,
    pushes: Mutex<UnboundedReceiver<(String, PushNotificationData)>>,
    /// How long a delivery waits for its payer's report; none unless a test sets it.
    report_wait: Duration,
    _guard: TestDbGuard,
}

impl Recipient {
    /// A recipient with an Ark address on our server, a mailbox authorization covering the
    /// correlation window, and an APNs push token.
    async fn new(barkd: Arc<ForwardingBarkd>) -> Self {
        let (sender, pushes) = tokio::sync::mpsc::unbounded_channel();
        let (app, state, guard) = setup_test_app_with_push(Some(barkd), Some(sender)).await;
        let vtxo = delivered_vtxo();
        *state.ark_server_pubkey.write().await = Some(vtxo.server_pubkey().to_string());
        let user = TestUser::new();
        let address = recipient_address(vtxo).to_string();
        create_test_user(&state, &user, Some(&address)).await;
        let pubkey = user.pubkey().to_string();
        MailboxAuthorizationRepository::new(&state.db_pool)
            .upsert(
                &pubkey,
                MAILBOX_ID,
                "cafebabe",
                Utc::now().timestamp() + 7200,
            )
            .await
            .unwrap();
        PushTokenRepository::new(&state.db_pool)
            .upsert_with_provider(&pubkey, &"ab".repeat(32), Some(PushProvider::Apns), false)
            .await
            .unwrap();
        Self {
            app,
            state,
            user,
            pubkey,
            pushes: Mutex::new(pushes),
            report_wait: Duration::ZERO,
            _guard: guard,
        }
    }

    fn payment_pages(&self) -> Router {
        crate::pay::router(bitcoin::Network::Regtest, self.state.clone()).layer(axum::Extension(
            axum::extract::ConnectInfo(std::net::SocketAddr::from(([127, 0, 0, 1], 3000))),
        ))
    }

    /// The data of the next push the recipient got.
    fn next_push_data(&self) -> Value {
        let (_, push) = self.pushes.lock().unwrap().try_recv().expect("a push");
        serde_json::from_str(&push.data).unwrap()
    }

    fn store(&self) -> &LnurlPayReceiveStore {
        &self.state.lnurl_pay_receive_store
    }

    async fn get(&self, uri: &str) -> (StatusCode, Value) {
        let response = self
            .app
            .clone()
            .oneshot(Request::get(uri).body(Body::empty()).unwrap())
            .await
            .unwrap();
        let status = response.status();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    async fn post(&self, user: &TestUser, path: &str, body: Value) -> (StatusCode, Value) {
        let response = self
            .app
            .clone()
            .oneshot(
                Request::post(path)
                    .header(
                        http::header::AUTHORIZATION,
                        format!("Bearer {}", user.access_token(&self.state)),
                    )
                    .header(http::header::CONTENT_TYPE, "application/json")
                    .body(Body::from(body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = response.status();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    /// The recipient's list of ready records, as the app fetches it.
    async fn list(&self) -> Value {
        let (status, list) = self
            .post(&self.user, "/v0/lnurlp/receive_metadata/list", json!({}))
            .await;
        assert_eq!(status, StatusCode::OK, "{list}");
        list
    }

    async fn callback(
        &self,
        payer_data: Option<&str>,
        comment: Option<&str>,
    ) -> (StatusCode, Value) {
        let mut query = form_urlencoded::Serializer::new(String::new());
        query.append_pair("amount", &AMOUNT_MSAT.to_string());
        if let Some(payer_data) = payer_data {
            query.append_pair("payerdata", payer_data);
        }
        if let Some(comment) = comment {
            query.append_pair("comment", comment);
        }
        self.get(&format!("/.well-known/lnurlp/test?{}", query.finish()))
            .await
    }

    /// A callback for the `second` option and the delivered VTXO's amount.
    async fn ark_callback(
        &self,
        report_method: Option<&str>,
        payer_data: Option<&str>,
        comment: Option<&str>,
    ) -> (StatusCode, Value) {
        let mut query = form_urlencoded::Serializer::new(String::new());
        let amount_msat = delivered_vtxo().amount().to_sat() * 1000;
        query.append_pair("amount", &amount_msat.to_string());
        query.append_pair("paymentOption", "second");
        if let Some(report_method) = report_method {
            query.append_pair("reportMethod", report_method);
        }
        if let Some(payer_data) = payer_data {
            query.append_pair("payerdata", payer_data);
        }
        if let Some(comment) = comment {
            query.append_pair("comment", comment);
        }
        self.get(&format!("/.well-known/lnurlp/test?{}", query.finish()))
            .await
    }

    /// Posts `vtxo_ids` to a report URL a callback returned, as the payer does after paying.
    async fn report(&self, url: &str, vtxo_ids: &[String]) -> (StatusCode, Value) {
        let path = &url[url.find("/v0/").expect("a report URL")..];
        let response = self
            .app
            .clone()
            .oneshot(
                Request::post(path)
                    .header(http::header::CONTENT_TYPE, "application/json")
                    .body(Body::from(json!({ "vtxoIds": vtxo_ids }).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = response.status();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&body).unwrap_or(Value::Null))
    }

    /// Delivers the forwarded VTXO to the recipient's mailbox at `checkpoint`.
    async fn deliver(&self, checkpoint: u64) -> Result<bool, crate::errors::ApiError> {
        let repo = MailboxAuthorizationRepository::new(&self.state.db_pool);
        let session = MailboxSessionContext {
            worker_id: "lnurl-pay-receive-test".to_string(),
            stream_idle_reconnect: Duration::from_secs(10),
            cancellation_token: CancellationToken::new(),
            lnurl_report_wait: self.report_wait,
            stream_opened_at: Default::default(),
        };
        // Each delivery claims the mailbox afresh, as a new session would.
        repo.release_all_claims(&session.worker_id).await.unwrap();
        let mailbox = repo
            .claim_runnable(
                Utc::now(),
                &session.worker_id,
                Utc::now() + chrono::Duration::minutes(1),
                1,
                &[],
            )
            .await
            .unwrap()
            .remove(0);
        let message = MailboxMessage {
            checkpoint,
            message: Some(Message::Arkoor(ArkoorMessage {
                vtxos: vec![delivered_vtxo().serialize()],
            })),
        };
        process_mailbox_message(&self.state, &mailbox, &session, &message, true).await
    }

    async fn checkpoint(&self) -> i64 {
        MailboxAuthorizationRepository::new(&self.state.db_pool)
            .find_by_pubkey(&self.pubkey)
            .await
            .unwrap()
            .unwrap()
            .last_checkpoint
    }

    async fn records(&self) -> Vec<(Uuid, String)> {
        self.store().states_for_test(&self.pubkey).await.unwrap()
    }

    /// A record waiting for its forwarded payment, made in the store as a callback would.
    async fn pending(&self) -> Uuid {
        let address = recipient_address(delivered_vtxo()).to_string();
        let id = self
            .store()
            .reserve(&self.pubkey, AMOUNT_MSAT, None, None, &address)
            .await
            .unwrap()
            .unwrap();
        self.store()
            .finalize(
                id,
                &self.pubkey,
                &barkd_invoice(),
                &"00".repeat(32),
                Utc::now(),
            )
            .await
            .unwrap();
        id
    }

    /// The delivery the worker stores for `checkpoint`.
    async fn observation(&self, checkpoint: i64) -> ArkoorObservation {
        self.store()
            .store_arkoor_observation(
                &self.pubkey,
                MAILBOX_ID,
                checkpoint,
                &delivered_ids(),
                &[],
                delivered_vtxo().amount().to_sat(),
            )
            .await
            .unwrap()
    }

    /// The states of the recipient's records, sorted.
    async fn states(&self) -> Vec<String> {
        let mut states: Vec<String> = self
            .records()
            .await
            .into_iter()
            .map(|(_, state)| state)
            .collect();
        states.sort();
        states
    }
}

/// What barkd reports once it forwarded `invoice`'s payment: claimed from the delivered VTXO's
/// direct parent, sent to the recipient for the delivered amount.
fn forwarded(invoice: &str, status: ForwardedReceiveStatus) -> ForwardedReceiveHistory {
    let vtxo = delivered_vtxo();
    ForwardedReceiveHistory {
        status,
        payment_hash: invoice
            .parse::<Bolt11Invoice>()
            .unwrap()
            .payment_hash()
            .to_string(),
        htlc_vtxos: vec![*vtxo.ancestor_ids().last().unwrap()],
        destination: (status == ForwardedReceiveStatus::Successful).then(|| {
            ForwardedArkDestination {
                address: recipient_address(vtxo).to_string(),
                amount_sat: vtxo.amount().to_sat(),
            }
        }),
    }
}

fn barkd_invoice() -> String {
    test_invoice(bitcoin::Network::Regtest, AMOUNT_MSAT, 7)
}

/// What the payer reports for the delivered VTXO.
fn delivered_ids() -> Vec<String> {
    vec![delivered_vtxo().id().to_string()]
}

/// The push field for the delivered payment with Alice's payer data, and `comment` if any.
fn alice_push(comment: Option<&str>) -> Value {
    let mut field = json!({
        "v": 2,
        "amount_sat": delivered_vtxo().amount().to_sat(),
        "payer_data": {"name": "Alice Payer", "identifier": "alice@example.com"},
    });
    if let Some(comment) = comment {
        field["comment"] = json!(comment);
    }
    field
}

#[tracing_test::traced_test]
#[tokio::test]
async fn forwarded_payment_carries_payer_data_to_the_recipient() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;

    let (status, discovery) = recipient.get("/.well-known/lnurlp/test").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        discovery["payerData"],
        json!({"name": {"mandatory": false}, "identifier": {"mandatory": false}})
    );
    assert_eq!(discovery["commentAllowed"], 280);

    let (status, response) = recipient.callback(Some(PAYER_DATA), Some(COMMENT)).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response["pr"], invoice);
    let [(record_id, state)] = recipient.records().await.try_into().unwrap();
    assert_eq!(state, "awaiting_payment");
    let stored = recipient
        .store()
        .payer_data_and_comment_for_test(record_id)
        .await
        .unwrap();
    let payer_data = stored.payer_data.unwrap();
    assert_eq!(payer_data.name.as_deref(), Some("Alice Payer"));
    assert_eq!(payer_data.identifier.as_deref(), Some("alice@example.com"));
    assert_eq!(stored.comment.as_deref(), Some(COMMENT));
    // Neither tracing nor Sentry saw them.
    assert!(!logs_contain("Alice"));
    assert!(!logs_contain("coffee"));

    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(7).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 7);
    assert_eq!(
        recipient.records().await,
        vec![(record_id, "ready".to_string())]
    );

    // The push names the payer, beside the plain receive's own data.
    let vtxo = delivered_vtxo();
    let push = recipient.next_push_data();
    assert_eq!(push["notification_type"], "ark_payment_received");
    assert_eq!(push["vtxo_ids"], json!([vtxo.id().to_string()]));
    assert_eq!(push["lnurl_pay_receive"], alice_push(Some(COMMENT)));
    assert!(!logs_contain("Alice"));
    assert!(!logs_contain("coffee"));

    let expected = json!({"items": [{
        "amount_sat": vtxo.amount().to_sat(),
        "target": {"type": "ark_output_vtxos", "vtxo_ids": [vtxo.id().to_string()]},
        "payer_data": {"name": "Alice Payer", "identifier": "alice@example.com"},
        "comment": COMMENT,
    }]});
    assert_eq!(recipient.list().await, expected);
    // Listing doesn't consume it: it stays until it expires.
    assert_eq!(recipient.list().await, expected);

    // Another user doesn't see it.
    let other = TestUser::new_with_key(&[0x5a; 32]);
    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, 'other@localhost')")
        .bind(other.pubkey().to_string())
        .execute(&recipient.state.db_pool)
        .await
        .unwrap();
    let (status, other_list) = recipient
        .post(&other, "/v0/lnurlp/receive_metadata/list", json!({}))
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(other_list, json!({"items": []}));
}

#[tokio::test]
async fn a_pending_barkd_movement_replays_the_delivery() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );

    // barkd can post to the mailbox before it marks its movement successful.
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Pending));
    assert!(recipient.deliver(3).await.is_err());
    assert_eq!(recipient.checkpoint().await, 0);
    assert_eq!(recipient.records().await[0].1, "awaiting_payment");

    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(3).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 3);
    assert_eq!(recipient.records().await[0].1, "ready");
}

/// barkd can't decide for long: the rest of the mailbox, Lightning claims too, must not wait
/// behind the delivery, so after two minutes it goes through without payer data.
#[tokio::test]
async fn an_undecided_lookup_holds_the_mailbox_two_minutes_at_most() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Pending));
    assert!(recipient.deliver(3).await.is_err());
    assert_eq!(recipient.checkpoint().await, 0);

    recipient
        .store()
        .backdate_for_test(&recipient.pubkey, 121)
        .await
        .unwrap();
    assert!(recipient.deliver(3).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 3);
    assert_eq!(recipient.records().await[0].1, "awaiting_payment");
}

/// The record becomes ready before the push and the checkpoint. If the worker stops before the
/// checkpoint moves, the message comes again: its delivery is already bound, so the replay
/// pushes the same payment again and moves on, and the record stays listed.
#[tokio::test]
async fn a_replay_after_the_record_became_ready_keeps_it() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), Some(COMMENT)).await.0,
        StatusCode::OK
    );
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(7).await.unwrap());
    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        alice_push(Some(COMMENT))
    );

    // The checkpoint update never ran.
    sqlx::query("UPDATE mailbox_authorizations SET last_checkpoint = 0 WHERE pubkey = $1")
        .bind(&recipient.pubkey)
        .execute(&recipient.state.db_pool)
        .await
        .unwrap();
    // barkd no longer has to answer: the stored delivery says which record it made ready.
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Pending));
    assert!(recipient.deliver(7).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 7);
    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        alice_push(Some(COMMENT))
    );
    assert_eq!(recipient.states().await, ["ready"]);
    assert_eq!(recipient.list().await["items"].as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn an_unrelated_delivery_leaves_the_record_waiting() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );

    // barkd claimed a different HTLC: this delivery isn't the record's payment.
    let mut history = forwarded(&invoice, ForwardedReceiveStatus::Successful);
    history.htlc_vtxos = vec![format!("{}:0", "ff".repeat(32)).parse::<VtxoId>().unwrap()];
    barkd.report(history);
    assert!(recipient.deliver(5).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 5);
    assert_eq!(recipient.records().await[0].1, "awaiting_payment");

    // A delivery barkd sent elsewhere, or for another amount, doesn't match either.
    let mut history = forwarded(&invoice, ForwardedReceiveStatus::Successful);
    history.destination.as_mut().unwrap().amount_sat += 1;
    barkd.report(history);
    assert!(recipient.deliver(6).await.unwrap());
    assert_eq!(recipient.records().await[0].1, "awaiting_payment");
}

#[tokio::test]
async fn a_plain_payment_is_labeled_without_payer_data() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;

    // Released Noah apps always send an empty `comment=`.
    let (status, response) = recipient.callback(None, Some("")).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(1).await.unwrap());

    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        json!({"v": 2, "amount_sat": delivered_vtxo().amount().to_sat()})
    );
    let list = recipient.list().await;
    let item = list["items"][0].as_object().unwrap();
    assert_eq!(item.get("payer_data"), None);
    assert_eq!(item.get("comment"), None);
    assert_eq!(item["target"]["type"], "ark_output_vtxos");
}

#[tokio::test]
async fn payer_data_is_refused_where_it_cannot_reach_the_recipient() {
    let barkd = ForwardingBarkd::new(Some(barkd_invoice()));
    let recipient = Recipient::new(barkd.clone()).await;
    MailboxAuthorizationRepository::new(&recipient.state.db_pool)
        .revoke(&recipient.pubkey)
        .await
        .unwrap();

    // Without a mailbox authorization the worker can't see the delivery, so nothing is advertised
    // and nothing is accepted.
    let (_, discovery) = recipient.get("/.well-known/lnurlp/test").await;
    assert_eq!(discovery.get("payerData"), None);
    assert_eq!(discovery.get("commentAllowed"), None);
    let (status, _) = recipient.callback(Some(PAYER_DATA), None).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, _) = recipient.callback(None, Some(COMMENT)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(barkd.invoice_calls(), 0);

    // An empty comment is no comment.
    let (status, response) = recipient.callback(None, Some("")).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert!(recipient.records().await.is_empty());
}

#[tokio::test]
async fn invalid_payer_data_is_rejected_before_barkd() {
    let barkd = ForwardingBarkd::new(Some(barkd_invoice()));
    let recipient = Recipient::new(barkd.clone()).await;

    for payer_data in [
        "not json",
        r#"{"name":{"value":"Alice"}}"#,
        r#"{"identifier":"not an address"}"#,
    ] {
        let (status, _) = recipient.callback(Some(payer_data), None).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{payer_data}");
    }
    let (status, _) = recipient.callback(None, Some(&"a".repeat(281))).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(barkd.invoice_calls(), 0);
    assert!(recipient.records().await.is_empty());
}

#[tokio::test]
async fn a_barkd_failure_discards_the_reservation() {
    let barkd = ForwardingBarkd::new(None);
    let recipient = Recipient::new(barkd.clone()).await;
    let mut tx = recipient.state.db_pool.begin().await.unwrap();
    PushTokenRepository::delete_by_pubkey(&mut tx, &recipient.pubkey)
        .await
        .unwrap();
    tx.commit().await.unwrap();

    // The device fallback can't carry payer data; this recipient has no push token either.
    let (status, _) = recipient.callback(Some(PAYER_DATA), Some(COMMENT)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(barkd.invoice_calls(), 1);
    assert!(recipient.records().await.is_empty());
    assert!(
        recipient
            .store()
            .has_capacity(&recipient.pubkey)
            .await
            .unwrap()
    );
}

#[tokio::test]
async fn device_fallback_verifies_the_exact_invoice_on_ark_even_with_barkd_configured() {
    use crate::types::NotificationData;
    use server_rpc::protos::{CheckLightningReceiveResponse, LightningReceiveStatus as Status};

    let barkd = ForwardingBarkd::new(None);
    let mut recipient = Recipient::new(barkd.clone()).await;
    let invoice = test_invoice(bitcoin::Network::Regtest, AMOUNT_MSAT, 7);
    let request = Request::get(format!("/.well-known/lnurlp/test?amount={AMOUNT_MSAT}"))
        .body(Body::empty())
        .unwrap();
    let callback = tokio::spawn(recipient.app.clone().oneshot(request));
    let (_, push) = tokio::time::timeout(
        Duration::from_secs(3),
        recipient.pushes.get_mut().unwrap().recv(),
    )
    .await
    .unwrap()
    .unwrap();
    let NotificationData::LightningInvoiceRequest(wanted) =
        serde_json::from_str(&push.data).unwrap()
    else {
        panic!("expected a device invoice request");
    };
    recipient
        .state
        .invoice_store
        .store(&recipient.pubkey, &wanted.transaction_id, &invoice)
        .await
        .unwrap();
    let body = callback
        .await
        .unwrap()
        .unwrap()
        .into_body()
        .collect()
        .await
        .unwrap()
        .to_bytes();
    let response: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(barkd.invoice_calls(), 1);
    assert_eq!(response["pr"], invoice);
    let verify = response["verify"].as_str().unwrap();

    let unavailable = json!({"status":"ERROR", "reason":"Verification unavailable"});
    assert_eq!(recipient.get(verify).await.1, unavailable);
    let receive =
        crate::tests::mailbox_transport_tests::mock_lightning_receive(&recipient.state).await;
    assert_eq!(recipient.get(verify).await.1, unavailable);
    for status in [
        Status::Created,
        Status::Accepted,
        Status::HtlcsReady,
        Status::Canceled,
        Status::Settled,
    ] {
        *receive.lock().unwrap() = Some(CheckLightningReceiveResponse {
            invoice: invoice.clone(),
            amount_sat: AMOUNT_MSAT / 1000,
            status: status as i32,
            ..Default::default()
        });
        assert_eq!(
            recipient.get(verify).await.1,
            json!({
                "status":"OK", "settled":status == Status::Settled, "preimage":null, "pr":invoice,
            }),
            "{status:?}"
        );
    }
    // Even a settled response for the same payment hash must match the full invoice.
    receive.lock().unwrap().as_mut().unwrap().invoice =
        test_invoice(bitcoin::Network::Regtest, AMOUNT_MSAT + 1000, 7);
    assert_eq!(recipient.get(verify).await.1, unavailable);
}

#[tokio::test]
async fn a_full_quota_refuses_payer_data_but_not_the_payment() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    let address = recipient_address(delivered_vtxo()).to_string();
    for _ in 0..MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT {
        recipient
            .store()
            .reserve(&recipient.pubkey, AMOUNT_MSAT, None, None, &address)
            .await
            .unwrap()
            .unwrap();
    }

    let (_, discovery) = recipient.get("/.well-known/lnurlp/test").await;
    assert_eq!(discovery.get("payerData"), None);
    let (status, _) = recipient.callback(Some(PAYER_DATA), None).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(barkd.invoice_calls(), 0);

    let (status, response) = recipient.callback(None, None).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response["pr"], invoice);
    assert_eq!(
        recipient.records().await.len(),
        MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT
    );
}

/// Callbacks reserve concurrently, possibly on several server instances; the quota still holds.
#[tokio::test]
async fn the_quota_holds_under_concurrent_callbacks() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let address = recipient_address(delivered_vtxo()).to_string();
    let reservations = futures_util::future::join_all(
        (0..MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT + 40).map(|_| async {
            recipient
                .store()
                .reserve_report(&recipient.pubkey, AMOUNT_MSAT, None, None, &address)
                .await
                .unwrap()
        }),
    )
    .await;
    assert_eq!(
        reservations.iter().filter(|token| token.is_some()).count(),
        MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT
    );
    assert!(
        !recipient
            .store()
            .has_capacity(&recipient.pubkey)
            .await
            .unwrap()
    );
}

/// Waiting records live for one hour (a late payment arrives unlabeled); matched records stay
/// listed for seven days from their callback, then expire.
#[tokio::test]
async fn records_expire_with_their_windows() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), Some(COMMENT)).await.0,
        StatusCode::OK
    );
    let [(waiting_id, _)] = recipient.records().await.try_into().unwrap();
    let waiting_ttl = recipient
        .store()
        .record_ttl_for_test(waiting_id)
        .await
        .unwrap();
    assert!(
        waiting_ttl > HOUR_MS - 60_000 && waiting_ttl <= HOUR_MS,
        "{waiting_ttl}"
    );

    recipient.store().expire_for_test(waiting_id).await.unwrap();
    assert!(recipient.records().await.is_empty());
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(2).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 2);
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(recipient.list().await, json!({"items": []}));

    // A matched record keeps its seven-day TTL and its observation keeps a one-hour replay TTL.
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(4).await.unwrap());
    let [(ready_id, _)] = recipient.records().await.try_into().unwrap();
    let ready_ttl = recipient
        .store()
        .record_ttl_for_test(ready_id)
        .await
        .unwrap();
    assert!(
        ready_ttl > 7 * DAY_MS - 60_000 && ready_ttl <= 7 * DAY_MS,
        "{ready_ttl}"
    );
    let delivery_ttl = recipient
        .store()
        .observation_ttl_for_test(&recipient.pubkey, MAILBOX_ID, 4)
        .await
        .unwrap();
    assert!(
        delivery_ttl > HOUR_MS - 60_000 && delivery_ttl <= HOUR_MS,
        "{delivery_ttl}"
    );
    assert_eq!(recipient.list().await["items"].as_array().unwrap().len(), 1);

    recipient.store().expire_for_test(ready_id).await.unwrap();
    assert_eq!(recipient.list().await, json!({"items": []}));
}

/// With intake off, the mailbox worker doesn't look for records, so Redis stays off its path: the
/// delivery gets the plain notification and the checkpoint moves on.
#[tokio::test]
async fn intake_off_keeps_the_worker_away_from_records() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let mut recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), Some(COMMENT)).await.0,
        StatusCode::OK
    );
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    let mut state = (*recipient.state).clone();
    state.config = Arc::new(Config {
        lnurl_pay_receive_metadata_enabled: false,
        lnurl_pay_receive_metadata_advertised: false,
        ..(*state.config).clone()
    });
    recipient.state = Arc::new(state);

    assert!(recipient.deliver(2).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 2);
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(recipient.states().await, ["awaiting_payment"]);
}

#[tokio::test]
async fn the_direct_ark_route_refuses_payer_data() {
    let barkd = ForwardingBarkd::new(Some(barkd_invoice()));
    let recipient = Recipient::new(barkd.clone()).await;
    let server = delivered_vtxo().server_pubkey().to_string();
    let callback =
        |extra: &str| format!("/.well-known/lnurlp/test?amount={AMOUNT_MSAT}&ark={server}{extra}");

    // The Ark route never calls the callback that could carry them to the recipient.
    let payer_data = form_urlencoded::byte_serialize(PAYER_DATA.as_bytes()).collect::<String>();
    let (status, _) = recipient
        .get(&callback(&format!("&payerdata={payer_data}")))
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let (status, response) = recipient.get(&callback("&comment=")).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(
        response["ark"],
        recipient_address(delivered_vtxo()).to_string()
    );
    assert_eq!(barkd.invoice_calls(), 0);
    assert!(recipient.records().await.is_empty());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn a_reported_ark_payment_carries_payer_data_to_the_recipient() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;

    let (_, discovery) = recipient.get("/.well-known/lnurlp/test").await;
    assert_eq!(discovery["paymentOptions"][1]["id"], "second");
    assert_eq!(discovery["paymentOptions"][1]["reportMethod"], "vtxo");

    let (status, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), Some(COMMENT))
        .await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response["paymentOption"], "second");
    assert_eq!(
        response["paymentDestination"],
        recipient_address(delivered_vtxo()).to_string()
    );
    let report_url = response["report"].as_str().unwrap().to_string();
    assert!(report_url.starts_with("https://"));
    let token = report_url.rsplit('/').next().unwrap();
    let verify = response["verify"].as_str().unwrap();
    let verify_token = verify.rsplit('/').next().unwrap();
    assert_ne!(verify_token, token);
    assert_eq!(
        recipient
            .report(&verify.replace("/verify/", "/report/"), &delivered_ids())
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        recipient
            .get(&report_url.replace("/report/", "/verify/"))
            .await
            .1["status"],
        "ERROR"
    );
    let mut expected = json!({
        "status": "OK", "settled": false, "paymentOption": "second",
        "paymentDestination": response["paymentDestination"], "paymentReference": null
    });
    assert_eq!(recipient.get(verify).await.1, expected);
    let [(record_id, state)] = recipient.records().await.try_into().unwrap();
    assert_eq!(state, "awaiting_report");
    let ttl = recipient
        .store()
        .record_ttl_for_test(record_id)
        .await
        .unwrap();
    assert!(ttl > HOUR_MS - 60_000 && ttl <= HOUR_MS, "{ttl}");

    let (status, response) = recipient.report(&report_url, &delivered_ids()).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response, json!({"status": "OK"}));
    assert_eq!(recipient.get(verify).await.1, expected);
    // Before matching, reported VTXO bindings live only for the record's one-hour correlation window.
    let binding_ttl = recipient
        .store()
        .reported_vtxo_ttl_for_test(&recipient.pubkey, &delivered_ids()[0])
        .await
        .unwrap();
    assert!(
        binding_ttl > HOUR_MS - 60_000 && binding_ttl <= HOUR_MS,
        "{binding_ttl}"
    );
    // A payer that didn't get the answer sends the same report again.
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );

    assert!(recipient.deliver(9).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 9);
    let reference = sha256::Hash::hash(&serde_json::to_vec(&delivered_ids()).unwrap());
    expected["settled"] = json!(true);
    expected["paymentReference"] = json!(reference.to_string());
    assert_eq!(recipient.get(verify).await.1, expected);
    assert_eq!(
        recipient.records().await,
        vec![(record_id, "ready".to_string())]
    );
    // Once matched, the reported VTXO binding extends to the ready record's seven-day TTL.
    let ready_binding_ttl = recipient
        .store()
        .reported_vtxo_ttl_for_test(&recipient.pubkey, &delivered_ids()[0])
        .await
        .unwrap();
    assert!(
        ready_binding_ttl > 7 * DAY_MS - 60_000 && ready_binding_ttl <= 7 * DAY_MS,
        "{ready_binding_ttl}"
    );
    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        alice_push(Some(COMMENT))
    );
    let list = recipient.list().await;
    assert_eq!(
        list["items"][0]["target"],
        json!({"type": "ark_output_vtxos", "vtxo_ids": delivered_ids()})
    );
    assert_eq!(list["items"][0]["comment"], COMMENT);
    // Once ready, the same report still answers OK.
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );

    assert_eq!(recipient.get(verify).await.1, expected);
    // Neither the payer data nor either capability reached the logs.
    assert!(!logs_contain("Alice"));
    assert!(!logs_contain("coffee"));
    assert!(!logs_contain(token));
    assert!(!logs_contain(verify_token));
}

#[tokio::test]
async fn a_delivery_waits_for_the_report_that_follows_it() {
    let mut recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    recipient.report_wait = Duration::from_secs(10);
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), Some(COMMENT))
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();

    // The mailbox delivers while the payer is still about to report.
    let (delivered, (status, _)) = tokio::join!(recipient.deliver(2), async {
        tokio::time::sleep(Duration::from_millis(400)).await;
        recipient.report(&report_url, &delivered_ids()).await
    });
    assert_eq!(status, StatusCode::OK);
    assert!(delivered.unwrap());
    assert_eq!(recipient.records().await[0].1, "ready");
    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        alice_push(Some(COMMENT))
    );
}

#[tokio::test]
async fn a_late_report_still_labels_the_payment() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();

    // No report in time: the payment goes out as a plain receive and the mailbox moves on.
    assert!(recipient.deliver(4).await.unwrap());
    let verify = response["verify"].as_str().unwrap();
    assert_eq!(recipient.get(verify).await.1["settled"], false);
    assert_eq!(recipient.checkpoint().await, 4);
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(recipient.records().await[0].1, "awaiting_report");
    // The kept delivery lives as long as the record could still be reported.
    let delivery_ttl = recipient
        .store()
        .observation_ttl_for_test(&recipient.pubkey, MAILBOX_ID, 4)
        .await
        .unwrap();
    assert!(
        delivery_ttl > HOUR_MS - 60_000 && delivery_ttl <= HOUR_MS,
        "{delivery_ttl}"
    );

    // The payer reports on a later pass; the app lists the record on its next sync.
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(recipient.records().await[0].1, "ready");
    assert_eq!(recipient.get(verify).await.1["settled"], true);
    assert_eq!(
        recipient.list().await["items"][0]["payer_data"]["name"],
        "Alice Payer"
    );
}

#[tokio::test]
async fn a_replay_after_a_late_report_moves_on() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();
    assert!(recipient.deliver(4).await.unwrap());
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(recipient.records().await[0].1, "ready");

    // The worker stopped before its checkpoint committed: the message comes again, already bound,
    // and its push now names the payer.
    assert!(recipient.deliver(4).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 4);
    assert_eq!(recipient.records().await[0].1, "ready");
    assert_eq!(
        recipient.next_push_data()["lnurl_pay_receive"],
        alice_push(None)
    );
}

#[tokio::test]
async fn a_report_the_server_could_not_record_is_sent_again() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();
    let [(record_id, _)] = recipient.records().await.try_into().unwrap();
    assert!(recipient.deliver(4).await.unwrap());

    // Recording fails: the answer has no LNURL status, so the payer keeps the report.
    let created_ms = recipient
        .store()
        .swap_field_for_test(record_id, "created_ms", "unreadable")
        .await
        .unwrap()
        .unwrap();
    let (status, body) = recipient.report(&report_url, &delivered_ids()).await;
    assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
    assert_eq!(body, Value::Null);
    recipient
        .store()
        .swap_field_for_test(record_id, "created_ms", &created_ms)
        .await
        .unwrap();
    assert_eq!(recipient.records().await[0].1, "awaiting_report");

    // The same report on a later pass binds the delivery the worker kept.
    let (status, body) = recipient.report(&report_url, &delivered_ids()).await;
    assert_eq!(
        (status, body["status"].as_str()),
        (StatusCode::OK, Some("OK"))
    );
    assert_eq!(recipient.records().await[0].1, "ready");
}

#[tokio::test]
async fn a_report_does_not_bind_a_delivery_older_than_its_callback() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    assert!(recipient.deliver(1).await.unwrap());

    // A callback made after the delivery can't have been paid by it.
    tokio::time::sleep(Duration::from_millis(2)).await;
    let (_, later) = recipient.ark_callback(Some("vtxo"), None, None).await;
    let later = later["report"].as_str().unwrap().to_string();
    assert_eq!(
        recipient.report(&later, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(
        recipient.states().await,
        ["awaiting_report", "awaiting_report"]
    );
}

#[tokio::test]
async fn a_report_binds_only_the_payment_it_names() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let other_vtxo = vec![format!("{}:0", "ee".repeat(32))];
    let (_, first) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let first_verify = first["verify"].as_str().unwrap();
    let first = first["report"].as_str().unwrap().to_string();
    let (_, second) = recipient.ark_callback(Some("vtxo"), None, None).await;
    let second_verify = second["verify"].as_str().unwrap();
    let second = second["report"].as_str().unwrap().to_string();

    // A report for some other payment leaves this delivery unlabeled.
    assert_eq!(
        recipient.report(&first, &other_vtxo).await.0,
        StatusCode::OK
    );
    assert!(recipient.deliver(1).await.unwrap());
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    // The first report binds: a different one for the same record is refused, and so is one
    // naming a VTXO another record already reported.
    assert_eq!(
        recipient.report(&first, &delivered_ids()).await.0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        recipient.report(&second, &other_vtxo).await.0,
        StatusCode::CONFLICT
    );
    // The second record's own report still binds the kept delivery.
    assert_eq!(
        recipient.report(&second, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(recipient.states().await, ["awaiting_report", "ready"]);
    assert_eq!(recipient.get(first_verify).await.1["settled"], false);
    assert_eq!(recipient.get(second_verify).await.1["settled"], true);
    assert_eq!(recipient.list().await["items"][0].get("payer_data"), None);

    // Unknown URLs, and reports that aren't VTXO IDs.
    let unknown = format!("{}x", &first[..first.len() - 1]);
    assert_eq!(
        recipient.report(&unknown, &delivered_ids()).await.0,
        StatusCode::NOT_FOUND
    );
    for vtxo_ids in [
        vec![],
        vec!["not a vtxo".to_string()],
        vec![other_vtxo[0].clone(), other_vtxo[0].clone()],
    ] {
        assert_eq!(
            recipient.report(&first, &vtxo_ids).await.0,
            StatusCode::BAD_REQUEST,
            "{vtxo_ids:?}"
        );
    }
}

#[tokio::test]
async fn a_delivery_for_another_amount_does_not_match_its_report() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let amount_msat = (delivered_vtxo().amount().to_sat() + 1) * 1000;
    let (_, response) = recipient
        .get(&format!(
            "/.well-known/lnurlp/test?amount={amount_msat}&paymentOption=second&reportMethod=vtxo"
        ))
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );

    assert!(recipient.deliver(3).await.unwrap());
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(recipient.records().await[0].1, "awaiting_report");
    let verify = response["verify"].as_str().unwrap();
    assert_eq!(recipient.get(verify).await.1["settled"], false);
    recipient
        .store()
        .expire_for_test(recipient.records().await[0].0)
        .await
        .unwrap();
    assert_eq!(
        recipient.get(verify).await.1,
        json!({"status":"ERROR", "reason":"Not found"})
    );
}

#[tokio::test]
async fn the_ark_option_refuses_payer_data_it_cannot_tie_to_a_payment() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;

    // Without a report nothing ties the Ark payment to this callback.
    let (status, _) = recipient.ark_callback(None, Some(PAYER_DATA), None).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, _) = recipient.ark_callback(None, None, Some(COMMENT)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, response) = recipient.ark_callback(None, None, Some("")).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response.get("report"), None);
    assert_eq!(response.get("verify"), None);
    let (status, response) = recipient
        .ark_callback(Some("tx"), Some(PAYER_DATA), None)
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(response["message"], "Unsupported reportMethod");
    assert!(recipient.records().await.is_empty());

    // Nor can a report reach the recipient when the worker can't see their mailbox.
    MailboxAuthorizationRepository::new(&recipient.state.db_pool)
        .revoke(&recipient.pubkey)
        .await
        .unwrap();
    let (_, discovery) = recipient.get("/.well-known/lnurlp/test").await;
    assert_eq!(discovery["paymentOptions"][1].get("reportMethod"), None);
    let (status, _) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, response) = recipient.ark_callback(Some("vtxo"), None, None).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response.get("report"), None);
    assert_eq!(response.get("verify"), None);
    assert!(recipient.records().await.is_empty());
}

/// A reservation that waited too long for barkd's invoice can't take back the place in the quota
/// a later callback already reclaimed, so the quota never goes over.
#[tokio::test]
async fn a_late_invoice_does_not_take_back_a_reclaimed_place() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let store = recipient.store();
    let address = recipient_address(delivered_vtxo()).to_string();
    let late = store
        .reserve(&recipient.pubkey, AMOUNT_MSAT, None, None, &address)
        .await
        .unwrap()
        .unwrap();
    store
        .expire_quota_place_for_test(&recipient.pubkey, late)
        .await
        .unwrap();
    store
        .reserve(&recipient.pubkey, AMOUNT_MSAT, None, None, &address)
        .await
        .unwrap()
        .unwrap();

    let error = store
        .finalize(
            late,
            &recipient.pubkey,
            &barkd_invoice(),
            &"00".repeat(32),
            Utc::now(),
        )
        .await
        .unwrap_err();
    assert!(error.to_string().contains("no longer active"), "{error}");
    assert_eq!(recipient.states().await, ["awaiting_invoice"]);
}

/// Scan-page invariants: an ambiguous match across pages stays ambiguous on replay, while a
/// candidate already claimed by another delivery does not make the match ambiguous.
#[tokio::test]
async fn finish_page_correlation_invariants() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let first = recipient.pending().await;
    let second = recipient.pending().await;
    let observation = recipient.observation(1).await;
    let store = recipient.store();
    store
        .finish_correlation_page(&observation, &[first], Some(first), false)
        .await
        .unwrap();

    for _ in 0..2 {
        let unchecked: Vec<Uuid> = store
            .list_unchecked_correlations(&observation, 10)
            .await
            .unwrap()
            .iter()
            .map(CorrelationCandidate::metadata_id)
            .collect();
        assert_eq!(unchecked, [second]);
        let error = store
            .finish_correlation_page(&observation, &[second], Some(second), false)
            .await
            .unwrap_err();
        assert!(error.to_string().contains("several"), "{error}");
    }

    // Once another delivery takes `second`, the remaining match on `first` stands.
    let other = recipient.observation(2).await;
    assert!(store.mark_ready(second, &other).await.unwrap().is_some());
    let page = store
        .finish_correlation_page(&observation, &[second], Some(second), false)
        .await
        .unwrap();
    assert_eq!(page.matched_metadata_id, Some(first));
    assert!(!page.has_more);
}

/// Ready records beyond a single page are reachable via `next_cursor`, newest first, including
/// records that share the same millisecond timestamp, and malformed cursors are rejected.
#[tokio::test]
async fn ready_records_paginate_past_a_page() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let base_ms = Utc::now().timestamp_millis() - 10_000;
    let total = 105;
    let mut expected_vtxos = std::collections::HashSet::with_capacity(total);
    for i in 0..total {
        // Group consecutive entries on identical millisecond timestamps to exercise tie-breaking.
        let created_ms = base_ms + (i as i64 / 3);
        let vtxo_id = format!("{i:064x}:0");
        recipient
            .store()
            .insert_ready_at_for_test(&recipient.pubkey, created_ms, &vtxo_id)
            .await
            .unwrap();
        expected_vtxos.insert(vtxo_id);
    }

    let mut seen = Vec::with_capacity(total);
    let mut cursor: Option<String> = None;
    let mut pages = 0;
    loop {
        let body = match &cursor {
            Some(cursor) => json!({"cursor": cursor}),
            None => json!({}),
        };
        let (status, response) = recipient
            .post(&recipient.user, "/v0/lnurlp/receive_metadata/list", body)
            .await;
        assert_eq!(status, StatusCode::OK, "{response}");
        pages += 1;
        for item in response["items"].as_array().unwrap() {
            seen.push(item["target"]["vtxo_ids"][0].as_str().unwrap().to_string());
        }
        match response.get("next_cursor").and_then(Value::as_str) {
            Some(next) => cursor = Some(next.to_string()),
            None => break,
        }
    }
    assert_eq!(pages, 2);
    assert_eq!(seen.len(), total);
    let unique: std::collections::HashSet<_> = seen.into_iter().collect();
    assert_eq!(unique, expected_vtxos);

    let (status, _) = recipient
        .post(
            &recipient.user,
            "/v0/lnurlp/receive_metadata/list",
            json!({"cursor": "not-a-cursor"}),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn web_invoice_labels_the_forwarded_payment_and_never_wakes_a_device() {
    for available in [true, false] {
        let barkd = ForwardingBarkd::new(available.then(barkd_invoice));
        let recipient = Recipient::new(barkd.clone()).await;
        let path = format!("/pay/test/invoice?amount={AMOUNT_MSAT}");
        let response = tokio::time::timeout(
            Duration::from_secs(5),
            recipient
                .payment_pages()
                .oneshot(Request::post(path).body(Body::empty()).unwrap()),
        )
        .await
        .expect("must not wait for a device")
        .unwrap();
        let status = response.status();
        let response: Value =
            serde_json::from_slice(&response.into_body().collect().await.unwrap().to_bytes())
                .unwrap();
        assert_eq!(barkd.invoice_calls(), 1);
        assert!(recipient.pushes.lock().unwrap().try_recv().is_err());
        if available {
            assert_eq!(status, StatusCode::OK, "{response}");
            assert!(response["ark"].is_string());
            let invoice = response["pr"].as_str().unwrap();
            barkd.report(forwarded(invoice, ForwardedReceiveStatus::Successful));
            assert!(recipient.deliver(1).await.unwrap());
            assert_eq!(
                recipient.list().await["items"][0]["payer_data"],
                json!({"name":"Payment link"})
            );
        } else {
            assert!(status.is_server_error());
            assert!(recipient.records().await.is_empty());
        }
    }
}

#[tokio::test]
async fn payment_link_previews_show_the_profile_or_boat_without_creating_invoices() {
    let barkd = ForwardingBarkd::new(Some(barkd_invoice()));
    let recipient = Recipient::new(barkd.clone()).await;
    let app = recipient.payment_pages();
    for path in [
        "/pay/test/10000",
        "/pay/test",
        "/pay/test/avatar.png",
        "/pay/unknown/avatar.png",
        "/pay",
    ] {
        let response = app
            .clone()
            .oneshot(Request::get(path).body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK, "{path}");
        let policy = response.headers().get("content-security-policy").cloned();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        if path.ends_with(".png") {
            assert!(body.starts_with(b"\x89PNG"));
            assert_eq!(
                body.as_ref() == include_bytes!("../pay/boat.png"),
                path.contains("unknown")
            );
        } else if path != "/pay" {
            assert!(
                policy
                    .unwrap()
                    .to_str()
                    .unwrap()
                    .contains("; connect-src 'self';")
            );
            let html = std::str::from_utf8(&body).unwrap();
            assert!(html.contains("http://localhost:3000/pay/test/avatar.png"));
            assert!(!html.contains("__"));
        }
    }
    assert_eq!(barkd.invoice_calls(), 0);
    assert!(recipient.pushes.lock().unwrap().try_recv().is_err());
}
