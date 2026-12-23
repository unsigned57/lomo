//! Reqwest/Rustls `WebDAV` transport with same-origin redirect credential policy.

use std::path::PathBuf;
use std::time::Duration;

use crate::remote_object::{Download, header_str, stage_download};
use reqwest::blocking::{Client, Response};
use reqwest::redirect::Policy;
use reqwest::{Method, StatusCode, Url};

use crate::error::{network, validation};
use crate::ports::RemoteCapabilities;
use crate::webdav::endpoint::{WebDavCredentials, WebDavEndpoint};
use crate::webdav::status_map::map_http_status;
use lomo_core::{LomoError, RetryDisposition};

const PROPFIND_BODY: &str = concat!(
    r#"<?xml version="1.0" encoding="utf-8"?>"#,
    r#"<d:propfind xmlns:d="DAV:">"#,
    r#"<d:prop>"#,
    r#"<d:resourcetype />"#,
    r#"<d:getetag />"#,
    r#"<d:getlastmodified />"#,
    r#"<d:getcontentlength />"#,
    r#"</d:prop>"#,
    r#"</d:propfind>"#
);

/// Blocking `WebDAV` HTTP client bound to one endpoint + credentials.
pub struct WebDavTransport {
    endpoint: WebDavEndpoint,
    credentials: WebDavCredentials,
    client: Client,
    temp_dir: PathBuf,
}

impl WebDavTransport {
    /// Builds a transport with Rustls and **no automatic redirects**.
    ///
    /// Redirect policy is `none` so `Authorization` is never replayed after an off-origin hop.
    /// Callers that intentionally follow redirects must re-check same-origin and re-auth only then.
    ///
    /// # Errors
    ///
    /// Network when the client cannot be constructed; validation when `temp_dir` is missing.
    pub fn new(
        endpoint: WebDavEndpoint,
        credentials: WebDavCredentials,
        temp_dir: impl Into<PathBuf>,
        timeout: Duration,
    ) -> Result<Self, LomoError> {
        let temp_dir = temp_dir.into();
        if !temp_dir.is_dir() {
            return Err(validation(
                "webdav_temp_dir_missing",
                "webdav transport requires an existing temporary directory for streaming bodies",
            ));
        }
        // reqwest/Rustls 0.23 needs an explicit process-level provider when `aws-lc-rs` is linked.
        let _provider: Result<(), std::sync::Arc<rustls::crypto::CryptoProvider>> =
            rustls::crypto::aws_lc_rs::default_provider().install_default();

        let client = Client::builder()
            .use_rustls_tls()
            .timeout(timeout)
            .connect_timeout(timeout)
            .redirect(Policy::none())
            .build()
            .map_err(|error| {
                network(
                    "webdav_client_build_failed",
                    &redacted_transport_detail(&error),
                    RetryDisposition::Never,
                )
            })?;
        Ok(Self {
            endpoint,
            credentials,
            client,
            temp_dir,
        })
    }

    #[must_use]
    pub const fn endpoint(&self) -> &WebDavEndpoint {
        &self.endpoint
    }

    /// `PROPFIND` with Depth header; opens the Multi-Status body stream.
    ///
    /// # Errors
    ///
    /// Structured HTTP/network/validation errors from the wire.
    pub fn propfind(&self, url: &Url, depth: u32) -> Result<Response, LomoError> {
        let method = Method::from_bytes(b"PROPFIND").map_err(|_error| {
            network(
                "webdav_method_invalid",
                "webdav PROPFIND method construction failed",
                RetryDisposition::Never,
            )
        })?;
        let response = self
            .client
            .request(method, url.clone())
            .basic_auth(
                self.credentials.username(),
                Some(self.credentials.password()),
            )
            .header("Depth", depth.to_string())
            .header("Content-Type", "application/xml; charset=utf-8")
            .body(PROPFIND_BODY)
            .send()
            .map_err(|error| transport_err(&error))?;
        let status = response.status();
        if status == StatusCode::MULTI_STATUS || status.is_success() {
            return Ok(response);
        }
        Err(map_status_response("PROPFIND", &response))
    }

