use axum::{
    Router,
    extract::DefaultBodyLimit,
    http::{Method, StatusCode, header},
    middleware,
    routing::{get, post},
};
mod auth;
mod avatar;
mod barkd_client;
mod cache;
mod config;
#[cfg(test)]
mod openapi;
mod pay;
mod routes;
mod types;
use bitcoin::Network;
use sentry::integrations::{
    tower::{NewSentryLayer, SentryHttpLayer},
    tracing::EventFilter,
};
use std::{net::SocketAddr, sync::Arc};
use tokio_util::sync::CancellationToken;
use tower_http::cors::{Any, CorsLayer};

use tracing_subscriber::{layer::SubscriberExt, util::SubscriberInitExt};

use crate::{
    barkd_client::{ForwardingInvoiceProvider, build_forwarding_invoice_provider},
    cache::{
        email_verification_store::EmailVerificationStore, invoice_store::InvoiceStore,
        k1_store::K1Store, lnurl_pay_receive_store::LnurlPayReceiveStore,
        maintenance_store::MaintenanceStore, redis_client::RedisClient,
    },
    config::Config,
    cron::cron_scheduler,
    email_client::EmailClient,
    mailbox_worker::{Beta8MailboxTransport, MailboxWorker, MailboxWorkerConfig},
    routes::{
        app_middleware,
        gated_api_v0::{
            authorize_mailbox, complete_backup_object_upload, complete_upload, delete_backup,
            delete_backup_object, deregister, generate_avatar, get_backup_object_download_url,
            get_download_url, get_upload_url, get_user_info, heartbeat_response,
            initiate_backup_object_upload, list_backup_objects, list_backups,
            list_lnurl_pay_receive_metadata, ln_address_suggestions, register_push_token,
            report_job_status, report_last_login, revoke_mailbox_authorization, submit_invoice,
            submit_support_ticket, sync_recurring_payments, update_avatar, update_backup_settings,
            update_lightning_identity, update_profile,
        },
        lnurl_pay_privacy::redact_lnurl_pay_query_middleware,
        public_api_v0::{
            auth_login, check_app_version, fiat_prices, get_k1, historical_fiat_price,
            lnurlp_report, lnurlp_request, lnurlp_verify, nip05_request, register,
            send_verification_email, verify_email,
        },
    },
};

mod ark_client;
mod cron;
pub mod db;
mod direct_push;
mod email_client;
mod errors;
mod fiat_rates;
mod http_client;
mod lnurl_pay_notification;
mod mailbox_auth;
mod mailbox_worker;
mod notification_coordinator;
mod push;
mod rate_limit;
mod s3_client;
mod telegram;
#[cfg(test)]
mod tests;
mod trace_layer;
mod utils;
mod wide_event;
mod zoho;

use sqlx::PgPool;
use sqlx::postgres::PgPoolOptions;

type AppState = Arc<AppStruct>;
const K1_TTL_SECONDS: usize = 600;
const SUPPORT_TICKET_BODY_LIMIT_BYTES: usize = 8 * 1024 * 1024;
/// A report names at most 64 VTXO IDs of about 70 bytes each.
const LNURL_PAY_REPORT_BODY_LIMIT_BYTES: usize = 16 * 1024;

#[derive(Clone)]
pub struct AppStruct {
    #[cfg(test)]
    pub push_deliveries:
        Option<tokio::sync::mpsc::UnboundedSender<(String, push::PushNotificationData)>>,
    pub config: Arc<Config>,
    pub direct_push: Arc<direct_push::DirectPush>,
    pub lnurl_domain: String,
    pub ark_server_pubkey: Arc<tokio::sync::RwLock<Option<String>>>,
    pub ark_connection: Arc<tokio::sync::RwLock<Option<server_rpc::ServerConnection>>>,
    pub db_pool: PgPool,
    pub redis: RedisClient,
    pub k1_cache: K1Store,
    pub invoice_store: InvoiceStore,
    pub email_verification_store: EmailVerificationStore,
    pub email_client: EmailClient,
    pub maintenance_store: MaintenanceStore,
    pub barkd_invoice_provider: Option<Arc<dyn ForwardingInvoiceProvider>>,
    /// LNURL-pay payer data until it expires. Callbacks store it only while
    /// `LNURL_PAY_RECEIVE_METADATA_ENABLED` is set.
    pub lnurl_pay_receive_store: LnurlPayReceiveStore,
}

#[utoipa::path(get, path = "/", responses((status = 204, description = "Server reachable")))]
async fn root() -> StatusCode {
    StatusCode::NO_CONTENT
}

#[utoipa::path(get, path = "/health", responses((status = 200, description = "Server healthy")))]
async fn health() -> StatusCode {
    StatusCode::OK
}

