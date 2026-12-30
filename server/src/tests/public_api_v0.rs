use std::sync::{Arc, Mutex};

use crate::barkd_client::{ForwardingInvoice, ForwardingInvoiceProvider};
use crate::db::{
    fiat_rate_repo::FiatRateRepository, mailbox_authorization_repo::MailboxAuthorizationRepository,
    push_token_repo::PushTokenRepository, user_repo::UserRepository,
};
use crate::routes::public_api_v0::{
    GetK1, LnurlpDefaultResponse, LnurlpInvoiceResponse, Nip05Response,
};
use crate::tests::common::{TestUser, create_test_user, setup_test_app, setup_test_app_with_barkd};
use crate::types::{
    ApiErrorResponse, AppVersionCheckPayload, AppVersionInfo, FiatPricesPayload,
    FiatPricesResponse, HistoricalFiatPricePayload, HistoricalFiatPriceResponse, UserStatus,
};
use async_trait::async_trait;
use axum::body::Body;
use axum::http::{self, Request, StatusCode};
use bitcoin::secp256k1::{PublicKey, SecretKey};
use chrono::Utc;
use http_body_util::BodyExt;
use tower::ServiceExt;

#[derive(Debug, Clone, PartialEq, Eq)]
struct ForwardingInvoiceCall {
    address: String,
    amount_sat: u64,
    description: Option<String>,
}

enum ForwardingInvoiceResult {
    Invoice(String),
    Error,
}

struct TestForwardingInvoiceProvider {
    result: ForwardingInvoiceResult,
    calls: Mutex<Vec<ForwardingInvoiceCall>>,
}

impl TestForwardingInvoiceProvider {
    fn returning(invoice: &str) -> Self {
        Self {
            result: ForwardingInvoiceResult::Invoice(invoice.to_string()),
            calls: Mutex::new(Vec::new()),
        }
    }

    fn failing() -> Self {
        Self {
            result: ForwardingInvoiceResult::Error,
            calls: Mutex::new(Vec::new()),
        }
    }

    fn calls(&self) -> Vec<ForwardingInvoiceCall> {
        self.calls.lock().unwrap().clone()
    }
}

#[async_trait]
impl ForwardingInvoiceProvider for TestForwardingInvoiceProvider {
    async fn check_readiness(&self) -> anyhow::Result<()> {
        Ok(())
    }

    async fn create_invoice_for_address(
        &self,
        address: &str,
        amount_sat: u64,
        description: Option<&str>,
    ) -> anyhow::Result<ForwardingInvoice> {
        self.calls.lock().unwrap().push(ForwardingInvoiceCall {
            address: address.to_string(),
            amount_sat,
            description: description.map(str::to_string),
        });

        match &self.result {
            ForwardingInvoiceResult::Invoice(invoice) => Ok(ForwardingInvoice {
                invoice: invoice.clone(),
            }),
            ForwardingInvoiceResult::Error => anyhow::bail!("test barkd failure"),
        }
    }
}

fn test_ark_address(server_key_byte: u8) -> (PublicKey, String) {
    let server_secret_key = SecretKey::from_slice(&[server_key_byte; 32]).unwrap();
    let server_pubkey = PublicKey::from_secret_key(&crate::utils::SECP, &server_secret_key);
    let user_secret_key = SecretKey::from_slice(&[0x42; 32]).unwrap();
    let user_pubkey = PublicKey::from_secret_key(&crate::utils::SECP, &user_secret_key);
    let blinded_id = ark::mailbox::BlindedMailboxIdentifier::from_pubkey(user_pubkey);
    let address = ark::Address::builder()
        .testnet(true)
        .server_pubkey(server_pubkey)
        .pubkey_policy(user_pubkey)
        .delivery(ark::address::VtxoDelivery::ServerMailbox { blinded_id })
        .into_address()
        .unwrap();

    (server_pubkey, address.to_string())
}

