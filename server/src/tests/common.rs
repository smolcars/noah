use std::{
    net::SocketAddr,
    sync::{Arc, Mutex as StdMutex, Once},
};

use axum::{Extension, Router, extract::ConnectInfo};
use bitcoin::key::Keypair;
use once_cell::sync::Lazy;
use sqlx::{PgPool, postgres::PgPoolOptions};
use tokio::sync::{OnceCell, OwnedSemaphorePermit, Semaphore};
use url::Url;

use crate::auth::mint_access_token;
use crate::barkd_client::ForwardingInvoiceProvider;
use crate::cache::{
    email_verification_store::EmailVerificationStore, invoice_store::InvoiceStore,
    k1_store::K1Store, maintenance_store::MaintenanceStore, redis_client::RedisClient,
};
use crate::config::Config;
use crate::email_client::EmailClient;
use crate::types::AuthLoginPayload;
use crate::{AppState, AppStruct};

const MAX_TEST_DB_SLOTS: usize = 8;

static TEST_ENV_INIT: Once = Once::new();
static TEST_SLOT_POOL: OnceCell<TestSlotPool> = OnceCell::const_new();
static TEST_DIRECT_PUSH: Lazy<Arc<crate::direct_push::DirectPush>> = Lazy::new(|| {
    Arc::new(
        crate::direct_push::DirectPush::from_config(&TestUser::get_config())
            .expect("Failed to create test DirectPush"),
    )
});

#[derive(Clone)]
struct TestSlot {
    database_url: String,
    redis_url: String,
}

struct TestSlotPool {
    semaphore: Arc<Semaphore>,
    free_slots: Arc<StdMutex<Vec<TestSlot>>>,
}

pub struct TestDbGuard {
    slot: Option<TestSlot>,
    free_slots: Arc<StdMutex<Vec<TestSlot>>>,
    // Declared after `slot` / `free_slots` so `Drop::drop` returns the slot before releasing the permit.
    _permit: OwnedSemaphorePermit,
}

impl Drop for TestDbGuard {
    fn drop(&mut self) {
        if let Some(slot) = self.slot.take() {
            self.free_slots
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .push(slot);
        }
    }
}

fn redis_url_for_slot(base_url: &str, slot: usize) -> String {
    let mut parsed = Url::parse(base_url).expect("Invalid TEST_REDIS_URL");
    parsed.set_path(&format!("/{slot}"));
    parsed.into()
}

fn database_url_for_slot(base_url: &str, db_name: &str) -> String {
    let mut parsed = Url::parse(base_url).expect("Invalid TEST_DATABASE_URL");
    parsed.set_path(&format!("/{db_name}"));
    parsed.into()
}

