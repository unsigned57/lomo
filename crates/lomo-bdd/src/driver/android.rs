//! Black-box Android driver exercising the real Debug APK on redroid or physical devices via
//! upstream `appium-uiautomator2-server` (W3C `WebDriver` HTTP over `adb forward`).
//!
//! Zero Kotlin/Android compile dependency: communicates purely over ADB and standard W3C
//! `WebDriver` endpoints using `benchmark_*` semantic anchors.

use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    process::Command,
    sync::Mutex,
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use anyhow::{Context, Result, bail, ensure};
use lomo_webdriver::{Element, Session, adb_checked, adb_cmd, parse_hierarchy};
use serde_json::{Value, json};

use crate::driver::{MobileInteraction, ObservedMemo, ObservedTask, SystemDriver, TargetKind};

mod interactions;
mod media;
mod nearby;

const TASK_ROW: &str = "benchmark_task_row";
const PINNED_BADGE: &str = "benchmark_memo_pinned_badge";
const APP_PACKAGE: &str = "com.lomo.app";
const APP_ACTIVITY: &str = "com.lomo.app/.MainActivity";
const WAIT_TIMEOUT: Duration = Duration::from_secs(20);
const POLL_INTERVAL: Duration = Duration::from_millis(60);

struct SharedUia2Server {
    adb: PathBuf,
    serial: String,
    session: Session,
    workspace_folder: String,
    workspace_authorized: bool,
}

impl SharedUia2Server {
    fn shutdown(self) -> Result<()> {
        let closed = self.session.close();
        let cleanup = format!(
            "rm -rf /sdcard/Documents/{0} /sdcard/Download/{0}",
            self.workspace_folder
        );
        let removed = adb_checked(&self.adb, &self.serial, &["shell", &cleanup]);
        match (closed, removed) {
            (Err(error), Err(cleanup)) => {
                Err(error.context(format!("workspace cleanup also failed: {cleanup:#}")))
            }
            (result, Ok(_)) => result,
            (Ok(()), Err(error)) => Err(error.context("BDD workspace cleanup failed")),
        }
    }
}

static SHARED_SERVERS: Mutex<BTreeMap<String, SharedUia2Server>> = Mutex::new(BTreeMap::new());

/// Tears down the shared `UiAutomator2` server, port forward, and temporary device workspace at
/// the end of a BDD test run.
///
/// # Errors
/// Reports session teardown, lost server state and workspace cleanup failures.
pub fn shutdown_shared_server() -> Result<()> {
    let servers = std::mem::take(&mut *shared_servers()?);
    let mut failures = Vec::new();
    for (serial, server) in servers {
        if let Err(error) = server.shutdown() {
            failures.push(format!("{serial}: {error:#}"));
        }
    }
    ensure!(failures.is_empty(), "device cleanup failed: {failures:?}");
    Ok(())
}

fn shared_servers() -> Result<std::sync::MutexGuard<'static, BTreeMap<String, SharedUia2Server>>> {
    SHARED_SERVERS
        .lock()
        .map_err(|_poison| anyhow::anyhow!("shared Android driver lock poisoned"))
}

#[derive(Clone, Debug, Default)]
struct XmlNode {
    resource_id: String,
    text: String,
    content_desc: String,
    clickable: bool,
    enabled: bool,
    checked: Option<bool>,
    scrollable: bool,
    bounds: Option<(i32, i32, i32, i32)>,
    children: Vec<Self>,
}

impl XmlNode {
    fn all_text(&self, out: &mut Vec<String>, exclude: &dyn Fn(&Self) -> bool) {
        if !self.text.trim().is_empty() {
            out.push(self.text.trim().to_owned());
        }
        if !self.content_desc.trim().is_empty() && self.content_desc.trim() != self.text.trim() {
            out.push(self.content_desc.trim().to_owned());
        }
        for child in &self.children {
            if !exclude(child) {
                child.all_text(out, exclude);
            }
        }
    }

    fn combined_text(&self) -> String {
        self.text_excluding(&|_| false)
    }

    fn text_excluding(&self, exclude: &dyn Fn(&Self) -> bool) -> String {
        let mut parts = Vec::new();
        self.all_text(&mut parts, exclude);
        parts.join(" ")
    }

    fn memo_text(&self) -> String {
        self.text_excluding(&|node| {
            resource_id_matches(node, PINNED_BADGE)
                || node.resource_id.contains("benchmark_memo_menu_")
        })
    }

    fn pinned(&self) -> bool {
        self.first(&|node| resource_id_matches(node, PINNED_BADGE))
            .is_some()
    }

    fn task_label(&self) -> String {
        // A nested task owns its own text and checkbox.
        self.text_excluding(&|node| resource_id_matches(node, TASK_ROW))
    }

    fn task_checkbox(&self) -> Result<(&Self, bool)> {
        let mut controls = self
            .children
            .iter()
            .filter(|node| resource_id_matches(node, "benchmark_task_checkbox"));
        let control = controls
            .next()
            .context("task row missing its own checkbox")?;
        ensure!(controls.next().is_none(), "ambiguous task row checkboxes");
        let checked = control
            .checked
            .context("task checkbox has no observable checked state")?;
        Ok((control, checked))
    }

