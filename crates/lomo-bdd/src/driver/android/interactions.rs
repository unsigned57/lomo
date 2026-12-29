//! Android-specific draft controls, user-visible labels, and gestures.

use anyhow::{Context, Result, bail, ensure};
use serde_json::json;

use super::{
    AndroidDriver, AndroidSurface, MobileInteraction, WAIT_TIMEOUT, XmlNode, resource_id_matches,
};

const EDITOR: &str = "benchmark_input_editor";

impl AndroidDriver {
    pub(super) fn interact(&mut self, action: MobileInteraction<'_>) -> Result<()> {
        use MobileInteraction as Action;
        match action {
            Action::StartDraft(text) => self.start_draft(text).map(drop),
            Action::ChangeDraft(text) => self.replace_draft(text),
            Action::EnterAfterLine(line) => self.enter_after_line(line),
            Action::TypeAtCursor(text) => self.type_at_cursor(text),
            Action::TapMemoText(snippet) => {
                let card = self.wait_for_node(snippet, WAIT_TIMEOUT, &|n| {
                    n.resource_id.contains("benchmark_memo_card_")
                        && n.memo_text().contains(snippet)
                })?;
                let text = card
                    .first(&|n| n.text.contains(snippet))
                    .context("memo body has no visible text")?;
                self.tap_center(text)
            }
            Action::CheckDraft(expected) => {
                self.wait_for_node("exact draft text", WAIT_TIMEOUT, &|n| {
                    resource_id_matches(n, EDITOR) && n.text == expected
                })?;
                Ok(())
            }
            Action::Quote(snippet) => {
                self.open_memo_menu_for(snippet)?;
                self.tap_text("Quote")?;
                self.wait_for_editor()
            }
            Action::Choose(control) => self.choose(control),
            Action::Nearby(action) => self.nearby(action),
            Action::ScrollTo(label) => self.scroll_to(label).map(|_| ()),
            Action::Visible(label) => {
                self.wait_for_node(label, WAIT_TIMEOUT, &|n| n.shows(label))?;
                Ok(())
            }
            Action::Hidden(label) => self.wait_until_gone(label, WAIT_TIMEOUT, &|n| n.shows(label)),
            Action::ExerciseDrawer => self.exercise_drawer(),
            Action::HoldPreview => {
                let (x, y) = self
                    .scroll_to("Gesture preview")?
                    .center()
                    .context("preview has no bounds")?;
                self.long_press_xy(x, y)
            }
            Action::SwipeBall(direction) => self.swipe_ball(direction),
            Action::PhotoStorage(mode) => self.photo_storage(mode),
            Action::SharedMediaFolder => self.shared_media_folder(),
            Action::SelectMediaFolder(kind, folder) => self.select_media_folder(kind, folder),
            Action::Attach(media) => self.attach_fixture(media),
            Action::OneCard(text) => {
                let cards = self.read_cards_on_current_screen()?;
                ensure!(
                    cards
                        .iter()
                        .filter(|card| card.content.contains(text))
                        .count()
                        == 1,
                    "expected exactly one card with {text}, found {cards:?}"
                );
                Ok(())
            }
            Action::SwipeImage(direction) => self.swipe_image(direction),
            Action::TestLocation { north, east } => self.accept_location(north, east),
            Action::PauseVideo => self.play_and_pause(),
            Action::CheckVideoPosition => self.check_video_position(),
            Action::Back => self.press_back(),
            Action::ReturnToFeed => {
                self.return_to_main_feed_via_back()?;
                self.surface = AndroidSurface::MainFeed;
                Ok(())
            }
        }
    }

    fn wait_for_editor(&self) -> Result<()> {
        self.wait_for_node(EDITOR, WAIT_TIMEOUT, &|n| resource_id_matches(n, EDITOR))?;
        Ok(())
    }

    pub(super) fn start_draft(&mut self, content: &str) -> Result<Vec<String>> {
        let feed = self.ensure_main_feed()?;
        let mut cards = Vec::new();
        feed.find_all(
            &|n| n.resource_id.contains("benchmark_memo_card_"),
            &mut cards,
        );
        let previous = cards.into_iter().map(|n| n.resource_id.clone()).collect();
        self.tap_anchor("benchmark_main_create_fab")?;
        self.wait_for_editor()?;
        self.tap_anchor(EDITOR)?;
        if !content.is_empty() {
            self.replace_draft(content)?;
        }
        Ok(previous)
    }

    pub(super) fn replace_draft(&self, content: &str) -> Result<()> {
        self.wait_for_editor()?;
        let id = self.find_wd_element_by_anchor(EDITOR)?;
        self.set_element_text(&id, content, true)
    }