const NOSTR_PUBKEY: &str = "b0635d6a9851d3aed0cd6c495b282167acf761729078d975fc341b22650b07b9";

#[tracing_test::traced_test]
#[tokio::test]
async fn test_nip05_request_returns_active_linked_user() {
    let (app, app_state, _guard) = setup_test_app().await;

    sqlx::query("INSERT INTO users (pubkey, lightning_address, nostr_pubkey) VALUES ($1, $2, $3)")
        .bind("wallet_pubkey")
        .bind("alice@localhost")
        .bind(NOSTR_PUBKEY)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/nostr.json?name=alice")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        response
            .headers()
            .get(http::header::ACCESS_CONTROL_ALLOW_ORIGIN)
            .unwrap(),
        "*"
    );
    assert_eq!(
        response.headers().get(http::header::CACHE_CONTROL).unwrap(),
        "public, max-age=60"
    );

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: Nip05Response = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        res.names.get("alice").map(String::as_str),
        Some(NOSTR_PUBKEY)
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_nip05_request_omits_unlinked_and_inactive_users() {
    let (app, app_state, _guard) = setup_test_app().await;

    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, $2)")
        .bind("unlinked_wallet_pubkey")
        .bind("unlinked@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO users (pubkey, lightning_address, nostr_pubkey, status) VALUES ($1, $2, $3, 'inactive')",
    )
    .bind("inactive_wallet_pubkey")
    .bind("inactive@localhost")
    .bind(NOSTR_PUBKEY)
    .execute(&app_state.db_pool)
    .await
    .unwrap();

    for name in ["unlinked", "inactive", "INVALID"] {
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(http::Method::GET)
                    .uri(format!("/.well-known/nostr.json?name={name}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();

        assert_eq!(response.status(), StatusCode::OK);
        let body = response.into_body().collect().await.unwrap().to_bytes();
        let res: Nip05Response = serde_json::from_slice(&body).unwrap();
        assert!(res.names.is_empty());
    }
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_cors_preflight() {
    let (app, _app_state, _guard) = setup_test_app().await;
    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::OPTIONS)
                .uri("/.well-known/lnurlp/test")
                .header(http::header::ORIGIN, "https://lightningdecoder.com")
                .header(http::header::ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .header(http::header::ACCESS_CONTROL_REQUEST_HEADERS, "content-type")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);
    for (header, value) in [
        (http::header::ACCESS_CONTROL_ALLOW_ORIGIN, "*"),
        (http::header::ACCESS_CONTROL_ALLOW_METHODS, "GET"),
        (http::header::ACCESS_CONTROL_ALLOW_HEADERS, "*"),
    ] {
        assert_eq!(response.headers().get(header).unwrap(), value);
    }
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_default() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test")
                .header(http::header::ORIGIN, "https://bitcoin.psycarlo.com")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        response
            .headers()
            .get(http::header::ACCESS_CONTROL_ALLOW_ORIGIN),
        Some(&http::HeaderValue::from_static("*"))
    );

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpDefaultResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.tag, "payRequest");
    assert_eq!(res.callback, "https://localhost/.well-known/lnurlp/test");
    assert_eq!(res.ark, None);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_advertises_address_for_matching_ark_server() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(format!("/.well-known/lnurlp/test?ark={server_pubkey}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpDefaultResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.ark.as_deref(), Some(ark_address.as_str()));
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_omits_address_for_different_ark_server() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    let (different_server_pubkey, _) = test_ark_address(0x12);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(format!(
                    "/.well-known/lnurlp/test?ark={different_server_pubkey}"
                ))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpDefaultResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.ark, None);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_ignores_deprecated_wallet_parameter() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?wallet=noahwallet")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpDefaultResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.tag, "payRequest");
    assert_eq!(res.callback, "https://localhost/.well-known/lnurlp/test");
    assert_eq!(res.ark, None);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_returns_matching_ark_address_without_mailbox() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(format!(
                    "/.well-known/lnurlp/test?amount=330000&ark={server_pubkey}"
                ))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpInvoiceResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.pr, "");
    assert_eq!(res.ark.as_deref(), Some(ark_address.as_str()));
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_uses_barkd_without_waking_device() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?amount=330000")
                .header(http::header::ORIGIN, "https://lightningdecoder.com")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(response.headers()[http::header::CACHE_CONTROL], "no-store");
    assert_eq!(
        response
            .headers()
            .get(http::header::ACCESS_CONTROL_ALLOW_ORIGIN),
        Some(&http::HeaderValue::from_static("*"))
    );

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpInvoiceResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.pr, "lnbc-forwarded");
    assert_eq!(res.ark.as_deref(), Some(ark_address.as_str()));
    assert_eq!(
        barkd.calls(),
        vec![ForwardingInvoiceCall {
            address: ark_address,
            amount_sat: 330,
            description: Some("Paying satoshis to test@localhost".to_string()),
        }]
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_prefers_negotiated_ark_over_barkd() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(format!(
                    "/.well-known/lnurlp/test?amount=330000&ark={server_pubkey}"
                ))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpInvoiceResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.pr, "");
    assert_eq!(res.ark.as_deref(), Some(ark_address.as_str()));
    assert!(res.verify.is_none());
    assert!(barkd.calls().is_empty());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_rejects_sub_sat_amount_before_barkd() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?amount=330001")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let err: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(err.code, "INVALID_ARGUMENT");
    assert_eq!(
        err.message,
        "Invoice amount must be a whole number of satoshis"
    );
    assert!(barkd.calls().is_empty());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_falls_back_when_barkd_fails() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::failing());
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?amount=330000")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let err: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(err.code, "INVALID_ARGUMENT");
    assert_eq!(
        err.message,
        "Lightning payments are not supported on this device right now."
    );
    assert_eq!(barkd.calls().len(), 1);
}