    fn find_all<'a>(&'a self, pred: &dyn Fn(&Self) -> bool, out: &mut Vec<&'a Self>) {
        if pred(self) {
            out.push(self);
        }
        for child in &self.children {
            child.find_all(pred, out);
        }
    }

    fn center(&self) -> Option<(i32, i32)> {
        let (x1, y1, x2, y2) = self.bounds?;
        Some((i32::midpoint(x1, x2), i32::midpoint(y1, y2)))
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum AndroidSurface {
    MainFeed,
    Search,
    TagFilter,
}

/// Real Android black-box driver communicating with `appium-uiautomator2-server` over W3C `WebDriver`.
#[derive(Debug)]
pub struct AndroidDriver {
    adb: PathBuf,
    serial: String,
    session: Option<Session>,
    workspace_folder: String,
    workspace_authorized: bool,
    surface: AndroidSurface,
    paused_position: Option<String>,
    exchange: Option<Box<nearby::Exchange>>,
}

impl AndroidDriver {
    /// Connects to the shared `UiAutomator2` instance before driving onboarding.
    ///
    /// # Errors
    /// Fails if ADB, `UiAutomator2` server, or the Android app cannot be started.
    pub(crate) fn connect() -> Result<Self> {
        let adb = resolve_adb_path();
        let serial = resolve_android_serial(&adb)?;
        Self::connect_device(adb, serial)
    }

    fn connect_device(adb: PathBuf, serial: String) -> Result<Self> {
        let retained = shared_servers()?.remove(&serial);
        let Some(server) = retained else {
            return Self::boot_fresh_server(adb, serial);
        };
        // Settings, permissions and failed scenarios require a clean install state.
        // Session teardown runs outside the mutex and remains observable by the runner.
        if !server.workspace_authorized {
            server.shutdown()?;
            return Self::boot_fresh_server(adb, serial);
        }
        Ok(Self {
            adb: server.adb,
            serial: server.serial,
            session: Some(server.session),
            workspace_folder: server.workspace_folder,
            workspace_authorized: true,
            surface: AndroidSurface::MainFeed,
            paused_position: None,
            exchange: None,
        })
    }

    fn boot_fresh_server(adb: PathBuf, serial: String) -> Result<Self> {
        // Verify run-as before resetting anything. Preserve ADB's reason, including a lost device.
        adb_checked(&adb, &serial, &["shell", "run-as", APP_PACKAGE, "id"])?;
        adb_checked(&adb, &serial, &["shell", "am", "force-stop", APP_PACKAGE])?;
        let cleared = adb_checked(&adb, &serial, &["shell", "pm", "clear", APP_PACKAGE])?;
        ensure!(
            cleared.trim() == "Success",
            "failed to reset the debug app on {serial}"
        );
        let session = Session::start(&adb, &serial)?;
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos();
        let workspace_folder = format!("lomo-bdd-{nanos}");
        let provision =
            format!("mkdir -p /sdcard/Documents && mkdir /sdcard/Documents/{workspace_folder}");
        adb_checked(&adb, &serial, &["shell", &provision])?;
        Ok(Self {
            adb,
            serial,
            session: Some(session),
            workspace_folder,
            workspace_authorized: false,
            surface: AndroidSurface::MainFeed,
            paused_position: None,
            exchange: None,
        })
    }

    fn session(&self) -> Result<&Session> {
        self.session
            .as_ref()
            .context("WebDriver session already detached")
    }

    fn page_source(&self) -> Result<String> {
        self.session()?.source()
    }

    fn hierarchy(&self) -> Result<XmlNode> {
        let root = parse_xml_hierarchy(&self.page_source()?)?;
        if root
            .first(&|n| n.resource_id == "android:id/immersive_cling_title")
            .is_some()
        {
            let ok = root
                .first(&|n| n.resource_id == "android:id/ok")
                .context("fullscreen introduction missing acknowledgement")?;
            self.tap_center(ok)?;
            return parse_xml_hierarchy(&self.page_source()?);
        }
        Ok(root)
    }

    fn wait_for_node(
        &self,
        description: &str,
        timeout: Duration,
        pred: &dyn Fn(&XmlNode) -> bool,
    ) -> Result<XmlNode> {
        let deadline = Instant::now() + timeout;
        loop {
            let root = self.hierarchy()?;
            if let Some(first) = root.first(pred) {
                return Ok(first.clone());
            }
            if Instant::now() >= deadline {
                bail!(
                    "timed out waiting for Android node ({description}). Visible labels: {}",
                    root.combined_text()
                );
            }
            thread::sleep(POLL_INTERVAL);
        }
    }

    fn wait_until_gone(
        &self,
        description: &str,
        timeout: Duration,
        pred: &dyn Fn(&XmlNode) -> bool,
    ) -> Result<()> {
        let deadline = Instant::now() + timeout;
        loop {
            if self.hierarchy()?.first(pred).is_none() {
                return Ok(());
            }
            if Instant::now() >= deadline {
                bail!("timed out waiting for Android node to disappear ({description})");
            }
            thread::sleep(POLL_INTERVAL);
        }
    }

    fn tap_center(&self, node: &XmlNode) -> Result<()> {
        let (x, y) = node
            .center()
            .with_context(|| format!("node `{}` lacks bounds", node.resource_id))?;
        self.tap_xy(x, y)
    }

    fn tap_xy(&self, x: i32, y: i32) -> Result<()> {
        self.touch((x, y), (x, y), 40)
    }

    fn long_press_xy(&self, x: i32, y: i32) -> Result<()> {
        self.touch((x, y), (x, y), 700)
    }

    fn touch(&self, start: (i32, i32), end: (i32, i32), duration: u64) -> Result<()> {
        let movement = if start == end {
            json!({"type": "pause", "duration": duration})
        } else {
            json!({"type": "pointerMove", "duration": duration, "x": end.0, "y": end.1})
        };
        let actions = json!({
            "actions": [{
                "type": "pointer",
                "id": "finger1",
                "parameters": { "pointerType": "touch" },
                "actions": [
                    { "type": "pointerMove", "duration": 0, "x": start.0, "y": start.1 },
                    { "type": "pointerDown", "button": 0 },
                    movement,
                    { "type": "pointerUp", "button": 0 }
                ]
            }]
        });
        let (status, text) = self.session()?.request("POST", "/actions", Some(actions))?;
        ensure!(
            status == 200,
            "WebDriver touch {start:?} to {end:?} failed ({status}): {text}"
        );
        thread::sleep(Duration::from_millis(100));
        Ok(())
    }

    fn tap_anchor(&self, anchor: &str) -> Result<()> {
        let node = self.wait_for_node(anchor, WAIT_TIMEOUT, &|n| resource_id_matches(n, anchor))?;
        self.tap_center(&node)
    }

    fn tap_text(&self, label: &str) -> Result<()> {
        let node = self.wait_for_node(label, WAIT_TIMEOUT, &|n| {
            n.text.eq_ignore_ascii_case(label) || n.content_desc.eq_ignore_ascii_case(label)
        })?;
        self.tap_center(&node)
    }

    fn find_wd_element_by_anchor(&self, anchor: &str) -> Result<String> {
        let payload = json!({
            "strategy": "-android uiautomator",
            "selector": format!("new UiSelector().resourceIdMatches(\".*{anchor}$\")"),
            "context": ""
        });
        let (status, text) = self.session()?.request("POST", "/element", Some(payload))?;
        ensure!(
            status == 200,
            "find element `{anchor}` failed ({status}): {text}"
        );
        extract_element_id(&text)
    }

    fn set_element_text(&self, element_id: &str, value: &str, replace: bool) -> Result<()> {
        let payload = json!({ "text": value, "replace": replace });
        let (status, text) = self.session()?.request(
            "POST",
            &format!("/element/{element_id}/value"),
            Some(payload),
        )?;
        ensure!(
            status == 200,
            "set text on element `{element_id}` failed ({status}): {text}"
        );
        thread::sleep(Duration::from_millis(90));
        Ok(())
    }

    fn press_back(&self) -> Result<()> {
        let (status, text) = self.session()?.request("POST", "/back", Some(json!({})))?;
        ensure!(status == 200, "WebDriver back failed ({status}): {text}");
        thread::sleep(Duration::from_millis(120));
        Ok(())
    }

    pub(crate) fn reset_and_launch_empty_workspace(&mut self) -> Result<()> {
        let previously_authorized = std::mem::take(&mut self.workspace_authorized);
        if previously_authorized {
            adb_checked(
                &self.adb,
                &self.serial,
                &["shell", "am", "force-stop", APP_PACKAGE],
            )?;
            let clear_workspace = format!(
                "find /sdcard/Documents/{} -mindepth 1 -delete",
                self.workspace_folder
            );
            adb_checked(&self.adb, &self.serial, &["shell", &clear_workspace])?;
            adb_checked(
                &self.adb,
                &self.serial,
                &[
                    "shell",
                    "run-as",
                    APP_PACKAGE,
                    "rm",
                    "-rf",
                    "files/lomo-engine",
                    "files/lomo-host-media-stage",
                    "files/lomo-reminder-ledger",
                    "files/widget-glance-snapshot.json",
                    "cache",
                ],
            )?;
        }

        adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "am", "start", "-W", "-n", APP_ACTIVITY],
        )?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        if !previously_authorized {
            let button = self.wait_for_node("workspace setup", WAIT_TIMEOUT, &|n| {
                matches!(n.text.as_str(), "Go to Settings" | "前往设置")
            })?;
            self.tap_center(&button)?;
            self.tap_text("Memo Directory")?;
            self.open_test_directory()?;
            self.confirm_directory(&self.workspace_folder)?;
            self.wait_for_node("committed memo directory", WAIT_TIMEOUT, &|n| {
                resource_id_matches(n, "benchmark_settings_root")
                    && n.first(&|entry| entry.label_is(&self.workspace_folder))
                        .is_some()
            })?;
            self.press_back()?;
        }
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        self.wait_until_gone("Go to Settings", WAIT_TIMEOUT, &|n| {
            n.text == "Go to Settings"
        })?;
        self.wait_for_node("empty authorized feed", WAIT_TIMEOUT, &is_empty_feed)?;
        self.workspace_authorized = true;
        self.surface = AndroidSurface::MainFeed;
        Ok(())
    }

    fn wait_for_edittext(&self) -> Result<String> {
        let deadline = Instant::now() + WAIT_TIMEOUT;
        let payload = json!({
            "strategy": "class name",
            "selector": "android.widget.EditText",
            "context": ""
        });
        loop {
            let (status, body) =
                self.session()?
                    .request("POST", "/element", Some(payload.clone()))?;
            if status == 200 {
                return extract_element_id(&body);
            }
            ensure!(
                status == 404
                    && serde_json::from_str::<Value>(&body)?
                        .pointer("/value/error")
                        .and_then(Value::as_str)
                        == Some("no such element"),
                "find EditText failed ({status}): {body}"
            );
            ensure!(
                Instant::now() < deadline,
                "timed out waiting for Android EditText in folder dialog"
            );
            thread::sleep(POLL_INTERVAL);
        }
    }

    fn ensure_main_feed(&mut self) -> Result<XmlNode> {
        match self.surface {
            AndroidSurface::MainFeed => {}
            AndroidSurface::Search => self.clear_search()?,
            AndroidSurface::TagFilter => self.clear_tag_filter()?,
        }
        let root = self.hierarchy()?;
        if root
            .first(&|n| resource_id_matches(n, "benchmark_main_root"))
            .is_some()
        {
            return Ok(root);
        }
        self.press_back()?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })
    }

    fn open_memo_menu_for(&self, snippet: &str) -> Result<()> {
        let card = self.wait_for_node(
            &format!("memo card containing `{snippet}`"),
            WAIT_TIMEOUT,
            &|n| n.resource_id.contains("benchmark_memo_card_") && n.memo_text().contains(snippet),
        )?;
        let mut menu_buttons = Vec::new();
        card.find_all(
            &|n| n.resource_id.contains("benchmark_memo_menu_"),
            &mut menu_buttons,
        );
        if let Some(button) = menu_buttons.first() {
            self.tap_center(button)?;
        } else {
            let (x, y) = card.center().context("memo card lacks bounds")?;
            self.long_press_xy(x, y)?;
        }
        self.wait_for_node("benchmark_memo_menu_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_memo_menu_root")
                || resource_id_matches(n, "benchmark_memo_action_delete")
                || resource_id_matches(n, "benchmark_trash_action_restore")
        })?;
        Ok(())
    }

    fn open_trash_screen(&mut self) -> Result<()> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_drawer_button")?;
        self.tap_anchor("benchmark_drawer_trash")?;
        self.wait_for_node("benchmark_trash_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_trash_root")
        })?;
        Ok(())
    }

    fn read_cards_on_current_screen(&self) -> Result<Vec<ObservedMemo>> {
        let root = self.hierarchy()?;
        let mut cards = Vec::new();
        root.find_all(
            &|n| n.resource_id.contains("benchmark_memo_card_"),
            &mut cards,
        );
        Ok(cards
            .into_iter()
            .map(|card| ObservedMemo {
                content: card.memo_text(),
                pinned: card.pinned(),
            })
            .collect())
    }

    fn return_to_main_feed_via_back(&self) -> Result<()> {
        for _ in 0..3 {
            let root = self.hierarchy()?;
            if root
                .first(&|n| resource_id_matches(n, "benchmark_main_root"))
                .is_some()
                && root
                    .first(&|n| {
                        matches!(
                            n.resource_id.as_str(),
                            "benchmark_input_sheet_root"
                                | "benchmark_filter_sheet_root"
                                | "benchmark_memo_menu_root"
                        )
                    })
                    .is_none()
            {
                return Ok(());
            }
            self.press_back()?;
            thread::sleep(Duration::from_millis(250));
        }
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        Ok(())
    }
}