    pub(super) fn submit_draft(&self) -> Result<()> {
        self.tap_anchor("benchmark_input_submit")?;
        self.wait_until_gone(EDITOR, WAIT_TIMEOUT, &|n| resource_id_matches(n, EDITOR))?;
        self.wait_for_node("committed memo", WAIT_TIMEOUT, &|n| {
            n.resource_id.contains("benchmark_memo_card_")
        })?;
        Ok(())
    }

    fn enter_after_line(&self, line: usize) -> Result<()> {
        let editor =
            self.wait_for_node(EDITOR, WAIT_TIMEOUT, &|n| resource_id_matches(n, EDITOR))?;
        let lines = editor.text.split('\n').count();
        ensure!(
            (1..=lines).contains(&line),
            "draft line {line} outside 1..={lines}"
        );
        // W3C Up/Down, End and Enter navigate the visible draft. Only the app edits the text.
        let keys: String = std::iter::repeat_n('\u{e013}', lines - 1)
            .chain(std::iter::repeat_n('\u{e015}', line - 1))
            .chain(['\u{e010}', '\u{e007}'])
            .collect();
        self.type_at_cursor(&keys)
    }

    fn type_at_cursor(&self, text: &str) -> Result<()> {
        self.wait_for_edittext()?;
        let events = text
            .chars()
            .flat_map(|ch| {
                [
                    json!({"type": "keyDown", "value": ch}),
                    json!({"type": "keyUp", "value": ch}),
                ]
            })
            .collect::<Vec<_>>();
        let payload = json!({"actions": [{"type": "key", "id": "editor", "actions": events}]});
        let (status, response) = self.session()?.request("POST", "/actions", Some(payload))?;
        ensure!(
            status == 200,
            "typing at the cursor failed ({status}): {response}"
        );
        Ok(())
    }

    pub(super) fn choose(&mut self, control: &str) -> Result<()> {
        match control {
            // The label can be an enabled child of a disabled button. Act only on
            // the settled clickable node, especially during editor history updates.
            "Undo" | "Redo" | "Reminder badge" | "Backfill badge" => {
                self.tap_stable(control, None, &|n| {
                    n.clickable
                        && n.enabled
                        && n.first(&|child| child.matches_control(control)).is_some()
                })
            }
            "Expand editor" => self.tap_anchor("benchmark_input_editor_expand"),
            "Collapse editor" => self.tap_text("Collapse"),
            "Save draft" => self.submit_draft(),
            "image" => self.open_image(),
            "Add reminder" => {
                self.editor_tool(control)?;
                let node = self.wait_for_node(
                    "notification permission or reminder picker",
                    WAIT_TIMEOUT,
                    &|n| {
                        n.label_is("Next")
                            || n.resource_id
                                .ends_with("permissioncontroller:id/permission_allow_button")
                    },
                )?;
                if !node.label_is("Next") {
                    self.tap_permission("permission_allow_button")?;
                    self.wait_for_node("reminder picker", WAIT_TIMEOUT, &|n| n.label_is("Next"))?;
                }
                Ok(())
            }
            "Decline location access" => self.tap_permission("permission_deny_button"),
            "Insert coordinates" => {
                self.workspace_authorized = false;
                self.editor_tool(control)
            }
            "Backfill Memo" | "Underline" => self.editor_tool(control),
            "Settings" | "Daily review" => {
                self.ensure_main_feed()?;
                // These preferences are deliberately persistent. Do not lend the installation
                // to another scenario after a journey that can change them.
                self.workspace_authorized = false;
                let (button, root) = if control == "Settings" {
                    ("benchmark_drawer_settings", "benchmark_settings_root")
                } else {
                    (
                        "benchmark_drawer_daily_review",
                        "benchmark_daily_review_root",
                    )
                };
                if self
                    .hierarchy()?
                    .first(&|n| resource_id_matches(n, button))
                    .is_none()
                {
                    self.tap_anchor("benchmark_main_drawer_button")?;
                }
                self.tap_anchor(button)?;
                self.wait_for_node(control, WAIT_TIMEOUT, &|n| resource_id_matches(n, root))?;
                Ok(())
            }
            "Theme Mode"
            | "Color palette"
            | "About Lomo"
            | "Sync and backup"
            | "Sync center"
            | "Collapse"
            | "Interaction and security"
            | "Quick ball"
            | "Reset gestures"
            | "Swipe up"
            | "No action"
            | "Gesture preview" => {
                let node = self.scroll_to(control)?;
                self.tap_stable(control, node.bounds, &|n| n.matches_control(control))?;
                let destination = match control {
                    "Interaction and security" => "benchmark_settings_quick_ball",
                    "Quick ball" => "benchmark_quick_ball_root",
                    "Reset gestures" => "benchmark_quick_ball_reset_dialog",
                    _ => return Ok(()),
                };
                self.wait_for_node(destination, WAIT_TIMEOUT, &|n| {
                    resource_id_matches(n, destination)
                })?;
                Ok(())
            }
            "Completely random" | "Review past" => {
                let button =
                    self.wait_for_node(control, WAIT_TIMEOUT, &|n| n.text.starts_with(control))?;
                self.tap_center(&button)
            }
            other => control_anchor(other)
                .map_or_else(|| self.tap_text(other), |anchor| self.tap_anchor(anchor)),
        }
    }

