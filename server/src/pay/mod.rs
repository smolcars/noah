//! What a payment link shows outside Noah. The request follows the link's `#`, so this server never receives it.
//! Web pages for people, kept out of the API contract that the apps' clients are generated from.
use std::sync::Arc;

use axum::{
    Json, Router,
    http::{HeaderName, header},
    response::{Html, IntoResponse},
    routing::get,
};
use base64::{Engine, engine::general_purpose::STANDARD};
use bitcoin::{
    Network,
    hashes::{Hash, sha256},
};
use serde_json::json;

/// The certificate that signs Noah's Android releases. Android opens payment links in Noah only for apps it signed.
const ANDROID_CERTIFICATE: &str = "C0:89:C2:05:EB:07:4A:90:C4:BA:5E:28:8A:2E:CC:1C:40:4A:C6:D9:CA:4F:02:2B:A6:16:B1:13:EC:69:99:E0";

pub fn router(network: Network) -> Router {
    let (package, origin, testflight) = match network {
        Network::Bitcoin => (
            "com.noahwallet.mainnet",
            "https://noahwallet.io",
            "https://testflight.apple.com/join/YQW6fu9w",
        ),
        Network::Regtest => (
            "com.noahwallet.regtest",
            "http://localhost:3000",
            "https://testflight.apple.com/join/E4P44dXF",
        ),
        _ => (
            "com.noahwallet.signet",
            "https://signet.noahwallet.io",
            "https://testflight.apple.com/join/E4P44dXF",
        ),
    };
    let script = concat!(include_str!("qrcode.js"), include_str!("page.js"));
    let page: Arc<str> = include_str!("page.html")
        .replace("__PACKAGE__", package)
        .replace("__ORIGIN__", origin)
        .replace("__TESTFLIGHT__", testflight)
        .replace("__SCRIPT__", script)
        .into();
    let policy: Arc<str> = format!(
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'sha256-{}'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        STANDARD.encode(sha256::Hash::hash(script.as_bytes()))
    )
    .into();

    Router::new()
        .route(
            "/pay",
            get(move || {
                let headers = [
                    (header::CONTENT_SECURITY_POLICY, policy.to_string()),
                    (header::REFERRER_POLICY, "no-referrer".into()),
                    (header::X_CONTENT_TYPE_OPTIONS, "nosniff".into()),
                    (header::CACHE_CONTROL, "public, max-age=300".into()),
                ];
                let page = page.to_string();
                async move { (headers, Html(page)) }
            }),
        )
        .route("/pay/card.jpg", get(card))
        .route(
            "/.well-known/assetlinks.json",
            get(move || async move {
                Json(json!([{
                    "relation": ["delegate_permission/common.handle_all_urls"],
                    "target": {
                        "namespace": "android_app",
                        "package_name": package,
                        "sha256_cert_fingerprints": [ANDROID_CERTIFICATE],
                    },
                }]))
            }),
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
        let (parts, body) = router(network).oneshot(request).await.unwrap().into_parts();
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
    async fn each_network_vouches_for_its_own_android_app() {
        for (network, package) in [
            (Network::Bitcoin, "com.noahwallet.mainnet"),
            (Network::Signet, "com.noahwallet.signet"),
            (Network::Regtest, "com.noahwallet.regtest"),
        ] {
            let (_, links) = fetch(network, "/.well-known/assetlinks.json").await;
            let links: serde_json::Value = serde_json::from_str(&links).unwrap();
            assert_eq!(links[0]["target"]["package_name"], package);
        }
    }
}