fn lnurlp_router() -> Router<AppState> {
    Router::new()
        .route(
            "/.well-known/lnurlp/{username}",
            get(lnurlp_request).layer(rate_limit::create_lnurl_rate_limiter()),
        )
        .route(
            "/v0/lnurlp/verify/{token}",
            get(lnurlp_verify).layer(rate_limit::create_lnurl_rate_limiter()),
        )
        // Neither a callback's private URL nor its changing settlement status may be cached.
        .layer(middleware::map_response(
            |response: axum::response::Response| async move {
                ([(header::CACHE_CONTROL, "no-store")], response)
            },
        ))
        .layer(
            CorsLayer::new()
                .allow_origin(Any)
                .allow_methods([Method::GET])
                .allow_headers(Any),
        )
}

fn spawn_barkd_startup_probe(provider: Option<Arc<dyn ForwardingInvoiceProvider>>) {
    let Some(provider) = provider else {
        return;
    };

    tokio::spawn(async move {
        match provider.check_readiness().await {
            Ok(()) => tracing::info!("Barkd startup readiness check succeeded"),
            Err(error) => tracing::warn!(
                error = %error,
                "Barkd startup readiness check failed; forwarded invoices will fall back to device wake-up"
            ),
        }
    });
}

fn main() -> anyhow::Result<()> {
    let config = Config::load()?;

    let server_network = config.network()?;

    // Initialize Sentry first if we're on production networks
    let _sentry_guard = if server_network == Network::Bitcoin || server_network == Network::Signet {
        config.sentry_url.clone().map(|sentry_url| {
            sentry::init((
                sentry_url,
                sentry::ClientOptions {
                    release: sentry::release_name!(),
                    enable_logs: true,
                    send_default_pii: false,
                    traces_sample_rate: 1.0,
                    ..Default::default()
                },
            ))
        })
    } else {
        None
    };

    // Build subscriber with conditional Sentry layer
    let subscriber = tracing_subscriber::registry()
        .with(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "server=debug,tower_http=debug".into()),
        )
        .with(tracing_subscriber::fmt::layer());

    // Initialize subscriber with or without Sentry layer
    if _sentry_guard.is_some() {
        let sentry_layer =
            sentry::integrations::tracing::layer().event_filter(|md| match *md.level() {
                tracing::Level::ERROR => EventFilter::Log,
                tracing::Level::WARN => EventFilter::Log,
                tracing::Level::INFO => EventFilter::Log,
                tracing::Level::DEBUG => EventFilter::Log,
                _ => EventFilter::Ignore,
            });
        subscriber.with(sentry_layer).init();
    } else {
        subscriber.init();
    }

    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?;

    runtime.block_on(async { start_server(config).await })?;

    Ok(())
}