impl SystemDriver for AndroidDriver {
    fn target_kind(&self) -> TargetKind {
        TargetKind::Android
    }

    fn mobile_interaction(&mut self, action: MobileInteraction<'_>) -> Result<()> {
        self.interact(action)
    }

    fn create_memo(&mut self, content: &str) -> Result<()> {
        let existing = self.start_draft(content)?;
        self.submit_draft()?;
        let probe = content
            .lines()
            .map(str::trim)
            .find(|line| !line.is_empty() && !line.starts_with("```"))
            .and_then(|line| {
                line.split_whitespace().find(|tok| {
                    !matches!(*tok, "[x]" | "[X]") && tok.chars().any(char::is_alphanumeric)
                })
            })
            .unwrap_or(content);
        self.wait_for_node(&format!("created memo `{probe}`"), WAIT_TIMEOUT, &|n| {
            n.resource_id.contains("benchmark_memo_card_")
                && !existing.contains(&n.resource_id)
                && n.memo_text().contains(probe)
        })?;
        Ok(())
    }

    fn edit_memo(&mut self, original_snippet: &str, new_content: &str) -> Result<()> {
        self.ensure_main_feed()?;
        self.open_memo_menu_for(original_snippet)?;
        self.tap_anchor("benchmark_memo_action_edit")?;
        self.wait_for_node("benchmark_input_editor", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_input_editor")
        })?;
        self.replace_draft(new_content)?;
        self.submit_draft()?;
        self.wait_for_node(
            &format!("edited memo `{new_content}`"),
            WAIT_TIMEOUT,
            &|n| {
                n.resource_id.contains("benchmark_memo_card_")
                    && n.memo_text().contains(new_content)
            },
        )?;
        Ok(())
    }

    fn pin_memo(&mut self, snippet: &str, pinned: bool) -> Result<()> {
        self.ensure_main_feed()?;
        self.open_memo_menu_for(snippet)?;
        self.tap_anchor("benchmark_memo_action_pin")?;
        self.wait_for_node(
            &format!("pin badge for {snippet}: {pinned}"),
            WAIT_TIMEOUT,
            &|n| {
                n.resource_id.contains("benchmark_memo_card_")
                    && n.memo_text().contains(snippet)
                    && n.pinned() == pinned
            },
        )?;
        Ok(())
    }

    fn delete_memo(&mut self, snippet: &str) -> Result<()> {
        self.ensure_main_feed()?;
        self.open_memo_menu_for(snippet)?;
        self.tap_anchor("benchmark_memo_action_delete")?;
        self.wait_until_gone(&format!("deleted memo `{snippet}`"), WAIT_TIMEOUT, &|n| {
            n.resource_id.contains("benchmark_memo_card_") && n.memo_text().contains(snippet)
        })?;
        Ok(())
    }

    fn restore_memo_from_trash(&mut self, snippet: &str) -> Result<()> {
        self.open_trash_screen()?;
        self.open_memo_menu_for(snippet)?;
        self.tap_anchor("benchmark_trash_action_restore")?;
        self.wait_until_gone(
            &format!("restored memo `{snippet}` leaving trash"),
            WAIT_TIMEOUT,
            &|n| n.resource_id.contains("benchmark_memo_card_") && n.memo_text().contains(snippet),
        )?;
        self.press_back()?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        Ok(())
    }

    fn empty_trash(&mut self) -> Result<u64> {
        self.open_trash_screen()?;
        self.wait_for_node("loaded trash", WAIT_TIMEOUT, &|node| {
            node.resource_id.contains("benchmark_memo_card_")
                || node.text == "Trash is empty"
                || node.text == "回收站为空"
        })?;
        let before = self.read_cards_on_current_screen()?.len();
        if before == 0 {
            self.press_back()?;
            return Ok(0);
        }
        self.tap_text("Clear trash")?;
        self.tap_text("Clear")?;
        self.wait_for_node("Trash is empty", WAIT_TIMEOUT, &|n| {
            n.text.contains("Trash is empty") || n.text.contains("回收站为空")
        })?;
        self.press_back()?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        u64::try_from(before).context("trash memo count exceeds u64")
    }

    fn list_visible_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        if self.surface == AndroidSurface::MainFeed {
            self.ensure_main_feed()?;
        }
        self.read_cards_on_current_screen()
    }

    fn list_trash_memos(&mut self) -> Result<Vec<ObservedMemo>> {
        self.open_trash_screen()?;
        self.wait_for_node("loaded trash", WAIT_TIMEOUT, &|node| {
            node.resource_id.contains("benchmark_memo_card_")
                || node.text == "Trash is empty"
                || node.text == "回收站为空"
        })?;
        let memos = self.read_cards_on_current_screen()?;
        self.press_back()?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        Ok(memos)
    }

    fn search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_search_button")?;
        self.wait_for_node("benchmark_search_input", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_search_input")
        })?;
        self.surface = AndroidSurface::Search;
        let input_id = self.wait_for_edittext()?;
        self.set_element_text(&input_id, query, false)?;
        self.wait_for_node(
            &format!("search results for `{query}`"),
            WAIT_TIMEOUT,
            &|n| {
                n.text.contains("No results found")
                    || (n.resource_id.contains("benchmark_memo_card_")
                        && n.memo_text().contains(query))
            },
        )?;
        self.read_cards_on_current_screen()
    }

    fn fuzzy_search_memos(&mut self, query: &str) -> Result<Vec<ObservedMemo>> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_search_button")?;
        self.wait_for_node("benchmark_search_input", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_search_input")
        })?;
        self.surface = AndroidSurface::Search;
        self.tap_anchor("benchmark_search_input")?;
        self.tap_stable("fuzzy search", None, &|node| {
            resource_id_matches(node, "benchmark_search_mode_toggle")
        })?;
        let input_id = self.wait_for_edittext()?;
        self.set_element_text(&input_id, query, false)?;
        let ready = format!(
            "benchmark_search_fuzzy_ready_{}",
            query.trim().encode_utf16().count()
        );
        self.wait_for_node(
            &format!("fuzzy search results for `{query}`"),
            WAIT_TIMEOUT,
            &|n| resource_id_matches(n, &ready) || n.label_is("No results found"),
        )?;
        self.read_cards_on_current_screen()
    }

    fn visit_surface_and_return(&mut self, surface: &str) -> Result<()> {
        let (drawer_anchor, root_anchor) = match surface {
            "daily_review" => (
                "benchmark_drawer_daily_review",
                "benchmark_daily_review_root",
            ),
            "gallery" => ("benchmark_drawer_gallery", "benchmark_gallery_root"),
            "trash" => ("benchmark_drawer_trash", "benchmark_trash_root"),
            "settings" => return self.visit_settings_and_return(),
            other => bail!("unknown Android drawer surface `{other}`"),
        };
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_drawer_button")?;
        self.tap_anchor(drawer_anchor)?;
        self.wait_for_node(root_anchor, WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, root_anchor)
        })?;
        self.return_to_main_feed_via_back()?;
        self.surface = AndroidSurface::MainFeed;
        Ok(())
    }

    fn clear_search(&mut self) -> Result<()> {
        if self.surface == AndroidSurface::Search {
            self.tap_anchor("benchmark_search_clear")?;
            self.return_to_main_feed_via_back()?;
            self.surface = AndroidSurface::MainFeed;
        }
        Ok(())
    }

    fn filter_by_tag(&mut self, tag: &str) -> Result<Vec<ObservedMemo>> {
        self.ensure_main_feed()?;
        let normalized = sanitize_anchor_token(tag.trim_start_matches('#'));
        let anchor = format!("benchmark_drawer_tag_{normalized}");
        self.tap_anchor("benchmark_main_drawer_button")?;
        self.tap_anchor(&anchor)?;
        self.wait_for_node("benchmark_tag_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_tag_root")
        })?;
        self.surface = AndroidSurface::TagFilter;
        self.wait_for_node("tag filtered cards", WAIT_TIMEOUT, &|n| {
            n.resource_id.contains("benchmark_memo_card_")
        })?;
        self.read_cards_on_current_screen()
    }

    fn clear_tag_filter(&mut self) -> Result<()> {
        if self.surface == AndroidSurface::TagFilter {
            self.return_to_main_feed_via_back()?;
            self.surface = AndroidSurface::MainFeed;
        }
        Ok(())
    }

    fn restore_previous_revision(&mut self, snippet: &str) -> Result<()> {
        self.ensure_main_feed()?;
        self.open_memo_menu_for(snippet)?;
        self.tap_anchor("benchmark_memo_action_history")?;
        self.wait_for_node("benchmark_version_history_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_version_history_root")
        })?;
        let restore_btn =
            self.wait_for_node("benchmark_version_history_restore_*", WAIT_TIMEOUT, &|n| {
                n.resource_id.contains("benchmark_version_history_restore_")
            })?;
        self.tap_center(&restore_btn)?;
        self.wait_until_gone("benchmark_version_history_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_version_history_root")
        })?;
        Ok(())
    }

    fn visit_settings_and_return(&mut self) -> Result<()> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_drawer_button")?;
        self.tap_anchor("benchmark_drawer_settings")?;
        self.wait_for_node("benchmark_settings_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_settings_root")
        })?;
        self.tap_anchor("benchmark_settings_back_button")?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        self.surface = AndroidSurface::MainFeed;
        Ok(())
    }

    fn statistics_active_memo_count(&mut self) -> Result<usize> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_drawer_button")?;
        self.tap_anchor("benchmark_drawer_statistics")?;
        self.wait_for_node("benchmark_statistics_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_statistics_root")
        })?;
        let stats_node = self.wait_for_node("statistics total memos card", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_statistics_root")
                && parse_android_stats_memo_count(n).is_some()
        })?;
        let count = parse_android_stats_memo_count(&stats_node)
            .context("could not parse total memos count from Android statistics screen")?;
        self.return_to_main_feed_via_back()?;
        self.surface = AndroidSurface::MainFeed;
        Ok(count)
    }

    fn open_search_and_leave_with_back(
        &mut self,
        query: &str,
        use_toolbar_back: bool,
    ) -> Result<()> {
        self.ensure_main_feed()?;
        self.tap_anchor("benchmark_main_search_button")?;
        self.wait_for_node("benchmark_search_input", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_search_input")
        })?;
        self.surface = AndroidSurface::Search;
        let input_id = self.wait_for_edittext()?;
        self.set_element_text(&input_id, query, false)?;
        if use_toolbar_back {
            let search_node = self.wait_for_node("benchmark_search_input", WAIT_TIMEOUT, &|n| {
                resource_id_matches(n, "benchmark_search_input")
            })?;
            let mut back_nodes = Vec::new();
            search_node.find_all(
                &|n| {
                    n.content_desc.eq_ignore_ascii_case("Back")
                        || n.text.eq_ignore_ascii_case("Back")
                        || n.content_desc == "返回"
                },
                &mut back_nodes,
            );
            if let Some(back_btn) = back_nodes.first() {
                self.tap_center(back_btn)?;
            } else {
                self.tap_text("Back")?;
            }
            self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
                resource_id_matches(n, "benchmark_main_root")
            })?;
        } else {
            self.return_to_main_feed_via_back()?;
        }
        self.wait_until_gone("benchmark_search_input", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_search_input")
        })?;
        self.surface = AndroidSurface::MainFeed;
        Ok(())
    }

    fn list_tasks(&mut self) -> Result<Vec<ObservedTask>> {
        let root = self.ensure_main_feed()?;
        let mut rows = Vec::new();
        root.find_all(&|node| resource_id_matches(node, TASK_ROW), &mut rows);
        rows.into_iter()
            .map(|row| {
                Ok(ObservedTask {
                    text: row.task_label(),
                    done: row.task_checkbox()?.1,
                })
            })
            .collect()
    }

    fn toggle_task(&mut self, task_text: &str) -> Result<()> {
        let root = self.ensure_main_feed()?;
        let matches = |node: &XmlNode| {
            resource_id_matches(node, TASK_ROW) && node.task_label().contains(task_text)
        };
        let mut rows = Vec::new();
        root.find_all(&matches, &mut rows);
        let [row] = rows.as_slice() else {
            bail!(
                "expected one task matching `{task_text}`, found {}",
                rows.len()
            );
        };
        let (checkbox, checked) = row.task_checkbox()?;
        ensure!(
            checkbox.clickable && checkbox.enabled,
            "task checkbox is not actionable"
        );
        let target_checked = !checked;
        self.tap_center(checkbox)?;
        self.wait_for_node(
            &format!("task `{task_text}` checked={target_checked}"),
            WAIT_TIMEOUT,
            &|node| {
                matches(node)
                    && node
                        .task_checkbox()
                        .is_ok_and(|(_, value)| value == target_checked)
            },
        )?;
        Ok(())
    }

    fn reopen(&mut self) -> Result<()> {
        adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "am", "force-stop", APP_PACKAGE],
        )?;
        thread::sleep(Duration::from_millis(300));
        adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "am", "start", "-W", "-n", APP_ACTIVITY],
        )?;
        self.wait_for_node("benchmark_main_root", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_main_root")
        })?;
        self.wait_for_node("authorized feed after restart", WAIT_TIMEOUT, &|n| {
            is_empty_feed(n) || n.resource_id.contains("benchmark_memo_card_")
        })?;
        self.surface = AndroidSurface::MainFeed;
        Ok(())
    }

    fn workspace_markdown_concat(&self) -> Result<String> {
        let shell_cmd = format!(
            "find /sdcard/Documents/{} -type f -name '*.md' ! -path '*/.trash/*' ! -path '*/.lomo/*' -exec cat {{}} \\;",
            self.workspace_folder
        );
        adb_checked(&self.adb, &self.serial, &["shell", &shell_cmd])
    }

    fn dump_diagnostics(&mut self, dir: &Path) -> Result<()> {
        let peer = self
            .exchange
            .as_mut()
            .map_or(Ok(()), |pair| pair.capture(dir));
        match (self.capture_device(dir), peer) {
            (Err(first), Err(second)) => {
                Err(first.context(format!("peer capture also failed: {second:#}")))
            }
            (first, Ok(())) => first,
            (Ok(()), other) => other,
        }
    }
}

