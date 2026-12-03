//! LUD-12/18 receive metadata on barkd-forwarded payments: the LNURL-pay endpoint stores it, the
//! mailbox worker matches the forwarded delivery to it, and the app lists and acknowledges it.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use ark::{Address, ProtocolEncoding, Vtxo, VtxoId, test_util::VTXO_VECTORS, vtxo::Full};
use async_trait::async_trait;
use axum::Router;
use axum::body::Body;
use axum::http::{self, Request, StatusCode};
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
    db::{
        lnurl_pay_receive_metadata_repo::{
            LnurlPayReceiveMetadataRepository, MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT,
        },
        mailbox_authorization_repo::MailboxAuthorizationRepository,
        push_token_repo::PushTokenRepository,
    },
    lnurl_pay_notification::{self, LnurlPayReceiveNotification},
    mailbox_worker::{MailboxSessionContext, process_mailbox_message},
    push::PushNotificationData,
    tests::common::{
        TestDbGuard, TestUser, create_test_user, setup_test_app_with_push, test_invoice,
    },
    types::{LnurlPayReceivePayerData, PushProvider},
};

const AMOUNT_MSAT: u64 = 10_000_000;
const PAYER_DATA: &str = r#"{"name":"Alice Payer","identifier":"Alice@Example.com"}"#;
const COMMENT: &str = "Thanks for the coffee";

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
fn delivered_vtxo() -> &'static Vtxo<Full> {
    &VTXO_VECTORS.arkoor2_vtxo
}

/// The recipient's Ark address, which the delivered VTXO pays.
fn recipient_address(vtxo: &Vtxo<Full>) -> Address {
    let blinded_id = ark::mailbox::BlindedMailboxIdentifier::from_pubkey(vtxo.user_pubkey());
    Address::builder()
        .testnet(true)
        .server_pubkey(vtxo.server_pubkey())
        .policy(vtxo.policy().clone())
        .delivery(ark::address::VtxoDelivery::ServerMailbox { blinded_id })
        .into_address()
        .unwrap()
}