async fn start_server(config: Config) -> anyhow::Result<()> {
    let host = config.host()?;

    tracing::info!("Checking Postgres connection...");
    let db_pool = PgPoolOptions::new()
        .max_connections(config.postgres_max_connections)
        .min_connections(config.postgres_min_connections.unwrap_or(1))
        .connect(&config.postgres_url)
        .await?;

    sqlx::query("SELECT 1")
        .execute(&db_pool)
        .await
        .map_err(|e| anyhow::anyhow!("Failed to connect to Postgres: {}", e))?;
    tracing::info!("Postgres connection established");

    db::migrations::run_migrations(&db_pool).await?;

    tracing::info!("Checking Redis connection...");
    let redis_client = RedisClient::with_pool_size(&config.redis_url, config.redis_pool_size)?;
    redis_client
        .check_connection()
        .await
        .map_err(|e| anyhow::anyhow!("Failed to connect to Redis: {}", e))?;
    tracing::info!("Redis connection established");
    let k1_cache = K1Store::new(redis_client.clone(), K1_TTL_SECONDS);
    let invoice_store = InvoiceStore::new(redis_client.clone());
    let maintenance_store = MaintenanceStore::new(redis_client.clone());
    let email_verification_store = EmailVerificationStore::new(redis_client.clone());
    let lnurl_pay_receive_store = LnurlPayReceiveStore::new(redis_client.clone());

    tracing::info!("Initializing email client...");
    let email_client =
        EmailClient::new(config.ses_from_address.clone(), config.email_dev_mode).await?;
    tracing::info!("Email client initialized");
    let barkd_invoice_provider = build_forwarding_invoice_provider(&config)?;

    let direct_push = direct_push::DirectPush::from_config(&config)?;
    tracing::info!(
        apns_configured = direct_push.apns_configured(),
        fcm_configured = direct_push.fcm_configured(),
        "Direct push initialized"
    );

    let app_state = Arc::new(AppStruct {
        #[cfg(test)]
        push_deliveries: None,
        config: Arc::new(config.clone()),
        direct_push: Arc::new(direct_push),
        lnurl_domain: config.lnurl_domain.clone(),
        ark_server_pubkey: Arc::new(tokio::sync::RwLock::new(None)),
        ark_connection: Default::default(),
        db_pool: db_pool.clone(),
        redis: redis_client,
        k1_cache: k1_cache.clone(),
        invoice_store,
        email_verification_store,
        email_client,
        maintenance_store,
        barkd_invoice_provider,
        lnurl_pay_receive_store,
    });
    spawn_barkd_startup_probe(app_state.barkd_invoice_provider.clone());

    config.log_config();

    let backup_cron = config.backup_cron.clone();
    let heartbeat_cron = config.heartbeat_cron.clone();
    let deregister_cron = config.deregister_cron.clone();
    let fiat_rate_refresh_cron = config.fiat_rate_refresh_cron.clone();
    let mailbox_auth_cleanup_cron = config.mailbox_auth_cleanup_cron.clone();
    let cron_handle = cron_scheduler(
        app_state.clone(),
        backup_cron,
        heartbeat_cron,
        deregister_cron,
        fiat_rate_refresh_cron,
        mailbox_auth_cleanup_cron,
    )
    .await?;

    cron_handle.start().await?;

    let fiat_rate_startup_state = app_state.clone();
    tokio::spawn(async move {
        if let Err(e) = cron::refresh_fiat_rates(fiat_rate_startup_state).await {
            tracing::error!(job = "fiat_rates", error = %e, "startup refresh failed");
        }
    });

    let ark_client_app_state = app_state.clone();
    let ark_server_url = config.ark_server_url.clone();

    tokio::spawn(async move {
        if let Err(e) =
            ark_client::connect_to_ark_server(ark_client_app_state, ark_server_url).await
        {
            tracing::error!("Failed to connect to ark server: {}", e);
        }
    });

    let run_mailbox_worker = std::env::var("RUN_MAILBOX_WORKER")
        .map(|value| !matches!(value.as_str(), "0" | "false" | "FALSE" | "False"))
        .unwrap_or(true);

    // Cancelled on SIGTERM or Ctrl-C, or when the HTTP server stops.
    let shutdown = CancellationToken::new();

    let mailbox_worker = if run_mailbox_worker {
        let mailbox_worker_app_state = app_state.clone();
        let mailbox_worker_shutdown = shutdown.clone();
        Some(tokio::spawn(async move {
            let mailbox_worker_config = MailboxWorkerConfig::from_env();
            mailbox_worker_config.log();

            let worker = MailboxWorker::new(
                mailbox_worker_app_state,
                Arc::new(Beta8MailboxTransport::new(&mailbox_worker_config)),
                mailbox_worker_config,
            );

            if let Err(e) = worker.run(mailbox_worker_shutdown).await {
                tracing::error!("Mailbox worker exited: {}", e);
            }
        }))
    } else {
        tracing::info!("Mailbox worker disabled via RUN_MAILBOX_WORKER");
        None
    };

    let app = app_router(app_state.clone()).merge(pay::router(config.network()?, app_state));

    let addr = SocketAddr::from((host, config.port));
    tracing::debug!("server started listening on {}", addr);
    let listener = tokio::net::TcpListener::bind(addr).await?;

    let signal_shutdown = shutdown.clone();
    // Important: Use into_make_service_with_connect_info to provide IP information for rate limiting
    let served = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(async move {
        utils::shutdown_signal().await;
        signal_shutdown.cancel();
    })
    .await;

    // Let the mailbox worker stop its sessions and release its leases before exiting.
    shutdown.cancel();
    if let Some(mailbox_worker) = mailbox_worker
        && let Err(error) = mailbox_worker.await
    {
        tracing::error!(error = %error, "mailbox worker task failed");
    }

    served?;
    Ok(())
}

