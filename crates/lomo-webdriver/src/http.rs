use std::{
    io::Write as _,
    sync::mpsc,
    thread::{self, JoinHandle},
    time::Duration,
};

use anyhow::{Context, Result, anyhow, bail};
use serde_json::Value;

struct HttpJob {
    method: String,
    url: String,
    body: Option<Value>,
    reply: mpsc::Sender<Result<(u16, String)>>,
}

/// Dedicated OS-thread HTTP client so `reqwest::blocking` never constructs or drops a Tokio
/// runtime inside Cucumber's async runtime.
pub struct WebDriverHttp {
    tx: Option<mpsc::Sender<HttpJob>>,
    join: Option<JoinHandle<()>>,
}

impl std::fmt::Debug for WebDriverHttp {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("WebDriverHttp")
            .field("active", &self.tx.is_some())
            .finish_non_exhaustive()
    }
}

impl WebDriverHttp {
    pub fn start() -> Result<Self> {
        let (tx, rx) = mpsc::channel::<HttpJob>();
        let join = thread::Builder::new()
            .name("lomo-webdriver-http".to_owned())
            .spawn(move || {
                let client = reqwest::blocking::Client::builder()
                    .no_proxy()
                    .redirect(reqwest::redirect::Policy::none())
                    .timeout(Duration::from_secs(30))
                    .build();
                while let Ok(job) = rx.recv() {
                    let result = match &client {
                        Ok(client) => {
                            execute_http(client, &job.method, &job.url, job.body.as_ref())
                        }
                        Err(error) => Err(anyhow!("initialize local WebDriver client: {error}")),
                    };
                    if job.reply.send(result).is_err() {
                        // The synchronous caller has stopped waiting and cannot receive a retry.
                        break;
                    }
                }
            })
            .context("spawn WebDriver HTTP worker thread")?;
        Ok(Self {
            tx: Some(tx),
            join: Some(join),
        })
    }

    pub fn request(&self, method: &str, url: &str, body: Option<Value>) -> Result<(u16, String)> {
        let tx = self.tx.as_ref().context("WebDriver HTTP worker stopped")?;
        let (reply_tx, reply_rx) = mpsc::channel();
        tx.send(HttpJob {
            method: method.to_owned(),
            url: url.to_owned(),
            body,
            reply: reply_tx,
        })
        .map_err(|_send| anyhow!("WebDriver HTTP worker channel closed"))?;
        reply_rx
            .recv()
            .map_err(|_recv| anyhow!("WebDriver HTTP worker dropped response"))?
    }
}

impl Drop for WebDriverHttp {
    fn drop(&mut self) {
        self.tx.take();
        if let Some(join) = self.join.take()
            && join.join().is_err()
        {
            let _logged = writeln!(std::io::stderr(), "WebDriver HTTP worker panicked");
        }
    }
}

fn execute_http(
    client: &reqwest::blocking::Client,
    method: &str,
    url: &str,
    body: Option<&Value>,
) -> Result<(u16, String)> {
    let mut builder = match method {
        "GET" => client.get(url),
        "POST" => client.post(url),
        "DELETE" => client.delete(url),
        other => bail!("unsupported HTTP method `{other}`"),
    };
    if let Some(payload) = body {
        let encoded = serde_json::to_vec(payload).context("serialize WebDriver JSON payload")?;
        builder = builder
            .header("Content-Type", "application/json; charset=utf-8")
            .body(encoded);
    }
    let response = builder
        .send()
        .with_context(|| format!("WebDriver {method} {url}"))?;
    let status = response.status().as_u16();
    let text = response
        .text()
        .with_context(|| format!("read WebDriver response body from {url}"))?;
    Ok((status, text))
}
