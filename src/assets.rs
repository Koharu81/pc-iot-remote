//! Embedded PWA assets (single-exe deployment) + router.

use std::sync::Arc;

use axum::body::{Body, Bytes};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::Router;

use crate::state::AppState;
use crate::ws::ws_handler;

pub const INDEX_HTML: &str = include_str!("../static/index.html");
pub const MANIFEST_JSON: &str = include_str!("../static/manifest.json");
pub const SW_JS: &str = include_str!("../static/sw.js");
pub const ICON_192: &[u8] = include_bytes!("../static/icon-192.png");
pub const ICON_512: &[u8] = include_bytes!("../static/icon-512.png");

pub fn router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/", get(index))
        .route("/manifest.json", get(manifest))
        .route("/sw.js", get(sw))
        .route("/icon-192.png", get(icon_192))
        .route("/icon-512.png", get(icon_512))
        .route("/ws", get(ws_handler))
        .fallback(not_found)
        .with_state(state)
}

fn respond(content_type: &'static str, cache_control: &'static str, body: Body) -> Response {
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::CACHE_CONTROL, cache_control)
        .header("x-content-type-options", "nosniff")
        .body(body)
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

async fn index() -> Response {
    respond("text/html; charset=utf-8", "no-store", Body::from(Bytes::from_static(INDEX_HTML.as_bytes())))
}

async fn manifest() -> Response {
    respond("application/manifest+json", "no-cache", Body::from(Bytes::from_static(MANIFEST_JSON.as_bytes())))
}

async fn sw() -> Response {
    let mut response = respond(
        "text/javascript; charset=utf-8",
        "no-cache",
        Body::from(Bytes::from_static(SW_JS.as_bytes())),
    );
    response
        .headers_mut()
        .insert("service-worker-allowed", header::HeaderValue::from_static("/"));
    response
}

async fn icon_192() -> Response {
    respond("image/png", "public, max-age=86400", Body::from(Bytes::from_static(ICON_192)))
}

async fn icon_512() -> Response {
    respond("image/png", "public, max-age=86400", Body::from(Bytes::from_static(ICON_512)))
}

async fn not_found() -> Response {
    (StatusCode::NOT_FOUND, "Not Found").into_response()
}
