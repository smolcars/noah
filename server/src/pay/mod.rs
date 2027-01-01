//! Short links resolve a Lightning address. The optional on-chain address stays after the #.
//! Web pages for people, kept out of the API contract that the apps' clients are generated from.
use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderName, header},
    response::{Html, IntoResponse},
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use bitcoin::{
    Network,
    hashes::{Hash, sha256},
};
use serde_json::json;

/// Android opens payment links in Noah only for an app signed with a certificate listed here. Direct APKs carry our
/// release key. Google Play re-signs each app with its own key, shown on Play Console's App signing page.
const RELEASE_CERTIFICATE: &str = "C0:89:C2:05:EB:07:4A:90:C4:BA:5E:28:8A:2E:CC:1C:40:4A:C6:D9:CA:4F:02:2B:A6:16:B1:13:EC:69:99:E0";
const PLAY_MAINNET_CERTIFICATE: &str = "70:DC:FA:EC:0E:E5:5B:1C:5A:47:A2:5A:E1:20:68:3B:9B:B7:1F:4B:B6:7E:D4:E1:FE:71:D8:A1:BF:4A:E8:FB";
const PLAY_SIGNET_CERTIFICATE: &str = "10:5F:4A:BD:60:2C:70:FF:6D:E1:FB:A3:E6:5A:8A:6C:A2:E2:32:38:70:36:CC:32:E5:28:DF:3D:31:15:17:27";

pub fn router(network: Network, state: crate::AppState) -> Router {
    let pages = pages(network, &state.lnurl_domain);
    Router::new()
        .route(
            "/pay/{username}/avatar.png",
            get(avatar).layer(crate::rate_limit::create_public_rate_limiter()),
        )
        .route(
            "/pay/{username}/invoice",
            post(crate::routes::public_api_v0::lnurlp_request)
                .layer(crate::rate_limit::create_lnurl_rate_limiter()),
        )
        .with_state(state)
        .merge(pages)
}

fn pages(network: Network, domain: &str) -> Router {
    let (package, certificates, origin, testflight) = match network {
        Network::Bitcoin => (
            "com.noahwallet.mainnet",
            &[RELEASE_CERTIFICATE, PLAY_MAINNET_CERTIFICATE][..],
            "https://noahwallet.io",
            "https://testflight.apple.com/join/YQW6fu9w",
        ),
        Network::Regtest => (
            "com.noahwallet.regtest",
            &[RELEASE_CERTIFICATE][..],
            "http://localhost:3000",
            "https://testflight.apple.com/join/E4P44dXF",
        ),
        _ => (
            "com.noahwallet.signet",
            &[RELEASE_CERTIFICATE, PLAY_SIGNET_CERTIFICATE][..],
            "https://signet.noahwallet.io",
            "https://testflight.apple.com/join/E4P44dXF",
        ),
    };
    let script = concat!(include_str!("qrcode.js"), include_str!("page.js"));
    let template = include_str!("page.html")
        .replace("__PACKAGE__", package)
        .replace("__ORIGIN__", origin)
        .replace(
            "__DOMAIN__",
            &domain.replace('&', "&amp;").replace('"', "&quot;"),
        )
        .replace("__TESTFLIGHT__", testflight)
        .replace("__BOAT__", &STANDARD.encode(include_bytes!("boat.png")))
        .replace("__SCRIPT__", script);
    let page: Arc<str> = template
        .replace("__IMAGE__", "pay-card.jpg")
        .replace("__TITLE__", "Payment request")
        .replace("__WIDTH__", "1200")
        .replace("__HEIGHT__", "630")
        .replace("__CARD__", "summary_large_image")
        .into();
    let policy = format!(
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'sha256-{}'; base-uri 'none'; form-action 'none'; frame-ancestors 'none';",
        STANDARD.encode(sha256::Hash::hash(script.as_bytes()))
    );
    let short_policy = format!("{policy} connect-src 'self'; img-src 'self' data:;");
    let short_page: Arc<str> = template
        .replace("__IMAGE__", "pay/__NAME__/avatar.png")
        .replace("__TITLE__", "Pay __NAME__ on Noah")
        .replace("__WIDTH__", "512")
        .replace("__HEIGHT__", "512")
        .replace("__CARD__", "summary")
        .into();
    let short = move |uri: axum::http::Uri| {
        let policy = short_policy.clone();
        let page = short_page.clone();
        async move {
            let name = uri.path().split('/').nth(2).unwrap_or_default();
            if name.len() > 64
                || !crate::types::is_valid_ln_username(name)
                || matches!(name, "." | "..")
            {
                return axum::http::StatusCode::NOT_FOUND.into_response();
            }
            let html = page.replace("__NAME__", name);
            (
                [
                    (header::CONTENT_SECURITY_POLICY, policy),
                    (header::REFERRER_POLICY, "no-referrer".into()),
                ],
                Html(html),
            )
                .into_response()
        }
    };

    Router::new()
        .route("/pay/{username}", get(short.clone()))
        .route("/pay/{username}/{amount}", get(short))
        .route(
            "/pay",
            get(move || {
                let headers = [
                    (
                        header::CONTENT_SECURITY_POLICY,
                        format!("{policy} img-src data:;"),
                    ),
                    (header::REFERRER_POLICY, "no-referrer".into()),
                    (header::X_CONTENT_TYPE_OPTIONS, "nosniff".into()),
                    (header::CACHE_CONTROL, "public, max-age=300".into()),
                ];
                let page = page.to_string();
                async move { (headers, Html(page)) }
            }),
        )
        .route("/pay-card.jpg", get(card))
        .route(
            "/.well-known/assetlinks.json",
            get(move || async move {
                Json(json!([{
                    "relation": ["delegate_permission/common.handle_all_urls"],
                    "target": {
                        "namespace": "android_app",
                        "package_name": package,
                        "sha256_cert_fingerprints": certificates,
                    },
                }]))
            }),
        )
}