/// Every route the server serves, with its auth tier, rate limiter and body limit.
/// Rate-limit state lives in the returned router, so each call starts with fresh quotas.
fn app_router(app_state: AppState) -> Router {
    // Middleware that checks the signature and authenticates the user
    let auth_layer =
        middleware::from_fn_with_state(app_state.clone(), app_middleware::auth_middleware);

    // Middleware that only checks for user existence
    let user_exists_layer =
        middleware::from_fn_with_state(app_state.clone(), app_middleware::user_exists_middleware);

    // Create rate limiters
    let public_rate_limiter = rate_limit::create_public_rate_limiter();
    let nip05_rate_limiter = rate_limit::create_public_rate_limiter();
    let auth_login_rate_limiter = rate_limit::create_public_rate_limiter();
    let auth_rate_limiter = rate_limit::create_auth_rate_limiter();
    let fiat_rate_limiter = rate_limit::create_fiat_rate_limiter();

    // Optional email setup routes need auth and a registered user.
    let email_verification_router = Router::new()
        .route("/email/send_verification", post(send_verification_email))
        .route("/email/verify", post(verify_email))
        .layer(user_exists_layer.clone());

    // Gated routes need auth and a registered user. Email is optional.
    let gated_router = Router::new()
        .route("/register_push_token", post(register_push_token))
        .route("/mailbox/authorize", post(authorize_mailbox))
        .route("/mailbox/revoke", post(revoke_mailbox_authorization))
        .route("/lnurlp/submit_invoice", post(submit_invoice))
        .route(
            "/lnurlp/receive_metadata/list",
            post(list_lnurl_pay_receive_metadata),
        )
        .route("/ln_address_suggestions", post(ln_address_suggestions))
        .route("/user_info", post(get_user_info))
        .route(
            "/update_lightning_identity",
            post(update_lightning_identity),
        )
        .route("/update_profile", post(update_profile))
        .route("/avatar/generate", post(generate_avatar))
        .route("/avatar/update", post(update_avatar))
        .route("/deregister", post(deregister))
        .route("/backup/upload_url", post(get_upload_url))
        .route("/backup/complete_upload", post(complete_upload))
        .route("/backup/list", post(list_backups))
        .route("/backup/download_url", post(get_download_url))
        .route("/backup/delete", post(delete_backup))
        .route("/backup/v2/upload", post(initiate_backup_object_upload))
        .route("/backup/v2/complete", post(complete_backup_object_upload))
        .route("/backup/v2/list", post(list_backup_objects))
        .route("/backup/v2/download", post(get_backup_object_download_url))
        .route("/backup/v2/delete", post(delete_backup_object))
        .route("/backup/settings", post(update_backup_settings))
        .route("/report_job_status", post(report_job_status))
        .route("/heartbeat_response", post(heartbeat_response))
        .route("/report_last_login", post(report_last_login))
        .route("/recurring_payments/sync", post(sync_recurring_payments))
        .route(
            "/support/ticket",
            post(submit_support_ticket)
                .layer(DefaultBodyLimit::max(SUPPORT_TICKET_BODY_LIMIT_BYTES)),
        )
        .layer(user_exists_layer.clone());

    // Fiat routes need auth and a registered user, but use their own limiter so
    // wallet history price lookups do not consume the general authenticated API bucket.
    let fiat_router = Router::new()
        .route("/prices", post(fiat_prices))
        .route("/historical-price", post(historical_fiat_price))
        .layer(user_exists_layer)
        .layer(fiat_rate_limiter)
        .layer(auth_layer.clone());

    // Routes that need auth but user may not exist (like registration)
    // Apply auth rate limiter to these routes
    let bearer_router = Router::new()
        .route("/register", post(register))
        .merge(email_verification_router)
        .merge(gated_router)
        .layer(auth_rate_limiter)
        .layer(auth_layer);

    // Public routes with strict rate limiting on getk1
    let v0_router = Router::new()
        .route("/getk1", get(get_k1).layer(public_rate_limiter))
        .route(
            "/auth/login",
            post(auth_login).layer(auth_login_rate_limiter),
        )
        .route("/app_version", post(check_app_version))
        // Wallets post here after an Ark payment through an LNURL-pay callback, so it is limited
        // and open to browsers like the callback. Outer middleware strips the token from the URI.
        .route(
            "/lnurlp/report/{token}",
            post(lnurlp_report).layer(
                tower::ServiceBuilder::new()
                    .layer(
                        CorsLayer::new()
                            .allow_origin(Any)
                            .allow_methods([Method::POST])
                            .allow_headers(Any),
                    )
                    .layer(rate_limit::create_lnurl_rate_limiter())
                    .layer(DefaultBodyLimit::max(LNURL_PAY_REPORT_BODY_LIMIT_BYTES)),
            ),
        )
        .merge(fiat_router)
        .merge(bearer_router);

    // Public well-known routes have independent rate limiters because LNURL creates durable
    // wallet actions while NIP-05 performs a read-only identity lookup.
    let lnurl_router = lnurlp_router().route(
        "/.well-known/nostr.json",
        get(nip05_request).layer(nip05_rate_limiter),
    );

    Router::new()
        .route("/", get(root))
        .route("/health", get(health))
        .nest("/v0", v0_router)
        .merge(lnurl_router)
        .with_state(app_state)
        .layer(middleware::from_fn(trace_layer::trace_middleware))
        .layer(SentryHttpLayer::new().enable_transaction())
        .layer(NewSentryLayer::new_from_top())
        // Outermost, so LNURL-pay payer data, comments and tokens never reach tracing or Sentry.
        .layer(middleware::from_fn(redact_lnurl_pay_query_middleware))
}