/// The key the recipient's app registered with its push token.
const NOTIFICATION_KEY: [u8; 32] = [0x6b; 32];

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
    /// correlation window, and an app that registered a notification key.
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
                "deadbeef",
                "cafebabe",
                Utc::now().timestamp() + 7200,
            )
            .await
            .unwrap();
        PushTokenRepository::new(&state.db_pool)
            .upsert_with_provider(
                &pubkey,
                &"ab".repeat(32),
                Some(PushProvider::Apns),
                false,
                Some(&NOTIFICATION_KEY),
            )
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

    /// The data of the next push the recipient got.
    fn next_push_data(&self) -> Value {
        let (_, push) = self.pushes.lock().unwrap().try_recv().expect("a push");
        serde_json::from_str(&push.data).unwrap()
    }

    fn repo(&self) -> &LnurlPayReceiveMetadataRepository {
        self.state.lnurl_pay_receive_metadata_repo.as_ref().unwrap()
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
        };
        // Each delivery claims the mailbox afresh, as a new session would.
        repo.release_all_claims(&session.worker_id).await.unwrap();
        let mailbox = repo
            .claim_runnable(
                Utc::now(),
                &session.worker_id,
                Utc::now() + chrono::Duration::minutes(1),
                1,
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
        self.repo().ids_for_test(&self.pubkey).await.unwrap()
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

/// The sealed payer data and comment a push carries for `record_id`.
fn opened_push(push: &Value, record_id: Uuid) -> LnurlPayReceiveNotification {
    let lnurl_pay = &push["lnurl_pay_receive"];
    assert_eq!(lnurl_pay["id"], record_id.to_string());
    lnurl_pay_notification::open(
        &NOTIFICATION_KEY,
        &record_id.to_string(),
        lnurl_pay["sealed"].as_str().unwrap(),
    )
    .unwrap()
}

fn alice_with_comment() -> LnurlPayReceiveNotification {
    LnurlPayReceiveNotification {
        amount_sat: delivered_vtxo().amount().to_sat(),
        payer_data: Some(LnurlPayReceivePayerData {
            name: Some("Alice Payer".to_string()),
            identifier: Some("alice@example.com".to_string()),
        }),
        comment: Some(COMMENT.to_string()),
    }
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
    let (payer_data, comment) = recipient
        .repo()
        .payer_data_and_comment(record_id)
        .await
        .unwrap();
    let payer_data = payer_data.unwrap();
    assert_eq!(payer_data.name.as_deref(), Some("Alice Payer"));
    assert_eq!(payer_data.identifier.as_deref(), Some("alice@example.com"));
    assert_eq!(comment.as_deref(), Some(COMMENT));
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

    // The push names the record and carries the payer data only the app can read.
    let vtxo = delivered_vtxo();
    let push = recipient.next_push_data();
    assert_eq!(push["notification_type"], "ark_payment_received");
    let lnurl_pay = &push["lnurl_pay_receive"];
    assert_eq!(lnurl_pay["id"], record_id.to_string());
    let sealed = lnurl_pay["sealed"].as_str().unwrap();
    assert!(!push.to_string().contains("Alice") && !push.to_string().contains("coffee"));
    assert_eq!(
        lnurl_pay_notification::open(&NOTIFICATION_KEY, &record_id.to_string(), sealed).unwrap(),
        LnurlPayReceiveNotification {
            amount_sat: vtxo.amount().to_sat(),
            payer_data: Some(LnurlPayReceivePayerData {
                name: Some("Alice Payer".to_string()),
                identifier: Some("alice@example.com".to_string()),
            }),
            comment: Some(COMMENT.to_string()),
        }
    );

    let (status, list) = recipient
        .post(
            &recipient.user,
            "/v0/lnurlp/receive_metadata/list",
            json!({}),
        )
        .await;
    assert_eq!(status, StatusCode::OK, "{list}");
    assert_eq!(
        list,
        json!({"items": [{
            "id": record_id.to_string(),
            "amount_sat": vtxo.amount().to_sat(),
            "target": {"type": "ark_output_vtxos", "vtxo_ids": [vtxo.id().to_string()]},
            "payer_data": {"name": "Alice Payer", "identifier": "alice@example.com"},
            "comment": COMMENT,
        }]})
    );

    // Another user can't acknowledge, and so delete, the recipient's record.
    let other = TestUser::new_with_key(&[0x5a; 32]);
    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, 'other@localhost')")
        .bind(other.pubkey().to_string())
        .execute(&recipient.state.db_pool)
        .await
        .unwrap();
    let ack = json!({"ids": [record_id.to_string()]});
    let (status, _) = recipient
        .post(&other, "/v0/lnurlp/receive_metadata/ack", ack.clone())
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(recipient.records().await.len(), 1);
    let (status, other_list) = recipient
        .post(&other, "/v0/lnurlp/receive_metadata/list", json!({}))
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(other_list, json!({"items": []}));

    let (status, _) = recipient
        .post(&recipient.user, "/v0/lnurlp/receive_metadata/ack", ack)
        .await;
    assert_eq!(status, StatusCode::OK);
    assert!(recipient.records().await.is_empty());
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
        .repo()
        .backdate_for_test(&recipient.pubkey, 121)
        .await
        .unwrap();
    assert!(recipient.deliver(3).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 3);
    assert_eq!(recipient.records().await[0].1, "awaiting_payment");
}

/// A delivery stored under a key since rotated away replays instead of failing until it expires.
#[tokio::test]
async fn a_delivery_stored_under_a_rotated_key_replays() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Pending));
    assert!(recipient.deliver(3).await.is_err());

    recipient
        .repo()
        .scramble_observations_for_test(&recipient.pubkey)
        .await
        .unwrap();
    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(3).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 3);
    assert_eq!(recipient.records().await[0].1, "ready");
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

    let (_, list) = recipient
        .post(
            &recipient.user,
            "/v0/lnurlp/receive_metadata/list",
            json!({}),
        )
        .await;
    assert_eq!(list["items"][0]["payer_data"], Value::Null);
    assert_eq!(list["items"][0]["comment"], Value::Null);
    assert_eq!(list["items"][0]["target"]["type"], "ark_output_vtxos");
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
}

#[tokio::test]
async fn a_full_quota_refuses_payer_data_but_not_the_payment() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    let address = recipient_address(delivered_vtxo()).to_string();
    for _ in 0..MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT {
        recipient
            .repo()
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
        recipient.records().await.len() as i64,
        MAX_ACTIVE_CORRELATIONS_PER_RECIPIENT
    );
}