async fn avatar(
    State(state): State<crate::AppState>,
    Path(name): Path<String>,
) -> impl IntoResponse {
    let address = format!("{name}@{}", state.lnurl_domain);
    let user = crate::db::user_repo::UserRepository::new(&state.db_pool)
        .find_by_lightning_address(&address)
        .await
        .ok()
        .flatten();
    let preview = match user {
        Some(user)
            if user.status == crate::types::UserStatus::Active
                && user.avatar_type == crate::types::BOAT_TYPE =>
        {
            crate::avatar::preview(user.avatar_seed).await
        }
        _ => None,
    };
    (
        [
            (header::CONTENT_TYPE, "image/png"),
            (header::CACHE_CONTROL, "public, max-age=300"),
        ],
        preview.unwrap_or_else(|| include_bytes!("boat.png").to_vec()),
    )
}

async fn card() -> impl IntoResponse {
    let headers: [(HeaderName, &str); 2] = [
        (header::CONTENT_TYPE, "image/jpeg"),
        (header::CACHE_CONTROL, "public, max-age=86400"),
    ];
    (headers, include_bytes!("card.jpg"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{body::Body, http::Request};
    use http_body_util::BodyExt;
    use tower::ServiceExt;

    async fn fetch(network: Network, path: &str) -> (axum::http::response::Parts, String) {
        let request = Request::get(path).body(Body::empty()).unwrap();
        let (parts, body) = pages(network, "wallet.example")
            .oneshot(request)
            .await
            .unwrap()
            .into_parts();
        let body = body.collect().await.unwrap().to_bytes();
        (parts, String::from_utf8_lossy(&body).into_owned())
    }

    /// Browsers refuse the page's only script when its hash is wrong, which leaves nothing to pay.
    #[tokio::test]
    async fn the_policy_allows_the_script_on_the_page() {
        let (parts, page) = fetch(Network::Bitcoin, "/pay").await;
        let script = page
            .split_once("<script>")
            .unwrap()
            .1
            .split_once("</script>")
            .unwrap()
            .0;
        let hash = STANDARD.encode(sha256::Hash::hash(script.as_bytes()));
        let policy = parts.headers[header::CONTENT_SECURITY_POLICY]
            .to_str()
            .unwrap();
        assert!(policy.contains(&format!("script-src 'sha256-{hash}'")));
        assert!(!page.contains("__"), "a placeholder is left");
    }

    #[tokio::test]
    async fn preview_asset_does_not_shadow_a_username() {
        let (_, page) = fetch(Network::Bitcoin, "/pay/card.jpg").await;
        assert!(page.contains("https://noahwallet.io/pay/card.jpg/avatar.png"));
        assert!(page.contains(r#"data-domain="wallet.example""#));
        let (asset, _) = fetch(Network::Bitcoin, "/pay-card.jpg").await;
        assert_eq!(asset.headers[header::CONTENT_TYPE], "image/jpeg");
    }

    #[tokio::test]
    async fn each_network_vouches_for_its_own_android_app() {
        // Each Play key belongs to one package: listing it under another leaves Play installs on the web page.
        for (network, package, certificates) in [
            (
                Network::Bitcoin,
                "com.noahwallet.mainnet",
                json!([RELEASE_CERTIFICATE, PLAY_MAINNET_CERTIFICATE]),
            ),
            (
                Network::Signet,
                "com.noahwallet.signet",
                json!([RELEASE_CERTIFICATE, PLAY_SIGNET_CERTIFICATE]),
            ),
            (
                Network::Regtest,
                "com.noahwallet.regtest",
                json!([RELEASE_CERTIFICATE]),
            ),
        ] {
            let (_, links) = fetch(network, "/.well-known/assetlinks.json").await;
            let links: serde_json::Value = serde_json::from_str(&links).unwrap();
            assert_eq!(links[0]["target"]["package_name"], package);
            assert_eq!(links[0]["target"]["sha256_cert_fingerprints"], certificates);
        }
    }
}