/// GETs an LNURL-pay URL and returns the status and the JSON body.
async fn lnurlp_get(app: axum::Router, uri: &str) -> (StatusCode, serde_json::Value) {
    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(uri)
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    let status = response.status();
    let body = response.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&body).unwrap())
}

#[tracing_test::traced_test]
#[tokio::test]
async fn lnurlp_verify_tracks_only_the_issued_invoice_and_withholds_unsettled_preimages() {
    use axum::{
        Json, Router,
        routing::{get, post},
    };
    use bitcoin::{
        Network,
        hashes::{Hash, sha256},
    };
    use serde_json::json;

    let invoice = crate::tests::common::test_invoice(Network::Regtest, 330_000, 7);
    let preimage = hex::encode([7; 32]);
    let history = Arc::new(Mutex::new(json!([])));
    let barkd = Router::new()
        .route(
            "/api/v1/lightning/receives/invoice/for-address",
            post({
                let response = Json(json!({"invoice": invoice}));
                move || std::future::ready(response.clone())
            }),
        )
        .route(
            "/api/v1/history",
            get({
                let history = history.clone();
                move || std::future::ready(Json(history.lock().unwrap().clone()))
            }),
        );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, barkd).await.unwrap() });
    let provider = crate::barkd_client::BarkdClient::new(
        &url,
        "test-token",
        Network::Regtest,
        std::time::Duration::from_secs(2),
    )
    .unwrap();
    let (app, state, _guard) = setup_test_app_with_barkd(Some(Arc::new(provider))).await;
    let (_, address) = test_ark_address(0x11);
    create_test_user(&state, &TestUser::new(), Some(&address)).await;
    let (_, callback) = lnurlp_get(app.clone(), "/.well-known/lnurlp/test?amount=330000").await;
    assert_eq!(callback["pr"], invoice);
    let verify = callback["verify"].as_str().unwrap();
    assert!(verify.starts_with("https://localhost/v0/lnurlp/verify/"));
    let (_, missing) = lnurlp_get(app.clone(), &format!("{verify}x")).await;
    assert_eq!(missing, json!({"status":"ERROR", "reason":"Not found"}));

    let unpaid = json!({"status":"OK", "settled":false, "preimage":null, "pr":invoice});
    assert_eq!(lnurlp_get(app.clone(), verify).await.1, unpaid);
    let movement = |status: &str, proof: Option<&str>| {
        json!([{
            "status": status,
            "subsystem": {"name":"bark.lightning_receive", "kind":"receive"},
            "metadata": {
                "payment_hash": sha256::Hash::hash(&[7; 32]).to_string(),
                "payment_preimage": proof,
                "htlc_vtxos": [format!("{}:0", "11".repeat(32))]
            },
            "sent_to": [{"destination":{"type":"ark", "value":address}, "amount_sat":329}]
        }])
    };
    for status in ["pending", "failed", "canceled"] {
        *history.lock().unwrap() = movement(status, Some(&preimage));
        assert_eq!(lnurlp_get(app.clone(), verify).await.1, unpaid);
    }
    assert!(!logs_contain("verification_failure"));
    let invalid_preimage = "ab".repeat(32);
    *history.lock().unwrap() = movement("successful", Some(&invalid_preimage));
    let (status, invalid) = lnurlp_get(app.clone(), verify).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        invalid,
        json!({"status":"ERROR", "reason":"Verification unavailable"})
    );
    assert!(logs_contain(
        r#""verification_failure":"barkd_verification_failed""#
    ));
    assert!(!logs_contain(verify.rsplit('/').next().unwrap()));
    assert!(!logs_contain(&invoice));
    assert!(!logs_contain(&invalid_preimage));

    *history.lock().unwrap() = movement("successful", None);
    assert_eq!(
        lnurlp_get(app.clone(), verify).await.1,
        json!({"status":"OK", "settled":true, "preimage":null, "pr":invoice})
    );
    *history.lock().unwrap() = movement("successful", Some(&preimage));
    let response = app
        .oneshot(Request::get(verify).body(Body::empty()).unwrap())
        .await
        .unwrap();
    assert_eq!(response.headers()[http::header::CACHE_CONTROL], "no-store");
    let body = response.into_body().collect().await.unwrap().to_bytes();
    assert_eq!(
        serde_json::from_slice::<serde_json::Value>(&body).unwrap(),
        json!({"status":"OK", "settled":true, "preimage":preimage, "pr":invoice})
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_lists_payment_options() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, $2)")
        .bind("other_pubkey")
        .bind("other@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    // Before the server knows its Ark server's key, `second` has no `operator`.
    let (status, with_ark) = lnurlp_get(app.clone(), "/.well-known/lnurlp/test").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        with_ark["paymentOptions"],
        serde_json::json!([
            {"id": "lightning", "type": "lightning"},
            {"id": "second", "type": "bark"},
        ])
    );

    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string().to_uppercase());
    let (_, with_operator) = lnurlp_get(app.clone(), "/.well-known/lnurlp/test").await;
    assert_eq!(
        with_operator["paymentOptions"][1],
        serde_json::json!({"id": "second", "type": "bark", "operator": server_pubkey.to_string()})
    );

    let (status, without_ark) = lnurlp_get(app, "/.well-known/lnurlp/other").await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        without_ark["paymentOptions"],
        serde_json::json!([{"id": "lightning", "type": "lightning"}])
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_callback_returns_the_ark_address_for_second() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    // No mailbox authorization or push token is needed, and barkd isn't asked. Released Noah
    // apps send an empty `comment=`.
    let (status, res) = lnurlp_get(
        app.clone(),
        &format!(
            "/.well-known/lnurlp/test?amount=330000&paymentOption=second&comment=&ark={server_pubkey}"
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        res,
        serde_json::json!({"paymentOption": "second", "paymentDestination": ark_address})
    );
    assert!(barkd.calls().is_empty());

    // Without a report (`reportMethod`) nothing ties the Ark payment to this request, so payer
    // data and a comment are refused rather than dropped unseen.
    let payer_data = "%7B%22name%22%3A%22Alice%22%7D";
    for query in ["comment=Hi".to_string(), format!("payerdata={payer_data}")] {
        let (status, res) = lnurlp_get(
            app.clone(),
            &format!("/.well-known/lnurlp/test?amount=330000&paymentOption=second&{query}"),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{query}");
        assert_eq!(res["code"], "INVALID_ARGUMENT", "{query}");
    }

    let (status, res) = lnurlp_get(
        app,
        "/.well-known/lnurlp/test?amount=330001&paymentOption=second",
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(res["message"], "Amount must be a whole number of satoshis");
    assert!(barkd.calls().is_empty());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_callback_with_lightning_option_ignores_ark_negotiation() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (server_pubkey, ark_address) = test_ark_address(0x11);
    *app_state.ark_server_pubkey.write().await = Some(server_pubkey.to_string());

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    // `paymentOption` picks the rail, so a matching `ark=` no longer returns the address.
    let (status, res) = lnurlp_get(
        app,
        &format!(
            "/.well-known/lnurlp/test?amount=330000&paymentOption=lightning&ark={server_pubkey}"
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(res["pr"], "lnbc-forwarded");
    assert!(
        res["verify"]
            .as_str()
            .unwrap()
            .starts_with("https://localhost/v0/lnurlp/verify/")
    );
    assert_eq!(res["paymentOption"], "lightning");
    assert_eq!(barkd.calls().len(), 1);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_callback_refuses_unsupported_payment_options() {
    let barkd = Arc::new(TestForwardingInvoiceProvider::returning("lnbc-forwarded"));
    let (app, app_state, _guard) = setup_test_app_with_barkd(Some(barkd.clone())).await;
    let (_, ark_address) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .bind(&ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, $2)")
        .bind("other_pubkey")
        .bind("other@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    // An option the service doesn't list, and `second` for a user without an Ark address.
    for uri in [
        "/.well-known/lnurlp/test?amount=330000&paymentOption=liquid",
        "/.well-known/lnurlp/other?amount=330000&paymentOption=second",
    ] {
        let (status, res) = lnurlp_get(app.clone(), uri).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{uri}");
        assert_eq!(res["message"], "Unsupported paymentOption", "{uri}");
    }
    assert!(barkd.calls().is_empty());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_omits_ark_address_when_user_has_none() {
    let (app, app_state, _guard) = setup_test_app().await;
    let (server_pubkey, _) = test_ark_address(0x11);

    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)")
        .bind("test_pubkey")
        .bind("test@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri(format!("/.well-known/lnurlp/test?ark={server_pubkey}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: LnurlpDefaultResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.ark, None);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_request_rejects_deregistered_user() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let pubkey = user.pubkey().to_string();
    create_test_user(&app_state, &user, None).await;

    UserRepository::new(&app_state.db_pool)
        .set_status(&pubkey, UserStatus::Deregistered)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test")
                .header(http::header::ORIGIN, "https://lightningdecoder.com")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        response
            .headers()
            .get(http::header::ACCESS_CONTROL_ALLOW_ORIGIN),
        Some(&http::HeaderValue::from_static("*"))
    );

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let err: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(err.code, "INVALID_ARGUMENT");
    assert_eq!(
        err.message,
        "Lightning payments are not available for this user right now."
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_rejects_missing_mailbox_authorization() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let pubkey = user.pubkey().to_string();
    create_test_user(&app_state, &user, None).await;

    PushTokenRepository::new(&app_state.db_pool)
        .upsert(&pubkey, "ExpoPushToken[test-token]")
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?amount=330000")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let err: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(err.code, "INVALID_ARGUMENT");
    assert_eq!(
        err.message,
        "Lightning payments require mailbox notifications to be enabled."
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_lnurlp_invoice_request_rejects_expired_mailbox_authorization() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let pubkey = user.pubkey().to_string();
    create_test_user(&app_state, &user, None).await;

    PushTokenRepository::new(&app_state.db_pool)
        .upsert(&pubkey, "ExpoPushToken[test-token]")
        .await
        .unwrap();
    MailboxAuthorizationRepository::new(&app_state.db_pool)
        .upsert(&pubkey, "deadbeef", "cafebabe", Utc::now().timestamp() - 60)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/.well-known/lnurlp/test?amount=330000")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let err: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(err.code, "INVALID_ARGUMENT");
    assert_eq!(
        err.message,
        "Lightning payments require mailbox notifications to be enabled."
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_get_k1() {
    let (app, app_state, _guard) = setup_test_app().await;

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::GET)
                .uri("/v0/getk1")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: GetK1 = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.tag, "login");
    assert!(
        app_state
            .k1_cache
            .contains(&res.k1)
            .await
            .expect("failed to verify k1 in Redis")
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_app_version_check() {
    let (app, _app_state, _guard) = setup_test_app().await;

    for (client_version, expected_update) in [("0.0.0", true), ("0.0.1", false), ("1.0.0", false)] {
        let payload = AppVersionCheckPayload {
            client_version: client_version.to_string(),
        };

        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(http::Method::POST)
                    .uri("/v0/app_version")
                    .header(http::header::CONTENT_TYPE, "application/json")
                    .body(Body::from(serde_json::to_string(&payload).unwrap()))
                    .unwrap(),
            )
            .await
            .unwrap();

        assert_eq!(response.status(), StatusCode::OK);

        let body = response.into_body().collect().await.unwrap().to_bytes();
        let res: AppVersionInfo = serde_json::from_slice(&body).unwrap();

        assert_eq!(res.minimum_required_version, "0.0.1");
        assert_eq!(res.update_required, expected_update);
    }

    let invalid = AppVersionCheckPayload {
        client_version: "invalid".to_string(),
    };
    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/app_version")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_string(&invalid).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_fiat_prices_returns_cached_typed_response() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    let observed_at = Utc::now();
    let repo = FiatRateRepository::new(&app_state.db_pool);
    repo.upsert_rate(
        "USD",
        observed_at.date_naive(),
        12345.67,
        observed_at,
        "test",
    )
    .await
    .unwrap();
    repo.upsert_rate(
        "BRL",
        observed_at.date_naive(),
        67890.12,
        observed_at,
        "test",
    )
    .await
    .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/prices")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&FiatPricesPayload {}).unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: FiatPricesResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.rates["USD"], 12345.67);
    assert_eq!(res.rates["BRL"], 67890.12);
    assert!(res.time > 0);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_historical_fiat_price_returns_cached_typed_response() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    let observed_at = Utc::now();
    let timestamp = observed_at.timestamp();
    let repo = FiatRateRepository::new(&app_state.db_pool);
    repo.upsert_rate(
        "KRW",
        observed_at.date_naive(),
        98765432.1,
        observed_at,
        "test",
    )
    .await
    .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/historical-price")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&HistoricalFiatPricePayload {
                        currency: "KRW".to_string(),
                        timestamp,
                    })
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: HistoricalFiatPriceResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.currency, "KRW");
    assert_eq!(res.rate, 98765432.1);
    assert_eq!(res.time, timestamp);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_historical_fiat_price_rejects_unsupported_currency() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/historical-price")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&HistoricalFiatPricePayload {
                        currency: "XYZ".to_string(),
                        timestamp: 1767139200,
                    })
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn test_lnurlp_any_push_token_gate_and_invoice_delivery() {
    use crate::tests::common::setup_test_app_with_push;
    use crate::types::NotificationData;
    use std::time::Duration;

    let (sender, mut deliveries) = tokio::sync::mpsc::unbounded_channel();
    let (app, state, _guard) = setup_test_app_with_push(None, Some(sender)).await;
    let user = TestUser::new();
    let pubkey = user.pubkey().to_string();
    create_test_user(&state, &user, None).await;
    let device_invoice = crate::tests::common::test_invoice(bitcoin::Network::Regtest, 330_000, 1);
    let tokens = PushTokenRepository::new(&state.db_pool);
    let mailbox = MailboxAuthorizationRepository::new(&state.db_pool);
    // First exercise no registration, then each transport independently.
    for token in [
        None,
        Some("ExpoPushToken[test-token]"),
        Some("https://1.1.1.1/up/native"),
    ] {
        if let Some(token) = token {
            tokens.upsert(&pubkey, token).await.unwrap();
        }
        mailbox
            .upsert(
                &pubkey,
                "deadbeef",
                "cafebabe",
                Utc::now().timestamp() + 3600,
            )
            .await
            .unwrap();
        let request = Request::builder()
            .uri("/.well-known/lnurlp/test?amount=330000")
            .body(Body::empty())
            .unwrap();
        if let Some(token) = token {
            let reply = async {
                let (target, push) =
                    tokio::time::timeout(Duration::from_secs(3), deliveries.recv())
                        .await
                        .unwrap()
                        .unwrap();
                assert_eq!(target, token);
                assert_eq!(push.priority, expo_push_notification_client::Priority::High);
                assert!(push.content_available);
                assert!(push.title.is_none() && push.body.is_none());
                let NotificationData::LightningInvoiceRequest(invoice) =
                    serde_json::from_str(&push.data).unwrap()
                else {
                    panic!("expected invoice request");
                };
                assert_eq!(invoice.amount, 330000);
                state
                    .invoice_store
                    .store(&pubkey, &invoice.transaction_id, &device_invoice)
                    .await
                    .unwrap();
            };
            let (response, ()) = tokio::join!(app.clone().oneshot(request), reply);
            let response = response.unwrap();
            assert_eq!(response.status(), StatusCode::OK);
            let body = response.into_body().collect().await.unwrap().to_bytes();
            let invoice: LnurlpInvoiceResponse = serde_json::from_slice(&body).unwrap();
            assert_eq!(invoice.pr, device_invoice);
            assert!(invoice.verify.is_none());
        } else {
            let response = app.clone().oneshot(request).await.unwrap();
            assert_eq!(response.status(), StatusCode::BAD_REQUEST);
            let body = response.into_body().collect().await.unwrap().to_bytes();
            let error: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
            assert_eq!(error.code, "INVALID_ARGUMENT");
            assert_eq!(
                error.message,
                "Lightning payments are not supported on this device right now."
            );
            assert!(deliveries.try_recv().is_err());
        }
    }
    // UnifiedPush does not bypass the active-mailbox requirement.
    tokens
        .upsert(&pubkey, "https://1.1.1.1/up/native")
        .await
        .unwrap();
    mailbox
        .upsert(&pubkey, "deadbeef", "cafebabe", Utc::now().timestamp() - 60)
        .await
        .unwrap();
    let response = app
        .oneshot(
            Request::builder()
                .uri("/.well-known/lnurlp/test?amount=330000")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    let body = response.into_body().collect().await.unwrap().to_bytes();
    let error: ApiErrorResponse = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        error.message,
        "Lightning payments require mailbox notifications to be enabled."
    );
    assert!(deliveries.try_recv().is_err());
}

#[tokio::test]
async fn test_lnurlp_device_invoice_must_come_from_the_payee_and_match_the_request() {
    use crate::routes::gated_api_v0::submit_invoice;
    use crate::tests::common::{setup_test_app_with_push, test_invoice};
    use crate::types::{AuthenticatedUser, NotificationData, SubmitInvoicePayload};
    use axum::{Extension, Json, extract::State};
    use bitcoin::Network::{Bitcoin, Regtest};
    use std::time::Duration;

    let (sender, mut deliveries) = tokio::sync::mpsc::unbounded_channel();
    let (app, state, _guard) = setup_test_app_with_push(None, Some(sender)).await;
    let payee = TestUser::new().pubkey().to_string();
    let other = TestUser::new_with_key(&[7; 32]).pubkey().to_string();
    create_test_user(&state, &TestUser::new(), None).await;
    PushTokenRepository::new(&state.db_pool)
        .upsert(&payee, "ExpoPushToken[test-token]")
        .await
        .unwrap();
    MailboxAuthorizationRepository::new(&state.db_pool)
        .upsert(
            &payee,
            "deadbeef",
            "cafebabe",
            Utc::now().timestamp() + 3600,
        )
        .await
        .unwrap();

    let good = test_invoice(Regtest, 330_000, 1);
    // (requested msat, who answers with what, the invoice the payer should get)
    let cases = [
        // Another account that learned the transaction ID answers first.
        (
            330_000,
            vec![
                (&other, test_invoice(Regtest, 330_000, 2)),
                (&payee, good.clone()),
            ],
            Some(&good),
        ),
        // The apps truncate msat to whole sats.
        (330_999, vec![(&payee, good.clone())], Some(&good)),
        (
            330_000,
            vec![(&payee, test_invoice(Regtest, 331_000, 1))],
            None,
        ),
        (
            330_000,
            vec![(&payee, test_invoice(Bitcoin, 330_000, 1))],
            None,
        ),
        (330_000, vec![(&payee, "not-an-invoice".to_string())], None),
    ];
    for (amount, answers, served) in cases {
        let request = Request::builder()
            .uri(format!("/.well-known/lnurlp/test?amount={amount}"))
            .body(Body::empty())
            .unwrap();
        let reply = async {
            let (_, push) = tokio::time::timeout(Duration::from_secs(3), deliveries.recv())
                .await
                .unwrap()
                .unwrap();
            let NotificationData::LightningInvoiceRequest(wanted) =
                serde_json::from_str(&push.data).unwrap()
            else {
                panic!("expected invoice request");
            };
            let answer_count = answers.len();
            for (idx, (key, invoice)) in answers.into_iter().enumerate() {
                let _ = submit_invoice(
                    State(state.clone()),
                    Extension(AuthenticatedUser { key: key.clone() }),
                    None,
                    Json(SubmitInvoicePayload {
                        invoice,
                        transaction_id: wanted.transaction_id.clone(),
                    }),
                )
                .await
                .unwrap();
                // Longer than one poll, so an answer the server accepts is served before the next.
                if idx + 1 < answer_count {
                    tokio::time::sleep(Duration::from_millis(700)).await;
                }
            }
        };
        let (response, ()) = tokio::join!(app.clone().oneshot(request), reply);
        let response = response.unwrap();
        let status = response.status();
        let body = response.into_body().collect().await.unwrap().to_bytes();
        match served {
            Some(invoice) => {
                assert_eq!(status, StatusCode::OK, "amount {amount}");
                let reply: LnurlpInvoiceResponse = serde_json::from_slice(&body).unwrap();
                assert_eq!(&reply.pr, invoice, "amount {amount}");
            }
            None => assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR),
        }
    }
}

#[tokio::test]
async fn test_root_and_health_answer_their_own_status() {
    let (app, _, _guard) = setup_test_app().await;
    for (path, expected) in [("/", StatusCode::NO_CONTENT), ("/health", StatusCode::OK)] {
        let response = app
            .clone()
            .oneshot(Request::builder().uri(path).body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), expected, "GET {path}");
        let body = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .unwrap();
        assert!(body.is_empty(), "GET {path} body");
    }
}