#[tokio::test]
async fn expired_records_are_cleaned_up() {
    let barkd = ForwardingBarkd::new(Some(barkd_invoice()));
    let recipient = Recipient::new(barkd).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );
    let [(record_id, _)] = recipient.records().await.try_into().unwrap();

    recipient
        .repo()
        .set_expiry_for_test(
            record_id,
            Utc::now() - chrono::Duration::seconds(1),
            Utc::now() + chrono::Duration::days(1),
        )
        .await
        .unwrap();
    // The key was removed since: the cleanup still deletes the expired record.
    let mut keyless = (*recipient.state).clone();
    keyless.lnurl_pay_receive_metadata_repo = None;
    crate::cron::cleanup_lnurl_pay_receive_metadata(std::sync::Arc::new(keyless))
        .await
        .unwrap();
    assert!(!recipient.repo().contains_for_test(record_id).await.unwrap());
}

#[tokio::test]
async fn a_record_this_version_cannot_read_is_kept_for_one_that_can() {
    let invoice = barkd_invoice();
    let barkd = ForwardingBarkd::new(Some(invoice.clone()));
    let recipient = Recipient::new(barkd.clone()).await;
    assert_eq!(
        recipient.callback(Some(PAYER_DATA), None).await.0,
        StatusCode::OK
    );
    let [(record_id, _)] = recipient.records().await.try_into().unwrap();
    recipient
        .repo()
        .set_payload_version_for_test(record_id, 2)
        .await
        .unwrap();

    barkd.report(forwarded(&invoice, ForwardedReceiveStatus::Successful));
    assert!(recipient.deliver(2).await.is_err());
    assert_eq!(recipient.checkpoint().await, 0);
    assert!(recipient.repo().contains_for_test(record_id).await.unwrap());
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

#[tokio::test]
async fn the_push_token_registers_and_replaces_a_notification_key() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let tokens = PushTokenRepository::new(&recipient.state.db_pool);
    let register = |key: Option<String>| {
        let mut body = json!({"push_token": "cd".repeat(32), "provider": "apns"});
        if let Some(key) = key {
            body["notification_key"] = json!(key);
        }
        body
    };
    use base64::Engine;
    let key = base64::engine::general_purpose::STANDARD.encode([0x11; 32]);

    let (status, _) = recipient
        .post(
            &recipient.user,
            "/v0/register_push_token",
            register(Some(key)),
        )
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        tokens
            .find_notification_key(&recipient.pubkey)
            .await
            .unwrap(),
        Some([0x11; 32])
    );

    // Not 32 bytes: refused, and the stored key stays.
    let short = base64::engine::general_purpose::STANDARD.encode([0x11; 16]);
    let (status, _) = recipient
        .post(
            &recipient.user,
            "/v0/register_push_token",
            register(Some(short)),
        )
        .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(
        tokens
            .find_notification_key(&recipient.pubkey)
            .await
            .unwrap(),
        Some([0x11; 32])
    );

    // An app that doesn't send one (an older version after a restore) replaces it with none.
    let (status, _) = recipient
        .post(&recipient.user, "/v0/register_push_token", register(None))
        .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        tokens
            .find_notification_key(&recipient.pubkey)
            .await
            .unwrap(),
        None
    );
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
    let [(record_id, state)] = recipient.records().await.try_into().unwrap();
    assert_eq!(state, "awaiting_report");

    let (status, response) = recipient.report(&report_url, &delivered_ids()).await;
    assert_eq!(status, StatusCode::OK, "{response}");
    assert_eq!(response, json!({"status": "OK"}));
    // A payer that didn't get the answer sends the same report again.
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );

    assert!(recipient.deliver(9).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 9);
    assert_eq!(
        recipient.records().await,
        vec![(record_id, "ready".to_string())]
    );
    assert_eq!(
        opened_push(&recipient.next_push_data(), record_id),
        alice_with_comment()
    );
    let (_, list) = recipient
        .post(
            &recipient.user,
            "/v0/lnurlp/receive_metadata/list",
            json!({}),
        )
        .await;
    assert_eq!(
        list["items"][0]["target"],
        json!({"type": "ark_output_vtxos", "vtxo_ids": delivered_ids()})
    );
    assert_eq!(list["items"][0]["comment"], COMMENT);

    // Neither the payer data nor the report URL's capability reached the logs.
    assert!(!logs_contain("Alice"));
    assert!(!logs_contain("coffee"));
    assert!(!logs_contain(token));
}