impl AndroidDriver {
    fn detach_server(&mut self) -> Option<SharedUia2Server> {
        self.session.take().map(|session| SharedUia2Server {
            adb: self.adb.clone(),
            serial: self.serial.clone(),
            session,
            workspace_folder: self.workspace_folder.clone(),
            workspace_authorized: self.workspace_authorized,
        })
    }

    fn capture_device(&mut self, dir: &Path) -> Result<()> {
        // A failing step can leave an autosaved draft, a permission dialog, or an invalid mount.
        // The next scenario must start with an independent app state.
        self.workspace_authorized = false;
        let hierarchy = self.page_source().and_then(|xml| {
            std::fs::write(dir.join("hierarchy.xml"), xml).context("save Android hierarchy")
        });
        let capture = adb_cmd(&self.adb, &self.serial, &["exec-out", "screencap", "-p"])?;
        ensure!(
            capture.status.success(),
            "screencap on {} failed ({}): {}",
            self.serial,
            capture.status,
            String::from_utf8_lossy(&capture.stderr).trim()
        );
        ensure!(
            capture.stdout.starts_with(b"\x89PNG\r\n\x1a\n"),
            "screencap on {} returned no PNG",
            self.serial
        );
        std::fs::write(dir.join("screenshot.png"), capture.stdout)
            .context("save Android screenshot")?;
        let process = adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "dumpsys", "activity", "exit-info", APP_PACKAGE],
        )?;
        std::fs::write(dir.join("process-exits.txt"), process)
            .context("save Android exit information")?;
        hierarchy
    }
}