async fn init_test_slot_pool() -> TestSlotPool {
    let base_db_url = std::env::var("TEST_DATABASE_URL")
        .unwrap_or_else(|_| "postgres://postgres:postgres@localhost:5432/noah_test".to_string());
    let base_redis_url =
        std::env::var("TEST_REDIS_URL").unwrap_or_else(|_| "redis://127.0.0.1:6379".to_string());

    let parsed_db = Url::parse(&base_db_url).expect("Invalid TEST_DATABASE_URL");
    let base_db_name = parsed_db.path().trim_start_matches('/');
    assert!(
        !base_db_name.is_empty()
            && base_db_name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-'),
        "Unexpected TEST_DATABASE_URL database name: {base_db_name}"
    );

    let admin_pool = PgPoolOptions::new()
        .max_connections(2)
        .connect(&base_db_url)
        .await
        .expect("Failed to connect to TEST_DATABASE_URL");

    let mut slots = vec![TestSlot {
        database_url: base_db_url.clone(),
        redis_url: redis_url_for_slot(&base_redis_url, 0),
    }];

    // Create isolated per-slot databases so DB tests run in parallel; fall back to 1 slot if CREATEDB is denied.
    for slot_idx in 1..MAX_TEST_DB_SLOTS {
        let slot_db = format!("{base_db_name}_slot_{slot_idx}");
        let create_sql = format!(r#"CREATE DATABASE "{slot_db}""#);
        match sqlx::query(sqlx::AssertSqlSafe(create_sql))
            .execute(&admin_pool)
            .await
        {
            Ok(_) => {}
            Err(sqlx::Error::Database(db_err)) if db_err.code().as_deref() == Some("42P04") => {}
            Err(_) => break,
        }
        slots.push(TestSlot {
            database_url: database_url_for_slot(&base_db_url, &slot_db),
            redis_url: redis_url_for_slot(&base_redis_url, slot_idx),
        });
    }
    admin_pool.close().await;

    let migrate_futs = slots.iter().map(|slot| {
        let db_url = slot.database_url.clone();
        async move {
            let pool = PgPoolOptions::new()
                .max_connections(2)
                .connect(&db_url)
                .await
                .expect("Failed to connect to slot database for migration");
            crate::db::migrations::run_migrations(&pool)
                .await
                .expect("Failed to run migrations on slot database");
            pool.close().await;
        }
    });
    futures_util::future::join_all(migrate_futs).await;

    let count = slots.len();
    TestSlotPool {
        semaphore: Arc::new(Semaphore::new(count)),
        free_slots: Arc::new(StdMutex::new(slots)),
    }
}

async fn acquire_test_slot() -> (TestSlot, TestDbGuard) {
    let pool = TEST_SLOT_POOL.get_or_init(init_test_slot_pool).await;
    let permit = pool
        .semaphore
        .clone()
        .acquire_owned()
        .await
        .expect("failed to acquire test DB slot");
    let slot = pool
        .free_slots
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .pop()
        .expect("semaphore permit guarantees an available slot");
    let guard = TestDbGuard {
        slot: Some(slot.clone()),
        free_slots: pool.free_slots.clone(),
        _permit: permit,
    };
    (slot, guard)
}

pub struct TestUser {
    keypair: Keypair,
}

impl TestUser {
    pub fn new() -> Self {
        let secret_key = bitcoin::secp256k1::SecretKey::from_slice(&[0xcd; 32]).unwrap();
        let keypair = Keypair::from_secret_key(&crate::utils::SECP, &secret_key);
        Self { keypair }
    }

    pub fn new_with_key(key_bytes: &[u8; 32]) -> Self {
        let secret_key = bitcoin::secp256k1::SecretKey::from_slice(key_bytes).unwrap();
        let keypair = Keypair::from_secret_key(&crate::utils::SECP, &secret_key);
        Self { keypair }
    }

    pub fn pubkey(&self) -> bitcoin::key::PublicKey {
        self.keypair.public_key().into()
    }

    pub fn get_config() -> Config {
        Config {
            s3_bucket_name: "test-bucket".to_string(),
            host: "localhost".to_string(),
            port: 3000,
            private_port: 3001,
            lnurl_domain: "localhost".to_string(),
            postgres_url: "postgres://postgres:postgres@localhost:5432/noah_test".to_string(),
            postgres_max_connections: 5,
            postgres_min_connections: Some(1),
            expo_access_token: "test-token".to_string(),
            apns_key_p8: None,
            apns_key_id: None,
            apns_team_id: None,
            apns_topic: None,
            fcm_service_account_json: None,
            ark_server_url: "http://localhost:8081".to_string(),
            server_network: "regtest".to_string(),
            sentry_url: Some("http://localhost:8082".to_string()),
            backup_cron: "0 0 * * *".to_string(),
            maintenance_interval_rounds: 10,
            maintenance_notification_advance_secs: 30,
            heartbeat_cron: "0 0 * * *".to_string(),
            deregister_cron: "0 0 * * *".to_string(),
            fiat_rate_refresh_cron: "0 0 * * *".to_string(),
            mailbox_auth_cleanup_cron: "0 0 * * *".to_string(),
            fiat_rate_backfill_days: 60,
            coingecko_demo_api_key: None,
            notification_spacing_minutes: 45,
            minimum_app_version: "0.0.1".to_string(),
            redis_url: std::env::var("TEST_REDIS_URL")
                .unwrap_or_else(|_| "redis://127.0.0.1:6379".to_string()),
            redis_pool_size: 32,
            ses_from_address: "test@noahwallet.com".to_string(),
            email_dev_mode: true,
            auth_jwt_secret: "test-jwt-secret".to_string(),
            auth_jwt_ttl_hours: 24,
            barkd_forwarded_invoices_enabled: false,
            barkd_url: None,
            barkd_auth_token: None,
            barkd_request_timeout_seconds: 10,
            lnurl_pay_receive_metadata_enabled: true,
            lnurl_pay_receive_metadata_advertised: true,
            zoho_client_id: None,
            zoho_client_secret: None,
            zoho_refresh_token: None,
            zoho_org_id: None,
            zoho_department_id: None,
            zoho_accounts_url: "https://accounts.zoho.com".to_string(),
            zoho_api_domain: "https://desk.zoho.com".to_string(),
            zoho_agent_ticket_base_url:
                "https://desk.zoho.com/agent/noahsupport/noah/tickets/details".to_string(),
            telegram_bot_token: None,
            telegram_support_chat_id: None,
            telegram_support_message_thread_id: None,
        }
    }

    pub fn auth_payload(&self, k1: &str) -> AuthLoginPayload {
        let hash = bitcoin::sign_message::signed_msg_hash(k1);
        let msg = bitcoin::secp256k1::Message::from_digest_slice(&hash[..]).unwrap();
        let sig = crate::utils::SECP.sign_ecdsa(&msg, &self.keypair.secret_key());
        AuthLoginPayload {
            key: self.pubkey().to_string(),
            sig: sig.to_string(),
            k1: k1.to_string(),
        }
    }

    pub fn access_token(&self, app_state: &AppState) -> String {
        mint_access_token(&app_state.config, &self.pubkey().to_string())
            .expect("failed to mint access token")
            .token
    }
}

pub async fn setup_test_app() -> (Router, AppState, TestDbGuard) {
    setup_test_app_with_barkd(None).await
}

pub async fn setup_test_app_with_barkd(
    barkd_invoice_provider: Option<Arc<dyn ForwardingInvoiceProvider>>,
) -> (Router, AppState, TestDbGuard) {
    setup_test_app_with_push(barkd_invoice_provider, None).await
}

/// The production router over test state, as seen from one peer address.
pub async fn setup_test_app_with_push(
    barkd_invoice_provider: Option<Arc<dyn ForwardingInvoiceProvider>>,
    push_deliveries: Option<
        tokio::sync::mpsc::UnboundedSender<(String, crate::push::PushNotificationData)>,
    >,
) -> (Router, AppState, TestDbGuard) {
    TEST_ENV_INIT.call_once(|| unsafe {
        std::env::set_var("S3_BUCKET_NAME", "test-bucket");
        std::env::set_var("AWS_ACCESS_KEY_ID", "test-key");
        std::env::set_var("AWS_SECRET_ACCESS_KEY", "test-secret");
        std::env::set_var("AWS_REGION", "us-east-1");
        std::env::set_var("EMAIL_DEV_MODE", "true");
    });

    // Acquire an isolated (Postgres database, Redis logical DB) slot so tests run in parallel.
    let (slot, guard) = acquire_test_slot().await;

    let db_pool = setup_test_database(&slot.database_url).await;
    let mut config = TestUser::get_config();
    config.postgres_url = slot.database_url.clone();
    config.redis_url = slot.redis_url.clone();
    let redis =
        RedisClient::with_pool_size(&config.redis_url, 8).expect("Failed to create Redis client");

    let k1_cache = K1Store::new(redis.clone(), 600);
    k1_cache
        .clear_all()
        .await
        .expect("Failed to clear Redis cache");
    let invoice_store = InvoiceStore::new(redis.clone());
    let email_verification_store = EmailVerificationStore::new(redis.clone());
    let email_client = EmailClient::new("test@noahwallet.com".to_string(), true)
        .await
        .expect("Failed to create email client");

    let maintenance_store = MaintenanceStore::new(redis.clone());

    let app_state = Arc::new(AppStruct {
        push_deliveries,
        direct_push: TEST_DIRECT_PUSH.clone(),
        lnurl_domain: "localhost".to_string(),
        ark_server_pubkey: Arc::new(tokio::sync::RwLock::new(None)),
        db_pool: db_pool.clone(),
        redis: redis.clone(),
        k1_cache: k1_cache.clone(),
        invoice_store,
        email_verification_store,
        email_client,
        maintenance_store,
        barkd_invoice_provider,
        lnurl_pay_receive_store: crate::cache::lnurl_pay_receive_store::LnurlPayReceiveStore::new(
            redis,
        ),
        config: Arc::new(config),
    });

    let app = crate::app_router(app_state.clone()).layer(Extension(ConnectInfo(SocketAddr::from(
        ([127, 0, 0, 1], 3000),
    ))));

    (app, app_state, guard)
}

// Helper function to create a test user in the database
/// A signed BOLT11 invoice; `seed` sets the payment hash, so two seeds give two invoices.
pub fn test_invoice(network: bitcoin::Network, amount_msat: u64, seed: u8) -> String {
    use bitcoin::hashes::{Hash, sha256};
    use bitcoin::secp256k1::SecretKey;
    use lightning_invoice::{Currency, InvoiceBuilder, PaymentSecret};

    let private_key = SecretKey::from_slice(&[3; 32]).unwrap();
    InvoiceBuilder::new(Currency::from(network))
        .description("Test invoice".to_string())
        .payment_hash(sha256::Hash::from_byte_array([seed; 32]))
        .payment_secret(PaymentSecret([2; 32]))
        .current_timestamp()
        .min_final_cltv_expiry_delta(18)
        .amount_milli_satoshis(amount_msat)
        .build_signed(|hash| crate::utils::SECP.sign_ecdsa_recoverable(hash, &private_key))
        .unwrap()
        .to_string()
}

pub async fn create_test_user(app_state: &AppState, user: &TestUser, ark_address: Option<&str>) {
    sqlx::query("INSERT INTO users (pubkey, lightning_address, ark_address) VALUES ($1, $2, $3)")
        .bind(user.pubkey().to_string())
        .bind("test@localhost")
        .bind(ark_address)
        .execute(&app_state.db_pool)
        .await
        .unwrap();
}

async fn setup_test_database(database_url: &str) -> PgPool {
    let pool = PgPoolOptions::new()
        .max_connections(5)
        .connect(database_url)
        .await
        .expect("Failed to connect to slot TEST_DATABASE_URL");

    reset_database(&pool)
        .await
        .expect("Failed to reset database");

    pool
}

async fn reset_database(pool: &PgPool) -> sqlx::Result<()> {
    // Every other table references users(pubkey) ON DELETE CASCADE (directly or transitively).
    // DELETE avoids Postgres TRUNCATE's AccessExclusiveLock + relfilenode allocation overhead per test.
    sqlx::raw_sql(
        r#"
        DELETE FROM users;
        DELETE FROM fiat_rates;
        DELETE FROM daily_payment_counts;
        "#,
    )
    .execute(pool)
    .await
    .map(|_| ())
}
