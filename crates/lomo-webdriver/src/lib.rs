//! Shared host-only W3C session for Android behavior tests and hierarchy snapshots.
//! The caller owns APK selection and workspace state. A session only manages the test server.

mod http;
mod source;

pub use source::{Element, parse_hierarchy};

use anyhow::{Context, Result, ensure};
use http::WebDriverHttp;
use serde_json::{Value, json};
use std::{
    io::Write as _,
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    thread,
    time::{Duration, Instant},
};

const UIA2_TEST_RUNNER: &str =
    "io.appium.uiautomator2.server.test/androidx.test.runner.AndroidJUnitRunner";

#[derive(Debug)]
pub struct Session {
    adb: PathBuf,
    serial: String,
    local_port: Option<u16>,
    base_url: String,
    id: Option<String>,
    http: WebDriverHttp,
    instrumentation: Option<Child>,
}

impl Session {
    /// Starts the pinned instrumentation with a port allocated atomically by ADB.
    ///
    /// # Errors
    /// Fails when forwarding, server readiness, or session negotiation fails.
    pub fn start(adb: &Path, serial: &str) -> Result<Self> {
        let http = WebDriverHttp::start()?;
        for package in [
            "io.appium.uiautomator2.server",
            "io.appium.uiautomator2.server.test",
        ] {
            adb_checked(adb, serial, &["shell", "am", "force-stop", package])?;
        }
        let local_port: u16 = adb_checked(adb, serial, &["forward", "tcp:0", "tcp:6790"])?
            .trim()
            .parse()
            .context("read port allocated by adb forward")?;
        let mut session = Self {
            adb: adb.to_owned(),
            serial: serial.to_owned(),
            local_port: Some(local_port),
            base_url: format!("http://127.0.0.1:{local_port}"),
            id: None,
            http,
            instrumentation: None,
        };
        session.instrumentation = Some(
            Command::new(adb)
                .args([
                    "-s",
                    serial,
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "disableAnalytics",
                    "true",
                    UIA2_TEST_RUNNER,
                ])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .context("spawn appium-uiautomator2-server instrumentation")?,
        );
        wait_for_server_ready(
            &session.http,
            &session.base_url,
            session
                .instrumentation
                .as_mut()
                .context("missing instrumentation process")?,
        )?;
        session.id = Some(create_webdriver_session(&session.http, &session.base_url)?);
        // Use real accessibility nodes only. The pinned server synthesizes toast nodes by
        // reflecting on AccessibilityNodeInfo.mSealed, which is absent on Android 15.
        let (status, response) = session.request(
            "POST",
            "/appium/settings",
            Some(json!({"settings": {"enableNotificationListener": false}})),
        )?;
        ensure!(
            status == 200,
            "configure WebDriver snapshot settings ({status}): {response}"
        );
        Ok(session)
    }

    /// Sends a request to this session, preserving W3C error payloads for callers.
    ///
    /// # Errors
    /// Fails when the session is unavailable or transport fails.
    pub fn request(
        &self,
        method: &str,
        suffix: &str,
        payload: Option<Value>,
    ) -> Result<(u16, String)> {
        let id = self.id.as_ref().context("no active WebDriver session")?;
        self.http.request(
            method,
            &format!("{}/session/{id}{suffix}", self.base_url),
            payload,
        )
    }

    /// Fetches the current view hierarchy without changing the foreground app.
    ///
    /// # Errors
    /// Fails on transport errors or invalid W3C responses.
    pub fn source(&self) -> Result<String> {
        let (mut status, mut text) = self.request("GET", "/source", None)?;
        // A fullscreen transition can detach the root that UiAutomation picked for this
        // snapshot. Ask for a fresh root once, without replaying the action that opened it.
        if status == 500 {
            let failure: Value = serde_json::from_str(&text)
                .with_context(|| format!("invalid WebDriver GET /source error: {text}"))?;
            if failure.pointer("/value/error").and_then(Value::as_str) == Some("unknown error")
                && failure
                    .pointer("/value/message")
                    .and_then(Value::as_str)
                    .is_some_and(|message| {
                        message.starts_with("Timed out after ")
                            && message.contains(
                                "waiting for the root AccessibilityNodeInfo in the active window",
                            )
                    })
            {
                (status, text) = self
                    .request("GET", "/source", None)
                    .context("refresh WebDriver source after active window timeout")?;
            }
        }
        ensure!(
            status == 200,
            "WebDriver GET /source failed ({status}): {text}"
        );
        let parsed: Value = serde_json::from_str(&text).context("parse /source JSON")?;
        parsed
            .get("value")
            .and_then(Value::as_str)
            .map(str::to_owned)
            .context("WebDriver /source response missing string value")
    }

    /// Disconnect the test client and release its dedicated ADB forwarding rule.
    ///
    /// # Errors
    /// Reports cleanup failures after attempting each independent teardown step.
    pub fn close(mut self) -> Result<()> {
        self.shutdown()
    }