impl Drop for AndroidDriver {
    fn drop(&mut self) {
        if let Some(shared) = self.detach_server() {
            let displaced = match SHARED_SERVERS.lock() {
                Ok(mut guard) => guard.insert(self.serial.clone(), shared),
                Err(_) => Some(shared),
            };
            if let Some(other) = displaced
                && let Err(error) = other.shutdown()
            {
                use std::io::Write as _;
                let _logged = writeln!(
                    std::io::stderr(),
                    "Android driver cleanup failed: {error:#}"
                );
            }
        }
    }
}

fn resolve_adb_path() -> PathBuf {
    if let Some(explicit) = std::env::var_os("LOMO_BDD_ADB")
        && !explicit.is_empty()
    {
        return PathBuf::from(explicit);
    }
    PathBuf::from("adb")
}

fn resolve_android_serial(adb: &Path) -> Result<String> {
    if let Some(explicit) =
        std::env::var_os("LOMO_BDD_ANDROID_SERIAL").or_else(|| std::env::var_os("ANDROID_SERIAL"))
        && !explicit.is_empty()
    {
        return Ok(explicit.to_string_lossy().into_owned());
    }
    let output = Command::new(adb)
        .arg("devices")
        .output()
        .context("run `adb devices`")?;
    ensure!(output.status.success(), "`adb devices` failed");
    let text = String::from_utf8_lossy(&output.stdout);
    let serials: Vec<String> = text
        .lines()
        .skip(1)
        .filter_map(|line| {
            let mut parts = line.split_whitespace();
            let serial = parts.next()?;
            let state = parts.next()?;
            (state == "device").then(|| serial.to_owned())
        })
        .collect();
    match serials.as_slice() {
        [single] => Ok(single.clone()),
        [] => bail!("no attached Android device; start redroid or set LOMO_BDD_ANDROID_SERIAL"),
        _ => bail!(
            "multiple Android devices attached ({serials:?}); set ANDROID_SERIAL or LOMO_BDD_ANDROID_SERIAL"
        ),
    }
}