#[tokio::test]
async fn a_delivery_waits_for_the_report_that_follows_it() {
    let mut recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    recipient.report_wait = Duration::from_secs(10);
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), Some(COMMENT))
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();
    let [(record_id, _)] = recipient.records().await.try_into().unwrap();

    // The mailbox delivers while the payer is still about to report.
    let (delivered, (status, _)) = tokio::join!(recipient.deliver(2), async {
        tokio::time::sleep(Duration::from_millis(400)).await;
        recipient.report(&report_url, &delivered_ids()).await
    });
    assert_eq!(status, StatusCode::OK);
    assert!(delivered.unwrap());
    assert_eq!(recipient.records().await[0].1, "ready");
    assert_eq!(
        opened_push(&recipient.next_push_data(), record_id),
        alice_with_comment()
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
    assert_eq!(recipient.checkpoint().await, 4);
    assert_eq!(recipient.next_push_data().get("lnurl_pay_receive"), None);
    assert_eq!(recipient.records().await[0].1, "awaiting_report");

    // The payer reports on a later pass; the app lists the record on its next sync.
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(recipient.records().await[0].1, "ready");
    let (_, list) = recipient
        .post(
            &recipient.user,
            "/v0/lnurlp/receive_metadata/list",
            json!({}),
        )
        .await;
    assert_eq!(list["items"][0]["payer_data"]["name"], "Alice Payer");
}

#[tokio::test]
async fn a_replay_after_a_late_report_moves_on() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let (_, response) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let report_url = response["report"].as_str().unwrap().to_string();
    assert!(recipient.deliver(4).await.unwrap());
    assert_eq!(
        recipient.report(&report_url, &delivered_ids()).await.0,
        StatusCode::OK
    );
    assert_eq!(recipient.records().await[0].1, "ready");

    // The worker stopped before its checkpoint committed: the message comes again, already bound.
    assert!(recipient.deliver(4).await.unwrap());
    assert_eq!(recipient.checkpoint().await, 4);
    assert_eq!(recipient.records().await[0].1, "ready");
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
    let sealed = recipient
        .repo()
        .swap_payload_for_test(record_id, vec![0; 32])
        .await
        .unwrap();
    let (status, body) = recipient.report(&report_url, &delivered_ids()).await;
    assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR);
    assert_eq!(body, Value::Null);
    assert_eq!(recipient.records().await[0].1, "awaiting_report");

    // The same report on a later pass binds the delivery the worker kept.
    recipient
        .repo()
        .swap_payload_for_test(record_id, sealed)
        .await
        .unwrap();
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
    let (_, later) = recipient.ark_callback(Some("vtxo"), None, None).await;
    let later = later["report"].as_str().unwrap().to_string();
    assert_eq!(
        recipient.report(&later, &delivered_ids()).await.0,
        StatusCode::OK
    );
    let states: Vec<_> = recipient
        .records()
        .await
        .into_iter()
        .map(|(_, state)| state)
        .collect();
    assert_eq!(states, ["awaiting_report", "awaiting_report"]);
}

#[tokio::test]
async fn a_report_binds_only_the_payment_it_names() {
    let recipient = Recipient::new(ForwardingBarkd::new(None)).await;
    let other_vtxo = vec![format!("{}:0", "ee".repeat(32))];
    let (_, first) = recipient
        .ark_callback(Some("vtxo"), Some(PAYER_DATA), None)
        .await;
    let first = first["report"].as_str().unwrap().to_string();
    let (_, second) = recipient.ark_callback(Some("vtxo"), None, None).await;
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
    let states: Vec<String> = recipient
        .records()
        .await
        .into_iter()
        .map(|(_, state)| state)
        .collect();
    assert_eq!(states, vec!["awaiting_report", "ready"]);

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
    assert!(recipient.records().await.is_empty());
}
