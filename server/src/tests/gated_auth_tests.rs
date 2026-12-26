use ark::{ProtocolEncoding, mailbox::MailboxAuthorization};
use axum::body::Body;
use axum::http::{self, Request, StatusCode};
use bitcoin::secp256k1::{Keypair, SecretKey};
use chrono::{Duration, Local, Utc};
use deadpool_redis::redis::AsyncCommands;
use http_body_util::BodyExt;
use serde_json::json;
use tower::ServiceExt;

use crate::cache::redis_client::RedisClient;
use crate::db::user_repo::UserRepository;
use crate::tests::common::{TestUser, create_test_user, setup_test_app};
use crate::types::{AuthLoginResponse, RegisterResponse, UserStatus};
use crate::utils::make_k1;

fn test_mailbox_authorization(expiry: chrono::DateTime<Local>) -> (String, i64, String) {
    let secret_key = SecretKey::from_slice(&[0x42; 32]).unwrap();
    let mailbox_key = Keypair::from_secret_key(&crate::utils::SECP, &secret_key);
    let expiry = jiff::Timestamp::from_second(expiry.timestamp()).unwrap();
    let authorization = MailboxAuthorization::new(&mailbox_key, expiry);

    (
        authorization.mailbox().serialize_hex(),
        authorization.expiry().as_second(),
        authorization.serialize_hex(),
    )
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_auth_login_success() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let k1 = make_k1(&app_state.k1_cache)
        .await
        .expect("failed to create k1");
    let auth_payload = user.auth_payload(&k1);

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/auth/login")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_vec(&auth_payload).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: AuthLoginResponse = serde_json::from_slice(&body).unwrap();

    assert!(!res.access_token.is_empty());
    assert_eq!(res.token_type, "Bearer");
    assert_eq!(res.expires_in_seconds, 24 * 60 * 60);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_auth_login_reused_k1_is_rejected() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let k1 = make_k1(&app_state.k1_cache)
        .await
        .expect("failed to create k1");
    let auth_payload = user.auth_payload(&k1);

    let first_response = app
        .clone()
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/auth/login")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_vec(&auth_payload).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(first_response.status(), StatusCode::OK);

    let second_response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/auth/login")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_vec(&auth_payload).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(second_response.status(), StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn test_auth_login_preserves_other_redis_keys() {
    let (app, app_state, _guard) = setup_test_app().await;
    let client = RedisClient::new(&app_state.config.redis_url).unwrap();
    let mut conn = client.raw_connection().await.unwrap();
    let timestamp = Utc::now().timestamp().to_string();
    let challenge_shaped_key = format!("{}_{}", "ab".repeat(32), timestamp);
    let entries = [
        ("maintenance:last_round_timestamp", "1234567890"),
        ("maintenance:round_counter", "5"),
        ("invoice:victim-tx", "lnbc-test-invoice"),
        ("email_verification:victim:code", "123456"),
        ("email_verification:victim:email", "test@example.com"),
        (challenge_shaped_key.as_str(), timestamp.as_str()),
    ];

    for (key, value) in entries {
        let _: () = conn.set(key, value).await.unwrap();
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(http::Method::POST)
                    .uri("/v0/auth/login")
                    .header(http::header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        json!({ "k1": key, "key": "00", "sig": "00" }).to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();

        let remaining: Option<String> = conn.get(key).await.unwrap();
        assert_eq!(remaining.as_deref(), Some(value), "key deleted: {key}");
        assert_eq!(response.status(), StatusCode::BAD_REQUEST, "key: {key}");
    }
    // Remove non-namespaced fixture keys that `clear_server_keys` intentionally preserves.
    let _: () = conn
        .del(&[challenge_shaped_key.as_str(), "invoice:victim-tx"])
        .await
        .unwrap();
}

#[tokio::test]
async fn test_auth_login_rejects_malformed_k1_before_consuming_it() {
    let (app, app_state, _guard) = setup_test_app().await;
    let timestamp = Utc::now().timestamp() as u64;
    let hex = "ab".repeat(32);
    let malformed = [
        String::new(),
        hex.clone(),
        format!("{}_{}", "ab".repeat(31), timestamp),
        format!("{}_{}", "ab".repeat(33), timestamp),
        format!("{}_{}", "gg".repeat(32), timestamp),
        format!("{}_{}", hex.to_uppercase(), timestamp),
        format!("{hex}_"),
        format!("{hex}_+{timestamp}"),
        format!("{hex}_-{timestamp}"),
        format!("{hex}_{timestamp}_extra"),
        format!("{hex}_18446744073709551616"),
    ];

    for k1 in malformed {
        app_state
            .k1_cache
            .insert_with_timestamp(&k1, timestamp)
            .await
            .unwrap();
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(http::Method::POST)
                    .uri("/v0/auth/login")
                    .header(http::header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        json!({ "k1": k1, "key": "00", "sig": "00" }).to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();

        assert_eq!(response.status(), StatusCode::BAD_REQUEST);
        assert!(app_state.k1_cache.contains(&k1).await.unwrap());
    }
}

#[tokio::test]
async fn test_k1_store_namespace_ttl_and_atomic_consumption() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let store = &app_state.k1_cache;
    let k1 = store.issue_k1().await.unwrap();
    let client = RedisClient::new(&app_state.config.redis_url).unwrap();
    let mut conn = client.raw_connection().await.unwrap();

    let raw_exists: bool = conn.exists(&k1).await.unwrap();
    assert!(!raw_exists);
    let ttl: i64 = conn.ttl(format!("k1:{k1}")).await.unwrap();
    assert!((1..=600).contains(&ttl));

    let _: () = conn.set(&k1, 42).await.unwrap();
    let (first, second) = tokio::join!(store.take(&k1), store.take(&k1));
    assert_ne!(first.unwrap(), second.unwrap());
    assert!(!store.contains(&k1).await.unwrap());
    assert!(!store.take(&k1).await.unwrap());

    store.insert_with_timestamp(&k1, 42).await.unwrap();
    assert!(store.contains(&k1).await.unwrap());
    store.remove(&k1).await.unwrap();
    assert!(!store.contains(&k1).await.unwrap());
    let raw_value: i64 = conn.get(&k1).await.unwrap();
    assert_eq!(raw_value, 42);
    // Remove non-namespaced fixture key that `clear_server_keys` intentionally preserves.
    let _: () = conn.del(&k1).await.unwrap();
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_register_new_user() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let access_token = user.access_token(&app_state);

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/register")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "ln_address": "test@localhost"
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: RegisterResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.status, "OK");
    assert!(res.event.is_some());
    assert_eq!(res.lightning_address, Some("test@localhost".to_string()));
    assert!(!res.is_email_verified);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_register_existing_user() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let access_token = user.access_token(&app_state);

    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, $2)")
        .bind(user.pubkey().to_string())
        .bind("existing@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/register")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "ln_address": "test@localhost"
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let body = response.into_body().collect().await.unwrap().to_bytes();
    let res: RegisterResponse = serde_json::from_slice(&body).unwrap();

    assert_eq!(res.status, "OK");
    assert!(res.event.is_none());
    assert_eq!(
        res.lightning_address,
        Some("existing@localhost".to_string())
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_auth_login_invalid_signature() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let k1 = make_k1(&app_state.k1_cache)
        .await
        .expect("failed to create k1");
    let mut auth_payload = user.auth_payload(&k1);
    auth_payload.sig = "invalid_sig".to_string();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/auth/login")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_vec(&auth_payload).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_auth_login_expired_k1() {
    let (app, app_state, _guard) = setup_test_app().await;

    let k1_hex = "5a9b8f7c6d5e4d3c2b1a0f9e8d7c6b5a4d3c2b1a0f9e8d7c6b5a4d3c2b1a0f9e";
    let old_timestamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs()
        - 700;
    let k1 = format!("{}_{}", k1_hex, old_timestamp);

    app_state
        .k1_cache
        .insert_with_timestamp(&k1, old_timestamp)
        .await
        .expect("failed to insert expired k1");

    let user = TestUser::new();
    let auth_payload = user.auth_payload(&k1);

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/auth/login")
                .header(http::header::CONTENT_TYPE, "application/json")
                .body(Body::from(serde_json::to_vec(&auth_payload).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_register_push_token_rejects_private_endpoint_without_replacing_token() {
    let (app, app_state, _guard) = setup_test_app().await;

    let user = TestUser::new();
    let pubkey = user.pubkey().to_string();
    let access_token = user.access_token(&app_state);

    sqlx::query("INSERT INTO users (pubkey, lightning_address) VALUES ($1, $2)")
        .bind(&pubkey)
        .bind("existing@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    use crate::db::push_token_repo::PushTokenRepository;
    let push_token_repo = PushTokenRepository::new(&app_state.db_pool);
    push_token_repo
        .upsert(&pubkey, "ExpoPushToken[existing-token]")
        .await
        .unwrap();
    let user_repo = UserRepository::new(&app_state.db_pool);
    user_repo
        .set_status(&pubkey, UserStatus::Deregistered)
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/register_push_token")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "push_token": "https://127.0.0.1/up/secret-topic"
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        push_token_repo
            .find_by_pubkey(&pubkey)
            .await
            .unwrap()
            .unwrap(),
        "ExpoPushToken[existing-token]"
    );
    assert_eq!(
        user_repo
            .find_by_pubkey(&pubkey)
            .await
            .unwrap()
            .unwrap()
            .status,
        UserStatus::Deregistered
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;
    let (mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(60));

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": &mailbox_id,
                        "expiry": expiry,
                        "encoded": &encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let record = mailbox_repo
        .find_by_pubkey(&user.pubkey().to_string())
        .await
        .unwrap()
        .unwrap();

    assert_eq!(record.mailbox_id, mailbox_id);
    assert_eq!(record.authorization_hex, encoded);
    assert!(record.authorization_expires_at > Utc::now().timestamp());
    assert_eq!(record.auth_version, 1);
    assert_eq!(record.last_checkpoint, 0);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_invalid_hex() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": "deadbeef",
                        "expiry": Utc::now().timestamp() + 60,
                        "encoded": "not-hex"
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let record = mailbox_repo
        .find_by_pubkey(&user.pubkey().to_string())
        .await
        .unwrap();
    assert!(record.is_none());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_invalid_mailbox_id_hex() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;
    let (_mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(60));

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": "mailbox-123",
                        "expiry": expiry,
                        "encoded": &encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let record = mailbox_repo
        .find_by_pubkey(&user.pubkey().to_string())
        .await
        .unwrap();
    assert!(record.is_none());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_past_expiry() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;
    let (mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() - Duration::seconds(60));

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": &mailbox_id,
                        "expiry": expiry,
                        "encoded": &encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_expiry_beyond_max_ttl() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    let max_ttl_secs = 90 * 24 * 60 * 60;
    let (mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(max_ttl_secs + 1));

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": &mailbox_id,
                        "expiry": expiry,
                        "encoded": &encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_expiry_mismatch() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;
    let (mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(60));

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": &mailbox_id,
                        "expiry": expiry + 1,
                        "encoded": &encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_authorize_mailbox_rejects_invalid_signature() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;
    let (mailbox_id, expiry, encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(60));
    let mut encoded_bytes = hex::decode(&encoded).unwrap();
    let last_index = encoded_bytes.len() - 1;
    encoded_bytes[last_index] ^= 0x01;
    let invalid_encoded = hex::encode(encoded_bytes);

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/authorize")
                .header(http::header::CONTENT_TYPE, "application/json")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::from(
                    serde_json::to_vec(&json!({
                        "mailbox_id": &mailbox_id,
                        "expiry": expiry,
                        "encoded": &invalid_encoded
                    }))
                    .unwrap(),
                ))
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_revoke_mailbox_authorization() {
    let (app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    let access_token = user.access_token(&app_state);
    create_test_user(&app_state, &user, None).await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    mailbox_repo
        .upsert(
            &user.pubkey().to_string(),
            "deadbeef",
            "deadbeef",
            Utc::now().timestamp() + 60,
        )
        .await
        .unwrap();

    let response = app
        .oneshot(
            Request::builder()
                .method(http::Method::POST)
                .uri("/v0/mailbox/revoke")
                .header(
                    http::header::AUTHORIZATION,
                    format!("Bearer {}", access_token),
                )
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();

    assert_eq!(response.status(), StatusCode::OK);

    let active_record = mailbox_repo
        .find_by_pubkey(&user.pubkey().to_string())
        .await
        .unwrap();
    assert!(active_record.is_none());

    let revoked_record = mailbox_repo
        .find_revoked_by_pubkey(&user.pubkey().to_string())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(revoked_record.mailbox_id, "deadbeef");
    assert_eq!(revoked_record.last_checkpoint, 0);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_has_active_authorization_requires_active_status() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    create_test_user(&app_state, &user, None).await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let pubkey = user.pubkey().to_string();
    mailbox_repo
        .upsert(&pubkey, "deadbeef", "cafebabe", Utc::now().timestamp() + 60)
        .await
        .unwrap();

    assert!(
        mailbox_repo
            .has_active_authorization(&pubkey, Utc::now().timestamp())
            .await
            .unwrap()
    );

    sqlx::query("UPDATE mailbox_authorizations SET status = 'expired' WHERE pubkey = $1")
        .bind(&pubkey)
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    assert!(
        !mailbox_repo
            .has_active_authorization(&pubkey, Utc::now().timestamp())
            .await
            .unwrap()
    );
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_mark_expired_mailbox_authorizations_updates_only_active_expired_rows() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user1 = TestUser::new_with_key(&[0xa1; 32]);
    let user2 = TestUser::new_with_key(&[0xa2; 32]);
    let user3 = TestUser::new_with_key(&[0xa3; 32]);
    for (user, address) in [
        (&user1, "expired-active@localhost"),
        (&user2, "future-active@localhost"),
        (&user3, "expired-invalid@localhost"),
    ] {
        sqlx::query(
            "INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)",
        )
        .bind(user.pubkey().to_string())
        .bind(address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    }

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let now = Utc::now().timestamp();
    mailbox_repo
        .upsert(
            &user1.pubkey().to_string(),
            "deadbeef",
            "cafebabe",
            now - 60,
        )
        .await
        .unwrap();
    mailbox_repo
        .upsert(
            &user2.pubkey().to_string(),
            "feedface",
            "cafed00d",
            now + 60,
        )
        .await
        .unwrap();
    mailbox_repo
        .upsert(&user3.pubkey().to_string(), "badc0de", "c001d00d", now - 60)
        .await
        .unwrap();
    sqlx::query(
        "UPDATE mailbox_authorizations
         SET status = 'invalid',
             lease_owner = 'worker-a',
             lease_expires_at = now() + interval '1 minute',
             next_retry_at = now() + interval '1 minute'
         WHERE pubkey = $1",
    )
    .bind(user3.pubkey().to_string())
    .execute(&app_state.db_pool)
    .await
    .unwrap();

    let affected = mailbox_repo.mark_expired_authorizations(now).await.unwrap();

    assert_eq!(affected, 1);
    let rows = sqlx::query_as::<_, (String, String, Option<String>)>(
        "SELECT pubkey, status, lease_owner FROM mailbox_authorizations ORDER BY pubkey",
    )
    .fetch_all(&app_state.db_pool)
    .await
    .unwrap();

    assert!(rows.iter().any(|(pubkey, status, lease_owner)| {
        pubkey == &user1.pubkey().to_string() && status == "expired" && lease_owner.is_none()
    }));
    assert!(rows.iter().any(|(pubkey, status, _)| {
        pubkey == &user2.pubkey().to_string() && status == "active"
    }));
    assert!(rows.iter().any(|(pubkey, status, lease_owner)| {
        pubkey == &user3.pubkey().to_string() && status == "invalid" && lease_owner.is_some()
    }));
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_backfill_mailbox_authorizations_classifies_existing_rows() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let users = [
        (
            TestUser::new_with_key(&[0xb1; 32]),
            "valid-backfill@localhost",
        ),
        (
            TestUser::new_with_key(&[0xb2; 32]),
            "normalize-backfill@localhost",
        ),
        (
            TestUser::new_with_key(&[0xb3; 32]),
            "expired-backfill@localhost",
        ),
        (
            TestUser::new_with_key(&[0xb4; 32]),
            "invalid-backfill@localhost",
        ),
    ];
    for (user, address) in &users {
        sqlx::query(
            "INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)",
        )
        .bind(user.pubkey().to_string())
        .bind(address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    }

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let (valid_mailbox_id, valid_expiry, valid_encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(60));
    mailbox_repo
        .upsert(
            &users[0].0.pubkey().to_string(),
            &valid_mailbox_id,
            &valid_encoded,
            valid_expiry,
        )
        .await
        .unwrap();

    let (normalize_mailbox_id, normalize_expiry, normalize_encoded) =
        test_mailbox_authorization(Local::now() + Duration::seconds(120));
    mailbox_repo
        .upsert(
            &users[1].0.pubkey().to_string(),
            &normalize_mailbox_id.to_ascii_uppercase(),
            &normalize_encoded.to_ascii_uppercase(),
            normalize_expiry + 30,
        )
        .await
        .unwrap();

    let (expired_mailbox_id, expired_expiry, expired_encoded) =
        test_mailbox_authorization(Local::now() - Duration::seconds(60));
    mailbox_repo
        .upsert(
            &users[2].0.pubkey().to_string(),
            &expired_mailbox_id,
            &expired_encoded,
            expired_expiry + 120,
        )
        .await
        .unwrap();

    mailbox_repo
        .upsert(
            &users[3].0.pubkey().to_string(),
            "deadbeef",
            "not-protocol-hex",
            Utc::now().timestamp() + 60,
        )
        .await
        .unwrap();

    let report = crate::mailbox_auth::backfill_mailbox_authorizations(&app_state.db_pool, false)
        .await
        .unwrap();

    assert_eq!(report.checked, 4);
    assert_eq!(report.valid, 1);
    assert_eq!(report.normalized, 1);
    assert_eq!(report.expired, 1);
    assert_eq!(report.invalid, 1);

    let normalized = mailbox_repo
        .find_by_pubkey(&users[1].0.pubkey().to_string())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(normalized.mailbox_id, normalize_mailbox_id);
    assert_eq!(normalized.authorization_hex, normalize_encoded);
    assert_eq!(normalized.authorization_expires_at, normalize_expiry);

    let statuses = sqlx::query_as::<_, (String, String)>(
        "SELECT pubkey, status FROM mailbox_authorizations ORDER BY pubkey",
    )
    .fetch_all(&app_state.db_pool)
    .await
    .unwrap();
    assert!(statuses.iter().any(|(pubkey, status)| {
        pubkey == &users[2].0.pubkey().to_string() && status == "expired"
    }));
    assert!(statuses.iter().any(|(pubkey, status)| {
        pubkey == &users[3].0.pubkey().to_string() && status == "invalid"
    }));
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_claim_runnable_mailboxes_is_exclusive_per_worker() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new_with_key(&[0x91; 32]);
    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)")
        .bind(user.pubkey().to_string())
        .bind("claim-exclusive@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    mailbox_repo
        .upsert(
            &user.pubkey().to_string(),
            "deadbeef",
            "cafebabe",
            Utc::now().timestamp() + 60,
        )
        .await
        .unwrap();

    let now = Utc::now();
    let lease_until = now + chrono::TimeDelta::seconds(30);
    let first_claim = mailbox_repo
        .claim_runnable(now, "worker-a", lease_until, 10, &[])
        .await
        .unwrap();
    let second_claim = mailbox_repo
        .claim_runnable(now, "worker-b", lease_until, 10, &[])
        .await
        .unwrap();

    assert_eq!(first_claim.len(), 1);
    assert_eq!(first_claim[0].pubkey, user.pubkey().to_string());
    assert_eq!(second_claim.len(), 0);

    let last_connected_at = sqlx::query_scalar::<_, Option<chrono::DateTime<Utc>>>(
        "SELECT last_connected_at
         FROM mailbox_authorizations
         WHERE pubkey = $1",
    )
    .bind(user.pubkey().to_string())
    .fetch_one(&app_state.db_pool)
    .await
    .unwrap();
    assert!(last_connected_at.is_some());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_claim_runnable_skips_rows_already_leased_by_same_worker() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user1 = TestUser::new_with_key(&[0x92; 32]);
    let user2 = TestUser::new_with_key(&[0x93; 32]);
    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)")
        .bind(user1.pubkey().to_string())
        .bind("claim-same-worker-1@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();
    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)")
        .bind(user2.pubkey().to_string())
        .bind("claim-same-worker-2@localhost")
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);

    mailbox_repo
        .upsert(
            &user1.pubkey().to_string(),
            "deadbeef",
            "cafebabe",
            Utc::now().timestamp() + 60,
        )
        .await
        .unwrap();
    mailbox_repo
        .upsert(
            &user2.pubkey().to_string(),
            "feedface",
            "cafed00d",
            Utc::now().timestamp() + 60,
        )
        .await
        .unwrap();

    let now = Utc::now();
    let lease_until = now + chrono::TimeDelta::seconds(30);

    sqlx::query(
        "UPDATE mailbox_authorizations
         SET lease_owner = $2,
             lease_expires_at = $3
         WHERE pubkey = $1",
    )
    .bind(user1.pubkey().to_string())
    .bind("worker-a")
    .bind(lease_until)
    .execute(&app_state.db_pool)
    .await
    .unwrap();

    let claimed = mailbox_repo
        .claim_runnable(now, "worker-a", lease_until, 2, &[])
        .await
        .unwrap();

    assert_eq!(claimed.len(), 1);
    assert_eq!(claimed[0].pubkey, user2.pubkey().to_string());
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_count_claimable_without_push_target() {
    let (_app, app_state, _guard) = setup_test_app().await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    use crate::db::push_token_repo::PushTokenRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let push_token_repo = PushTokenRepository::new(&app_state.db_pool);
    let now = Utc::now();

    // (key, push token, authorization lifetime in seconds)
    let mailboxes = [
        ([0xa1; 32], Some("ExpoPushToken[test-token]"), 60),
        ([0xa2; 32], Some("https://push.example.com/up/test"), 60),
        ([0xa3; 32], None, 60),
        ([0xa4; 32], None, 60),
        ([0xa5; 32], None, -60),
    ];
    for (index, (key, push_token, lifetime_secs)) in mailboxes.iter().enumerate() {
        let pubkey = TestUser::new_with_key(key).pubkey().to_string();
        sqlx::query(
            "INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)",
        )
        .bind(&pubkey)
        .bind(format!("no-push-target-{index}@localhost"))
        .execute(&app_state.db_pool)
        .await
        .unwrap();
        if let Some(push_token) = push_token {
            push_token_repo.upsert(&pubkey, push_token).await.unwrap();
        }
        mailbox_repo
            .upsert(
                &pubkey,
                "deadbeef",
                "cafebabe",
                now.timestamp() + lifetime_secs,
            )
            .await
            .unwrap();
    }

    // A mailbox that another worker is streaming still counts.
    sqlx::query(
        "UPDATE mailbox_authorizations
         SET lease_owner = 'worker-a',
             lease_expires_at = $2
         WHERE pubkey = $1",
    )
    .bind(TestUser::new_with_key(&[0xa4; 32]).pubkey().to_string())
    .bind(now + chrono::TimeDelta::seconds(30))
    .execute(&app_state.db_pool)
    .await
    .unwrap();

    let count = mailbox_repo
        .count_claimable_without_push_target(now.timestamp())
        .await
        .unwrap();
    assert_eq!(count, 2);
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_release_all_claims_frees_only_that_workers_leases() {
    let (_app, app_state, _guard) = setup_test_app().await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let pubkeys = [[0xb2; 32], [0xb3; 32], [0xb4; 32]]
        .map(|key| TestUser::new_with_key(&key).pubkey().to_string());
    for (index, pubkey) in pubkeys.iter().enumerate() {
        sqlx::query(
            "INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)",
        )
        .bind(pubkey)
        .bind(format!("release-all-{index}@localhost"))
        .execute(&app_state.db_pool)
        .await
        .unwrap();
        mailbox_repo
            .upsert(pubkey, "deadbeef", "cafebabe", Utc::now().timestamp() + 60)
            .await
            .unwrap();
    }

    let now = Utc::now();
    let lease_until = now + chrono::TimeDelta::seconds(120);
    let claimed = mailbox_repo
        .claim_runnable(now, "worker-a", lease_until, 10, &[])
        .await
        .unwrap();
    assert_eq!(claimed.len(), 3);
    sqlx::query("UPDATE mailbox_authorizations SET lease_owner = 'worker-b' WHERE pubkey = $1")
        .bind(&pubkeys[2])
        .execute(&app_state.db_pool)
        .await
        .unwrap();

    let released = mailbox_repo.release_all_claims("worker-a").await.unwrap();
    assert_eq!(released, 2);

    // A replacement worker can claim the released rows straight away, while
    // the row another worker holds stays leased.
    let mut reclaimed = mailbox_repo
        .claim_runnable(now, "worker-c", lease_until, 10, &[])
        .await
        .unwrap()
        .into_iter()
        .map(|mailbox| mailbox.pubkey)
        .collect::<Vec<_>>();
    reclaimed.sort();
    let mut expected = pubkeys[..2].to_vec();
    expected.sort();
    assert_eq!(reclaimed, expected);
}

/// Never finishes and ignores cancellation, like a session stuck in an RPC.
struct StuckMailboxTransport {
    started: std::sync::Arc<tokio::sync::Notify>,
}

#[async_trait::async_trait]
impl crate::mailbox_worker::MailboxTransport for StuckMailboxTransport {
    async fn run_session(
        &self,
        _app_state: crate::AppState,
        _mailbox: crate::db::mailbox_authorization_repo::ActiveMailboxAuthorization,
        _session: crate::mailbox_worker::MailboxSessionContext,
    ) -> anyhow::Result<crate::mailbox_worker::MailboxSessionOutcome> {
        self.started.notify_one();
        std::future::pending().await
    }
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_mailbox_worker_shutdown_releases_its_leases() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new_with_key(&[0xb5; 32]);
    create_test_user(&app_state, &user, None).await;
    let pubkey = user.pubkey().to_string();

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    use crate::mailbox_worker::{MailboxWorker, MailboxWorkerConfig};
    MailboxAuthorizationRepository::new(&app_state.db_pool)
        .upsert(
            &pubkey,
            "deadbeef",
            "cafebabe",
            Utc::now().timestamp() + 3600,
        )
        .await
        .unwrap();

    let started = std::sync::Arc::new(tokio::sync::Notify::new());
    let worker = MailboxWorker::new(
        app_state.clone(),
        std::sync::Arc::new(StuckMailboxTransport {
            started: started.clone(),
        }),
        MailboxWorkerConfig::default(),
    );
    let shutdown = tokio_util::sync::CancellationToken::new();
    let run = tokio::spawn({
        let shutdown = shutdown.clone();
        async move { worker.run(shutdown).await }
    });

    let lease = || async {
        sqlx::query_as::<_, (Option<String>, Option<chrono::DateTime<Utc>>)>(
            "SELECT lease_owner, lease_expires_at FROM mailbox_authorizations WHERE pubkey = $1",
        )
        .bind(&pubkey)
        .fetch_one(&app_state.db_pool)
        .await
        .unwrap()
    };

    tokio::time::timeout(std::time::Duration::from_secs(10), started.notified())
        .await
        .expect("the worker should start a session");
    assert!(lease().await.0.is_some());

    shutdown.cancel();
    tokio::time::timeout(std::time::Duration::from_secs(10), run)
        .await
        .expect("shutdown should not wait on the stuck session")
        .unwrap()
        .unwrap();
    assert_eq!(lease().await, (None, None));
}

/// Fails every session, after its stream was open for `stream_age` or before it opened, and
/// keeps every database connection busy for `db_busy` after that.
struct FailingMailboxTransport {
    stream_age: Option<std::time::Duration>,
    db_busy: std::time::Duration,
}

#[async_trait::async_trait]
impl crate::mailbox_worker::MailboxTransport for FailingMailboxTransport {
    async fn run_session(
        &self,
        app_state: crate::AppState,
        _mailbox: crate::db::mailbox_authorization_repo::ActiveMailboxAuthorization,
        session: crate::mailbox_worker::MailboxSessionContext,
    ) -> anyhow::Result<crate::mailbox_worker::MailboxSessionOutcome> {
        let mut connections = Vec::new();
        for _ in 0..app_state.db_pool.options().get_max_connections() {
            connections.push(app_state.db_pool.acquire().await?);
        }
        let db_busy = self.db_busy;
        tokio::spawn(async move {
            tokio::time::sleep(db_busy).await;
            drop(connections);
        });
        if let Some(age) = self.stream_age {
            session
                .stream_opened_at
                .set(tokio::time::Instant::now() - age)
                .unwrap();
        }
        anyhow::bail!("mailbox stream ended")
    }
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_mailbox_retry_backs_off_until_a_stream_stays_open() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new_with_key(&[0xb6; 32]);
    create_test_user(&app_state, &user, None).await;
    let pubkey = user.pubkey().to_string();

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    use crate::mailbox_worker::{MailboxWorker, MailboxWorkerConfig};
    MailboxAuthorizationRepository::new(&app_state.db_pool)
        .upsert(
            &pubkey,
            "deadbeef",
            "cafebabe",
            Utc::now().timestamp() + 3600,
        )
        .await
        .unwrap();

    let secs = std::time::Duration::from_secs;
    // Runs one failing session and returns the failure count and the retry delay it wrote.
    let fail_after = async |stream_age, db_busy| {
        sqlx::query("UPDATE mailbox_authorizations SET next_retry_at = NULL")
            .execute(&app_state.db_pool)
            .await
            .unwrap();
        let worker = MailboxWorker::new(
            app_state.clone(),
            std::sync::Arc::new(FailingMailboxTransport {
                stream_age,
                db_busy,
            }),
            MailboxWorkerConfig::default(),
        );
        assert_eq!(worker.run_once().await.unwrap(), 1);
        sqlx::query_as::<_, (i32, f64)>(
            "SELECT failure_count, EXTRACT(EPOCH FROM next_retry_at - updated_at)::float8
             FROM mailbox_authorizations",
        )
        .fetch_one(&app_state.db_pool)
        .await
        .unwrap()
    };

    // A server that drops streams right away, or never accepts one, backs off to the cap.
    for (failure, delay) in [5.0, 10.0, 20.0, 40.0, 80.0, 160.0, 300.0, 300.0]
        .into_iter()
        .enumerate()
    {
        let stream_age = (failure % 2 == 0).then_some(secs(1));
        let (failures, retry_in) = fail_after(stream_age, secs(0)).await;
        assert_eq!(failures, failure as i32 + 1);
        assert!(
            (delay * 0.8..=delay).contains(&retry_in),
            "failure {failures} retries in {retry_in} s, expected about {delay} s"
        );
    }

    // A drop after a healthy stream is a first failure again. The delay counts from the write,
    // not from before the wait for a database connection.
    let (failures, retry_in) = fail_after(Some(secs(30)), secs(2)).await;
    assert_eq!(failures, 1);
    assert!((4.0..=5.0).contains(&retry_in), "retries in {retry_in} s");
    assert_eq!(fail_after(Some(secs(1)), secs(0)).await.0, 2);
}

/// Opens a stream after 50 ms and keeps it open until the session is cancelled.
#[derive(Default)]
struct OpeningMailboxTransport {
    starting: std::sync::atomic::AtomicUsize,
    peak_starting: std::sync::atomic::AtomicUsize,
    opened: std::sync::atomic::AtomicUsize,
}

impl OpeningMailboxTransport {
    async fn wait_for_streams(&self, count: usize) {
        tokio::time::timeout(std::time::Duration::from_secs(10), async {
            while self.opened.load(std::sync::atomic::Ordering::SeqCst) < count {
                tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{count} streams should open within seconds"));
    }
}

#[async_trait::async_trait]
impl crate::mailbox_worker::MailboxTransport for OpeningMailboxTransport {
    async fn run_session(
        &self,
        _app_state: crate::AppState,
        _mailbox: crate::db::mailbox_authorization_repo::ActiveMailboxAuthorization,
        session: crate::mailbox_worker::MailboxSessionContext,
    ) -> anyhow::Result<crate::mailbox_worker::MailboxSessionOutcome> {
        use std::sync::atomic::Ordering::SeqCst;
        let starting = self.starting.fetch_add(1, SeqCst) + 1;
        self.peak_starting.fetch_max(starting, SeqCst);
        // Longer than the pause between claim batches, so a batch meets the last one still opening.
        tokio::time::sleep(std::time::Duration::from_millis(400)).await;
        self.starting.fetch_sub(1, SeqCst);
        session
            .stream_opened_at
            .set(tokio::time::Instant::now())
            .unwrap();
        self.opened.fetch_add(1, SeqCst);
        session.cancellation_token.cancelled().await;
        Ok(crate::mailbox_worker::MailboxSessionOutcome::Completed)
    }
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_mailbox_worker_claims_every_batch_in_one_scan_but_starts_one_at_a_time() {
    let (_app, app_state, _guard) = setup_test_app().await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    use crate::mailbox_worker::{MailboxWorker, MailboxWorkerConfig};
    for key in 1..=5 {
        let pubkey = TestUser::new_with_key(&[key; 32]).pubkey().to_string();
        sqlx::query(
            "INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, NULL)",
        )
        .bind(&pubkey)
        .bind(format!("batch-{key}@localhost"))
        .execute(&app_state.db_pool)
        .await
        .unwrap();
        MailboxAuthorizationRepository::new(&app_state.db_pool)
            .upsert(
                &pubkey,
                "deadbeef",
                "cafebabe",
                Utc::now().timestamp() + 3600,
            )
            .await
            .unwrap();
    }

    let transport = std::sync::Arc::new(OpeningMailboxTransport::default());
    let worker = MailboxWorker::new(
        app_state.clone(),
        transport.clone(),
        MailboxWorkerConfig {
            batch_size: 2,
            scan_interval: std::time::Duration::from_secs(600),
            // Renewals wake the loop between batches, which must not start more.
            claim_renew_interval: std::time::Duration::from_millis(10),
            ..Default::default()
        },
    );
    let run = tokio::spawn(async move { worker.run(Default::default()).await });
    transport.wait_for_streams(5).await;
    assert_eq!(
        transport
            .peak_starting
            .load(std::sync::atomic::Ordering::SeqCst),
        2
    );
    run.abort();
}

/// A new authorization frees the lease while the old session still streams. Claimed then, the
/// lease would be held for its whole term with no session once the old one ends.
#[tracing_test::traced_test]
#[tokio::test]
async fn test_reauthorized_mailbox_streams_again_once_its_old_session_ends() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new_with_key(&[0xb7; 32]);
    create_test_user(&app_state, &user, None).await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    use crate::mailbox_worker::{MailboxWorker, MailboxWorkerConfig};
    let authorize = async || {
        MailboxAuthorizationRepository::new(&app_state.db_pool)
            .upsert(
                &user.pubkey().to_string(),
                "deadbeef",
                "cafebabe",
                Utc::now().timestamp() + 3600,
            )
            .await
            .unwrap();
    };
    authorize().await;

    let transport = std::sync::Arc::new(OpeningMailboxTransport::default());
    let worker = MailboxWorker::new(
        app_state.clone(),
        transport.clone(),
        MailboxWorkerConfig {
            scan_interval: std::time::Duration::from_millis(20),
            claim_renew_interval: std::time::Duration::from_millis(500),
            ..Default::default()
        },
    );
    let run = tokio::spawn(async move { worker.run(Default::default()).await });
    transport.wait_for_streams(1).await;
    authorize().await;
    transport.wait_for_streams(2).await;
    run.abort();
}

#[tracing_test::traced_test]
#[tokio::test]
async fn test_reauthorize_with_new_mailbox_resets_checkpoint() {
    let (_app, app_state, _guard) = setup_test_app().await;
    let user = TestUser::new();
    create_test_user(&app_state, &user, None).await;

    use crate::db::mailbox_authorization_repo::MailboxAuthorizationRepository;
    let mailbox_repo = MailboxAuthorizationRepository::new(&app_state.db_pool);
    let pubkey = user.pubkey().to_string();

    mailbox_repo
        .upsert(&pubkey, "deadbeef", "cafebabe", Utc::now().timestamp() + 60)
        .await
        .unwrap();

    sqlx::query(
        "UPDATE mailbox_authorizations
         SET last_checkpoint = 42,
             lease_owner = NULL,
             lease_expires_at = NULL
         WHERE pubkey = $1",
    )
    .bind(&pubkey)
    .execute(&app_state.db_pool)
    .await
    .unwrap();

    mailbox_repo
        .upsert(&pubkey, "feedface", "cafed00d", Utc::now().timestamp() + 60)
        .await
        .unwrap();

    let record = mailbox_repo.find_by_pubkey(&pubkey).await.unwrap().unwrap();
    assert_eq!(record.mailbox_id, "feedface");
    assert_eq!(record.last_checkpoint, 0);
    assert_eq!(record.auth_version, 2);
}