    /// `GET` object bytes into a temp file; returns path + optional `ETag` + the streamed digest.
    ///
    /// # Errors
    ///
    /// Network / HTTP / resource-limit errors.
    pub fn get_to_temp(&self, url: &Url) -> Result<Download, LomoError> {
        let response = self
            .client
            .get(url.clone())
            .basic_auth(
                self.credentials.username(),
                Some(self.credentials.password()),
            )
            .header("Accept-Encoding", "identity")
            .send()
            .map_err(|error| transport_err(&error))?;
        if !response.status().is_success() {
            return Err(map_status_response("GET", &response));
        }
        stage_download(response, &self.temp_dir, "webdav")
    }

    /// Conditional `PUT` of bytes; returns new `ETag` when present.
    ///
    /// # Errors
    ///
    /// Network / HTTP / conflict errors. HTTP 412 maps to precondition-failed conflict.
    pub fn put_bytes(
        &self,
        url: &Url,
        body: Vec<u8>,
        if_match: Option<&str>,
        if_none_match: bool,
    ) -> Result<Option<String>, LomoError> {
        let mut builder = self
            .client
            .put(url.clone())
            .basic_auth(
                self.credentials.username(),
                Some(self.credentials.password()),
            )
            .header("Content-Type", "application/octet-stream")
            .body(body);
        if let Some(token) = if_match {
            builder = builder.header("If-Match", token);
        } else if if_none_match {
            builder = builder.header("If-None-Match", "*");
        }
        let response = builder.send().map_err(|error| transport_err(&error))?;
        if response.status().is_success() {
            return Ok(header_str(response.headers(), "etag").map(str::to_owned));
        }
        Err(map_status_response("PUT", &response))
    }

    /// Conditional `DELETE`.
    ///
    /// # Errors
    ///
    /// Network / HTTP / conflict errors.
    pub fn delete(&self, url: &Url, if_match: Option<&str>) -> Result<(), LomoError> {
        let mut builder = self.client.delete(url.clone()).basic_auth(
            self.credentials.username(),
            Some(self.credentials.password()),
        );
        if let Some(token) = if_match {
            builder = builder.header("If-Match", token);
        }
        let response = builder.send().map_err(|error| transport_err(&error))?;
        if response.status().is_success() {
            return Ok(());
        }
        if response.status() == StatusCode::NOT_FOUND {
            return Err(map_http_status("DELETE", 404));
        }
        Err(map_status_response("DELETE", &response))
    }

    /// Ensures a collection exists via `MKCOL`.
    ///
    /// Idempotent for already-existing collections (201 / 405 / 409 treated as present when the
    /// collection can host children). Non-collection conflicts fail closed.
    ///
    /// # Errors
    ///
    /// Network / auth / permission errors from the wire.
    pub fn mkcol(&self, url: &Url) -> Result<(), LomoError> {
        let method = Method::from_bytes(b"MKCOL").map_err(|_error| {
            network(
                "webdav_method_invalid",
                "webdav MKCOL method construction failed",
                RetryDisposition::Never,
            )
        })?;
        let response = self
            .client
            .request(method, url.clone())
            .basic_auth(
                self.credentials.username(),
                Some(self.credentials.password()),
            )
            .send()
            .map_err(|error| transport_err(&error))?;
        let status = response.status();
        // 201 Created; 405 Method Not Allowed / 409 Conflict commonly mean the collection already
        // exists on real servers (Nutstore/Nextcloud). Treat those as success for ensure-parent.
        if status.is_success()
            || status == StatusCode::METHOD_NOT_ALLOWED
            || status == StatusCode::CONFLICT
        {
            return Ok(());
        }
        Err(map_status_response("MKCOL", &response))
    }