    fn tap_permission(&self, id: &str) -> Result<()> {
        self.tap_stable(id, None, &|n| resource_id_matches(n, id))
    }

    // A closing keyboard or a settling scroll can move the target after the first snapshot.
    pub(super) fn tap_stable(
        &self,
        id: &str,
        mut previous: Option<(i32, i32, i32, i32)>,
        matches: &dyn Fn(&XmlNode) -> bool,
    ) -> Result<()> {
        use std::time::{Duration, Instant};
        let deadline = Instant::now() + WAIT_TIMEOUT;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            ensure!(!remaining.is_zero(), "control did not settle: {id}");
            let node = self.wait_for_node(id, remaining, matches)?;
            if node.bounds.is_some() && previous == node.bounds {
                return self.tap_center(&node);
            }
            previous = node.bounds;
            std::thread::sleep(Duration::from_millis(250));
        }
    }

    fn accept_location(&self, north: f64, east: f64) -> Result<()> {
        use lomo_webdriver::adb_checked;
        ensure!(
            (0.0..=90.0).contains(&north) && (0.0..=180.0).contains(&east),
            "test coordinates outside the northeast quadrant"
        );
        let hardware = adb_checked(
            &self.adb,
            &self.serial,
            &["shell", "getprop", "ro.hardware"],
        )?;
        ensure!(
            matches!(hardware.trim(), "ranchu" | "goldfish"),
            "location fixtures require an Android emulator"
        );
        // Only a dedicated emulator can run this scenario. Reset its stale last-known
        // fix before granting permission. A live GPS fix may take several seconds.
        let reset = r#"
            set -e
            if [ "$(cmd location is-location-enabled)" != true ]; then
                echo "Enable location on the test emulator before running @emulator_gps" >&2
                exit 1
            fi
            trap 'cmd location set-location-enabled true' EXIT
            cmd location set-location-enabled false
            test "$(cmd location is-location-enabled)" = false
            cmd location set-location-enabled true
            test "$(cmd location is-location-enabled)" = true
            trap - EXIT
        "#;
        adb_checked(&self.adb, &self.serial, &["shell", reset])?;
        let response = adb_checked(
            &self.adb,
            &self.serial,
            &["emu", "geo", "fix", &east.to_string(), &north.to_string()],
        )?;
        ensure!(
            response.trim() == "OK",
            "emulator rejected the location: {response}"
        );
        self.tap_permission("permission_allow_one_time_button")?;
        self.wait_until_gone("location prompt", WAIT_TIMEOUT, &|node| {
            resource_id_matches(node, "permission_allow_one_time_button")
        })
    }

    fn exercise_drawer(&self) -> Result<()> {
        for _ in 0..2 {
            let settings = |n: &XmlNode| resource_id_matches(n, "benchmark_drawer_settings");
            let collapsed = |n: &XmlNode| n.label_is("Collapse sidebar");
            if self.hierarchy()?.first(&settings).is_none() {
                self.tap_anchor("benchmark_main_drawer_button")?;
            }
            self.wait_for_node("drawer settings", WAIT_TIMEOUT, &settings)?;
            let opened = self.hierarchy()?;
            if let Some(button) = opened.first(&collapsed) {
                ensure!(
                    opened.first(&|n| n.shows("Create memo")).is_some(),
                    "docked sidebar obscured the compose button"
                );
                self.tap_center(button)?;
                self.wait_until_gone("docked sidebar", WAIT_TIMEOUT, &collapsed)?;
            } else {
                self.press_back()?;
            }
            self.wait_until_gone("drawer settings", WAIT_TIMEOUT, &settings)?;
            self.wait_for_node("create action", WAIT_TIMEOUT, &|n| n.shows("Create memo"))?;
        }
        Ok(())
    }

    fn swipe_ball(&self, direction: &str) -> Result<()> {
        let ball = self.wait_for_node("quick ball", WAIT_TIMEOUT, &|n| n.shows("Create memo"))?;
        let (x, y) = ball.center().context("quick ball has no center")?;
        let (left, _, right, _) = ball.bounds.context("quick ball has no bounds")?;
        let distance = right - left;
        let end = match direction {
            "left" => (x - distance, y),
            "up" => (x, y - distance),
            "down" => (x, y + distance),
            _ => bail!("unknown gesture direction {direction}"),
        };
        self.touch((x, y), end, 250)
    }

    fn editor_tool(&self, label: &str) -> Result<()> {
        let root = self.hierarchy()?;
        if let Some(button) = root.first(&|n| n.label_is(label)) {
            return self.tap_center(button);
        }
        let editor_bottom = root
            .first(&|n| resource_id_matches(n, EDITOR))
            .and_then(|node| node.bounds)
            .context("draft editor has no bounds")?
            .3;
        if let Some(expand) = root
            .first(&|n| n.label_is("Expand") && n.center().is_some_and(|(_, y)| y >= editor_bottom))
        {
            self.tap_center(expand)?;
        }
        for _ in 0..4 {
            let root = self.hierarchy()?;
            if let Some(button) = root.first(&|n| n.label_is(label)) {
                return self.tap_center(button);
            }
            let (left, top, right, bottom) = root
                .scroller(true)
                .context("expanded editor has no visible horizontal toolbar")?;
            let y = i32::midpoint(top, bottom);
            let inset = (right - left) / 5;
            self.touch((right - inset, y), (left + inset, y), 300)?;
        }
        bail!("editor tool {label} was not offered")
    }

    pub(super) fn scroll_to(&self, label: &str) -> Result<XmlNode> {
        for forward in [true, false] {
            let mut last = String::new();
            for _ in 0..9 {
                let root = self.hierarchy()?;
                if let Some(node) = root.first(&|n| n.matches_control(label)) {
                    return Ok(node.clone());
                }
                let page = root.combined_text();
                if page == last {
                    break;
                }
                last = page;
                let Some((left, top, right, bottom)) = root.scroller(false) else {
                    break;
                };
                let x = i32::midpoint(left, right);
                let inset = (bottom - top) / 4;
                let lower = (x, bottom - inset);
                let upper = (x, top + inset);
                let (start, end) = if forward {
                    (lower, upper)
                } else {
                    (upper, lower)
                };
                self.touch(start, end, 420)?;
            }
        }
        bail!("could not reach {label} on this screen")
    }
}