    fn shutdown(&mut self) -> Result<()> {
        let Some(port) = self.local_port.take() else {
            return Ok(());
        };
        let mut errors = Vec::new();
        if self.id.is_some() {
            match self.request("DELETE", "", None) {
                Ok((200 | 204, _)) => {}
                Ok((status, body)) => errors.push(format!("delete session ({status}): {body}")),
                Err(error) => errors.push(format!("delete session: {error:#}")),
            }
        }
        if let Some(mut child) = self.instrumentation.take() {
            self.stop_instrumentation(&mut child, &mut errors);
        }
        if let Err(error) = adb_checked(
            &self.adb,
            &self.serial,
            &["forward", "--remove", &format!("tcp:{port}")],
        ) {
            errors.push(format!("remove ADB forward: {error:#}"));
        }
        ensure!(
            errors.is_empty(),
            "WebDriver shutdown errors: {}",
            errors.join(", ")
        );
        Ok(())
    }

    fn stop_instrumentation(&self, child: &mut Child, errors: &mut Vec<String>) {
        // Let instrumentation disconnect UiAutomation before stopping the ADB client.
        let deadline = Instant::now() + Duration::from_secs(2);
        loop {
            match child.try_wait() {
                Ok(Some(_)) => return,
                Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(50)),
                Ok(None) => break,
                Err(error) => {
                    errors.push(format!("poll instrumentation: {error}"));
                    break;
                }
            }
        }
        if let Err(error) = adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "am", "force-stop", "io.appium.uiautomator2.server"],
        ) {
            errors.push(format!("stop server: {error:#}"));
        }
        if let Err(error) = child.kill().and_then(|()| child.wait()) {
            errors.push(format!("reap instrumentation: {error}"));
        }
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        if let Err(error) = self.shutdown() {
            let _logged = writeln!(std::io::stderr(), "{error:#}");
        }
    }
}

/// Runs an ADB command and preserves its exit status and raw streams.
///
/// # Errors
/// Fails if the process cannot start or the output cannot be captured.
pub fn adb_cmd(adb: &Path, serial: &str, args: &[&str]) -> Result<std::process::Output> {
    Command::new(adb)
        .args(["-s", serial])
        .args(args)
        .output()
        .with_context(|| format!("invoke adb -s {serial} {}", args.join(" ")))
}

/// Executes a device command and checks its exit code.
///
/// # Errors
/// Fails when the command could not be run or returned a nonzero status.
pub fn adb_checked(adb: &Path, serial: &str, args: &[&str]) -> Result<String> {
    let out = adb_cmd(adb, serial, args)?;
    ensure!(
        out.status.success(),
        "adb -s {serial} {} failed ({}): {}",
        args.join(" "),
        out.status,
        String::from_utf8_lossy(&out.stderr)
    );
    Ok(String::from_utf8_lossy(&out.stdout).into_owned())
}

/// Verify two independently selected Android installations before either app is reset.
/// A single device may appear under multiple ADB transport names.
///
/// # Errors
/// Rejects matching serials, duplicate Android identities and unavailable identity data.
pub fn verify_device_pair(adb: &Path, primary: &str, peer: &str) -> Result<()> {
    ensure!(
        !primary.trim().is_empty() && !peer.trim().is_empty() && primary != peer,
        "select two distinct Android test devices"
    );
    let identity = |serial: &str| -> Result<u64> {
        let id = adb_checked(
            adb,
            serial,
            &["shell", "settings", "get", "secure", "android_id"],
        )?;
        u64::from_str_radix(id.trim(), 16)
            .with_context(|| format!("missing Android identity on {serial}"))
    };
    ensure!(
        identity(primary)? != identity(peer)?,
        "both transports select the same Android identity"
    );
    Ok(())
}

fn wait_for_server_ready(http: &WebDriverHttp, base_url: &str, child: &mut Child) -> Result<()> {
    let url = format!("{base_url}/status");
    let deadline = Instant::now() + Duration::from_secs(25);
    loop {
        if let Some(status) = child
            .try_wait()
            .context("poll UiAutomator2 instrumentation")?
        {
            anyhow::bail!("UiAutomator2 instrumentation exited before startup: {status}");
        }
        let pending = match http.request("GET", &url, None) {
            Ok((200, body)) => {
                let parsed: Value =
                    serde_json::from_str(&body).context("invalid WebDriver status response")?;
                if parsed
                    .pointer("/value/ready")
                    .and_then(Value::as_bool)
                    .context("missing ready flag")?
                {
                    return Ok(());
                }
                body
            }
            Ok((status, body)) => format!("HTTP {status}: {body}"),
            Err(error) => format!("{error:#}"),
        };
        ensure!(
            Instant::now() < deadline,
            "appium-uiautomator2-server did not become ready at {url}: {pending}"
        );
        thread::sleep(Duration::from_millis(250));
    }
}

fn create_webdriver_session(http: &WebDriverHttp, base_url: &str) -> Result<String> {
    let url = format!("{base_url}/session");
    let payload = json!({
        "capabilities": {
            "alwaysMatch": {
                "platformName": "Android"
            }
        }
    });
    let (status, body) = http.request("POST", &url, Some(payload))?;
    ensure!(
        status == 200,
        "WebDriver POST /session failed ({status}): {body}"
    );
    let parsed: Value = serde_json::from_str(&body).context("parse /session JSON")?;
    parsed
        .get("value")
        .and_then(|v| v.get("sessionId"))
        .and_then(Value::as_str)
        .or_else(|| parsed.get("sessionId").and_then(Value::as_str))
        .map(str::to_owned)
        .with_context(|| format!("WebDriver /session response missing sessionId: {body}"))
}