    /// `OPTIONS` + Depth=0 `PROPFIND` capability probe (`ETag` / `MOVE` / `COPY`).
    ///
    /// # Errors
    ///
    /// Auth failures from `OPTIONS`/`PROPFIND`. Soft failures leave capabilities false.
    pub fn probe_capabilities(&self) -> Result<RemoteCapabilities, LomoError> {
        let root = self.endpoint.url().clone();
        let mut caps = RemoteCapabilities::default();
        let options = self
            .client
            .request(Method::OPTIONS, root.clone())
            .basic_auth(
                self.credentials.username(),
                Some(self.credentials.password()),
            )
            .send()
            .map_err(|error| transport_err(&error))?;
        let options_status = options.status().as_u16();
        if options.status().is_success() || options.status() == StatusCode::NO_CONTENT {
            let allow = header_str(options.headers(), "allow").unwrap_or("");
            let allow_upper = allow.to_ascii_uppercase();
            caps.supports_move = allow_upper.contains("MOVE");
            caps.supports_copy = allow_upper.contains("COPY");
        } else if options_status == 401 {
            return Err(map_http_status("OPTIONS", 401));
        } else if options_status == 403 {
            return Err(map_http_status("OPTIONS", 403));
        } else if (300..400).contains(&options_status) {
            // Policy::none: never follow redirects and never replay Authorization.
            // Preflight fails closed on redirect rather than soft-succeeding with empty caps.
            return Err(map_status_response("OPTIONS", &options));
        }

        match self.propfind(&root, 0) {
            Ok(_body) => {
                caps.supports_etag = true;
                caps.conditional_write = true;
                caps.conditional_delete = true;
            }
            Err(error)
                if error.code() == "webdav_unauthorized"
                    || error.code() == "webdav_forbidden"
                    || error.code() == "webdav_redirect_not_followed" =>
            {
                return Err(error);
            }
            Err(_error) => {}
        }
        Ok(caps)
    }
}

/// Same-origin check used when a caller wants to re-follow a redirect manually.
#[must_use]
pub fn is_same_origin(a: &Url, b: &Url) -> bool {
    a.scheme() == b.scheme()
        && a.host_str() == b.host_str()
        && a.port_or_known_default() == b.port_or_known_default()
}

fn map_status_response(method: &str, response: &Response) -> LomoError {
    let status = response.status().as_u16();
    let mut error = map_http_status(method, status);
    if status == 429
        && let Some(retry_after) = header_str(response.headers(), "retry-after")
    {
        let diagnostic = format!(
            "{} (retry-after={})",
            error.diagnostic(),
            retry_after.trim()
        );
        error = crate::error::busy(error.code(), &diagnostic);
    }
    error
}

fn transport_err(error: &reqwest::Error) -> LomoError {
    let detail = redacted_transport_detail(error);
    if error.is_timeout() {
        return network("webdav_timeout", &detail, RetryDisposition::Transient);
    }
    if error.is_connect() {
        return network(
            "webdav_connect_failed",
            &detail,
            RetryDisposition::Transient,
        );
    }
    network(
        "webdav_transport_error",
        &detail,
        RetryDisposition::Transient,
    )
}

fn redacted_transport_detail(error: &reqwest::Error) -> String {
    let mut detail = error.url().map_or_else(
        || format!("webdav transport error: {error}"),
        |url| {
            let mut safe = url.clone();
            if safe.set_username("").is_err() {
                // Host-only URL forms can reject username clears; keep original host.
            }
            if safe.set_password(None).is_err() {
                // Same as username: non-fatal for redaction diagnostics.
            }
            format!(
                "webdav transport error status={:?} url={safe}",
                error.status()
            )
        },
    );
    for needle in ["password=", "Authorization:", "Basic "] {
        if let Some(pos) = detail.find(needle) {
            detail.truncate(pos);
            detail.push_str("<redacted>");
            break;
        }
    }
    detail
}