impl XmlNode {
    pub(super) fn first(&self, predicate: &dyn Fn(&Self) -> bool) -> Option<&Self> {
        if predicate(self) {
            return Some(self);
        }
        self.children.iter().find_map(|node| node.first(predicate))
    }

    pub(super) fn label_is(&self, label: &str) -> bool {
        self.text.eq_ignore_ascii_case(label) || self.content_desc.eq_ignore_ascii_case(label)
    }

    fn shows(&self, label: &str) -> bool {
        if label == "image" {
            return self.label_is(label);
        }
        if label == "Sync center" {
            return resource_id_matches(self, "sync_center_root");
        }
        if let Some(anchor) = control_anchor(label) {
            return resource_id_matches(self, anchor);
        }
        self.text.contains(label) || self.content_desc.contains(label)
    }

    fn matches_control(&self, label: &str) -> bool {
        if let Some(anchor) = control_anchor(label) {
            return resource_id_matches(self, anchor);
        }
        self.label_is(label)
    }

    fn scroller(&self, horizontal: bool) -> Option<(i32, i32, i32, i32)> {
        let mut candidates = Vec::new();
        self.find_all(&|n| n.scrollable, &mut candidates);
        candidates
            .into_iter()
            .filter_map(|node| node.bounds)
            .filter(|&(x1, y1, x2, y2)| !horizontal || x2 - x1 > y2 - y1)
            .max_by_key(|&(x1, y1, x2, y2)| (x2 - x1) * (y2 - y1))
    }
}

fn control_anchor(label: &str) -> Option<&'static str> {
    match label {
        "Create memo" => Some("benchmark_main_create_fab"),
        "List filters" => Some("benchmark_main_filter_button"),
        "Filters" => Some("benchmark_filter_sheet_root"),
        "Interaction and security" => Some("benchmark_settings_interaction_security"),
        "Quick ball" => Some("benchmark_settings_quick_ball"),
        "Reset gestures" => Some("benchmark_quick_ball_reset"),
        "Confirm reset" => Some("benchmark_quick_ball_reset_confirm"),
        "Gesture preview" => Some("benchmark_quick_ball_preview"),
        "Draft editor" => Some(EDITOR),
        "Search page" => Some("benchmark_search_root"),
        "Search field" => Some("benchmark_search_input"),
        "Clear query" => Some("benchmark_search_clear"),
        "Image viewer" => Some("benchmark_gallery_reel_root"),
        "Filtered tag" => Some("benchmark_tag_root"),
        "Backfill badge" => Some("benchmark_input_backfill_badge"),
        "Reminder badge" => Some("benchmark_input_reminder_badge"),
        "Reference search" => Some("benchmark_reference_search"),
        "Reference results" => Some("benchmark_reference_results"),
        "Sync and backup" => Some("benchmark_settings_sync_backup"),
        "Sync center" => Some("benchmark_settings_sync_center"),
        _ => None,
    }
}