fn extract_element_id(body: &str) -> Result<String> {
    let parsed: Value = serde_json::from_str(body).context("parse WebDriver element JSON")?;
    let value = parsed
        .get("value")
        .with_context(|| format!("missing `value` in element response: {body}"))?;
    value
        .get("element-6066-11e4-a52e-4f735466cecf")
        .or_else(|| value.get("ELEMENT"))
        .and_then(Value::as_str)
        .map(str::to_owned)
        .with_context(|| format!("element ID missing in response: {body}"))
}

fn sanitize_anchor_token(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.to_lowercase().chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    out
}

fn parse_android_stats_memo_count(stats_root: &XmlNode) -> Option<usize> {
    let mut texts = Vec::new();
    stats_root.all_text(&mut texts, &|_| false);
    for window in texts.windows(2) {
        if let [first, second] = window {
            if matches!(second.as_str(), "Memos" | "备忘录")
                && let Ok(count) = first.replace(',', "").parse::<usize>()
            {
                return Some(count);
            }
            if matches!(first.as_str(), "Memos" | "备忘录")
                && let Ok(count) = second.replace(',', "").parse::<usize>()
            {
                return Some(count);
            }
        }
    }
    None
}

fn resource_id_matches(node: &XmlNode, anchor: &str) -> bool {
    node.resource_id == anchor || node.resource_id.ends_with(&format!("/{anchor}"))
}

fn is_empty_feed(node: &XmlNode) -> bool {
    matches!(node.text.as_str(), "No memos here yet" | "暂无备忘录")
}

fn parse_xml_hierarchy(xml: &str) -> Result<XmlNode> {
    fn read_node(element: Element) -> Result<XmlNode> {
        let mut node = XmlNode::default();
        let mut checkable = false;
        for (key, value) in element.attributes {
            let flag = || {
                value
                    .parse::<bool>()
                    .with_context(|| format!("invalid {key} value: {value}"))
            };
            match key.as_str() {
                "resource-id" => node.resource_id = value,
                "text" => node.text = value,
                "content-desc" => node.content_desc = value,
                "clickable" => node.clickable = flag()?,
                "enabled" => node.enabled = flag()?,
                "checkable" => checkable = flag()?,
                "checked" => node.checked = Some(flag()?),
                "scrollable" => node.scrollable = flag()?,
                "bounds" => {
                    node.bounds = Some(parse_bounds(&value).context("invalid node bounds")?);
                }
                _ => {}
            }
        }
        // UiAutomator also emits checked="false" on ordinary labels.
        if !checkable {
            node.checked = None;
        }
        node.children = element
            .children
            .into_iter()
            .map(read_node)
            .collect::<Result<_>>()?;
        Ok(node)
    }
    read_node(parse_hierarchy(xml)?)
}

fn parse_bounds(raw: &str) -> Option<(i32, i32, i32, i32)> {
    let trimmed = raw.strip_prefix('[')?.strip_suffix(']')?;
    let (left_top, right_bottom) = trimmed.split_once("][")?;
    let (x1, y1) = left_top.split_once(',')?;
    let (x2, y2) = right_bottom.split_once(',')?;
    let Ok(x1) = x1.parse() else { return None };
    let Ok(y1) = y1.parse() else { return None };
    let Ok(x2) = x2.parse() else { return None };
    let Ok(y2) = y2.parse() else { return None };
    Some((x1, y1, x2, y2))
}
