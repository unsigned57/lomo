//! Drive Android's directory and media pickers with per-scenario test files.

use std::{
    path::Path,
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail, ensure};
use lomo_webdriver::adb_checked;

use super::{AndroidDriver, WAIT_TIMEOUT, XmlNode, resource_id_matches};

impl AndroidDriver {
    // DocumentsUI restores its previous location, which may be an unrelated workspace.
    // Grant only the unique directory that this process provisioned in Documents.
    pub(super) fn open_test_directory(&self) -> Result<()> {
        self.wait_for_node("directory picker", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "option_menu_create_dir")
        })?;
        let breadcrumb = |n: &XmlNode| resource_id_matches(n, "breadcrumb_text");
        let folder = &self.workspace_folder;
        for _ in 0..12 {
            let root = self.hierarchy()?;
            let mut trail = Vec::new();
            root.find_all(&breadcrumb, &mut trail);
            if trail.last().is_some_and(|node| node.label_is(folder)) {
                return Ok(());
            }
            if let Some(target) = root.first(&|n| n.label_is(folder)) {
                self.tap_center(target)?;
                self.wait_for_node("test directory breadcrumb", WAIT_TIMEOUT, &|n| {
                    breadcrumb(n) && n.label_is(folder)
                })?;
                continue;
            }
            if trail.last().is_some_and(|node| node.label_is("Documents")) {
                self.tap_center(&self.scroll_to(folder)?)?;
            } else if let Some(documents) = root.first(&|node| node.label_is("Documents")) {
                self.tap_center(documents)?;
            } else if let Some(parent) = trail.iter().rev().nth(1) {
                self.tap_center(parent)?;
            } else {
                self.tap_center(&self.scroll_to("Documents")?)?;
            }
        }
        bail!("picker did not reach the isolated Documents/{folder} directory")
    }

    pub(super) fn confirm_directory(&self, expected: &str) -> Result<()> {
        self.wait_for_node("target directory breadcrumb", WAIT_TIMEOUT, &|node| {
            resource_id_matches(node, "breadcrumb_text") && node.label_is(expected)
        })?;
        self.tap_stable("USE THIS FOLDER", None, &|node| {
            node.label_is("USE THIS FOLDER")
        })?;
        self.tap_stable("directory access confirmation", None, &|node| {
            node.label_is("Allow")
        })
    }

    pub(super) fn photo_storage(&mut self, mode: &str) -> Result<()> {
        self.choose("Settings")?;
        match mode {
            "Yearly folders" => {
                self.choose("Storage mode")?;
                self.choose(mode)?;
                self.choose("Apply")?;
            }
            "Custom folders" => self.grant_media_directory("pictures", Some("photos"))?,
            other => bail!("unknown photo storage mode {other}"),
        }
        self.return_to_main_feed_via_back()
    }

    pub(super) fn shared_media_folder(&mut self) -> Result<()> {
        self.choose("Settings")?;
        self.grant_media_directory("pictures", None)?;
        self.grant_media_directory("recordings", None)?;
        self.return_to_main_feed_via_back()
    }

    pub(super) fn select_media_folder(&mut self, kind: &str, folder: &str) -> Result<()> {
        if self
            .hierarchy()?
            .first(&|n| resource_id_matches(n, "benchmark_settings_root"))
            .is_none()
        {
            self.choose("Settings")?;
        }
        self.grant_media_directory(kind, Some(folder))
    }

    fn grant_media_directory(&self, kind: &str, folder: Option<&str>) -> Result<()> {
        let anchor = match kind {
            "pictures" => "benchmark_settings_image_directory",
            "recordings" => "benchmark_settings_audio_directory",
            other => bail!("unknown media directory {other}"),
        };
        self.tap_anchor(anchor)?;
        self.open_test_directory()?;
        if let Some(name) = folder {
            ensure!(
                !name.is_empty()
                    && name
                        .chars()
                        .all(|ch| ch.is_ascii_alphanumeric() || ch == '-'),
                "expected an isolated test folder name"
            );
            self.tap_anchor("option_menu_create_dir")?;
            let field = self.wait_for_edittext()?;
            self.set_element_text(&field, name, true)?;
            self.tap_text("OK")?;
        }
        let expected = folder.unwrap_or(&self.workspace_folder);
        self.confirm_directory(expected)?;
        self.wait_for_node("granted media directory", WAIT_TIMEOUT, &|node| {
            resource_id_matches(node, anchor) && node.combined_text().contains(expected)
        })?;
        Ok(())
    }

    pub(super) fn attach_fixture(&mut self, media: &str) -> Result<()> {
        let (files, description, marker): (&[&str], &str, &str) = match media {
            "one photo" => (&["image-1.png"], "Photo taken on", "![image]("),
            "two photos" => (
                &["image-1.png", "image-2.png"],
                "Photo taken on",
                "![image](",
            ),
            "one video" => (&["progress.mp4"], "Video taken on", "![video]("),
            _ => bail!("unknown attachment fixture {media}"),
        };
        self.workspace_authorized = false;
        self.publish_fixture_album(files)?;
        self.tap_text("Add photos or videos")?;
        // Generic "Photo taken on" labels cannot distinguish two sources. Scope the
        // selection to this run's unique folder before resolving any positions.
        // Android's updatable photo picker calls the same tab Albums or Collections.
        self.tap_stable("Albums or Collections", None, &|node| {
            node.label_is("Albums") || node.label_is("Collections")
        })?;
        let local = self.wait_for_node("local albums", WAIT_TIMEOUT, &|node| {
            node.label_is("Downloads") || node.label_is("From this device")
        })?;
        self.tap_center(&local)?;
        if local.label_is("From this device") {
            self.tap_stable("test album", None, &|node| {
                node.label_is(&self.workspace_folder) || node.label_is("Downloads")
            })?;
        }
        let is_fixture = |n: &XmlNode| n.content_desc.starts_with(description);
        self.wait_for_node("fixture album", WAIT_TIMEOUT, &is_fixture)?;
        for index in 0..files.len() {
            let root = self.hierarchy()?;
            let mut candidates = Vec::new();
            root.find_all(&is_fixture, &mut candidates);
            ensure!(
                candidates.len() == files.len(),
                "incorrect item count in the isolated fixture album"
            );
            self.tap_center(
                candidates
                    .get(index)
                    .context("fixture item not in picker")?,
            )?;
        }
        // Some versions put the count on the confirmation button. Others expose it separately.
        let add = format!("Add ({})", files.len());
        let confirm = self.wait_for_node("confirm selected media", WAIT_TIMEOUT, &|node| {
            node.label_is(&add) || node.label_is("Done")
        })?;
        if confirm.label_is("Done") {
            let count = format!("{} photos or videos selected", files.len());
            self.wait_for_node(&count, WAIT_TIMEOUT, &|node| node.label_is(&count))?;
        }
        self.tap_center(&confirm)?;
        self.wait_for_node("saved attachments in draft", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_input_editor")
                && n.text.matches(marker).count() == files.len()
        })?;
        Ok(())
    }

    fn publish_fixture_album(&self, files: &[&str]) -> Result<()> {
        let devices = format!("/sdcard/Download/{}", self.workspace_folder);
        adb_checked(&self.adb, &self.serial, &["shell", "mkdir", &devices])?;
        let base = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../fixtures/android");
        for filename in files {
            let source = base.join(filename);
            let destination = format!("{devices}/{filename}");
            adb_checked(
                &self.adb,
                &self.serial,
                &[
                    "push",
                    source.to_str().context("non-UTF-8 fixture path")?,
                    &destination,
                ],
            )?;
            adb_checked(
                &self.adb,
                &self.serial,
                &[
                    "shell",
                    "am",
                    "broadcast",
                    "-a",
                    "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                    "-d",
                    &format!("file://{destination}"),
                ],
            )?;
        }
        let deadline = Instant::now() + WAIT_TIMEOUT;
        loop {
            let query = format!(
                "content query --uri content://media/external/file --projection _id --where \"relative_path='Download/{}/' AND media_type IN (1,3)\"",
                self.workspace_folder
            );
            let inventory = adb_checked(&self.adb, &self.serial, &["shell", &query])?;
            if inventory
                .lines()
                .filter(|line| line.starts_with("Row:"))
                .count()
                == files.len()
            {
                let album = adb_checked(
                    &self.adb,
                    &self.serial,
                    &[
                        "shell",
                        "content query --uri content://media/external/file --projection _id --where \"relative_path LIKE 'Download/%' AND media_type IN (1,3) AND is_trashed=0 AND is_pending=0\"",
                    ],
                )?;
                ensure!(
                    album
                        .lines()
                        .filter(|line| line.starts_with("Row:"))
                        .count()
                        == files.len(),
                    "Downloads must contain only the isolated test images or videos"
                );
                return Ok(());
            }
            ensure!(
                Instant::now() < deadline,
                "media scanner did not publish the fixture album: {inventory}"
            );
            thread::sleep(Duration::from_millis(150));
        }
    }

    pub(super) fn open_image(&self) -> Result<()> {
        self.tap_text("image")?;
        self.wait_for_node("image viewer", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_gallery_reel_root")
        })?;
        if let Some(hint) = self.hierarchy()?.first(&|n| n.label_is("Got it")) {
            self.tap_center(hint)?;
        }
        Ok(())
    }

    pub(super) fn swipe_image(&self, direction: &str) -> Result<()> {
        let viewer = self.wait_for_node("gallery reel", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_gallery_reel_root")
        })?;
        let (left, top, right, bottom) =
            viewer.bounds.context("image viewer bounds unavailable")?;
        let inset = (right - left) / 6;
        let y = i32::midpoint(top, bottom);
        let start = (left + inset, y);
        let end = (right - inset, y);
        match direction {
            "left" => self.touch(end, start, 450),
            "right" => self.touch(start, end, 450),
            _ => bail!("unknown image swipe {direction}"),
        }
    }

    pub(super) fn play_and_pause(&mut self) -> Result<()> {
        self.tap_text("Play video")?;
        self.wait_for_node("video playback advances", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_video_elapsed")
                && n.text.starts_with("0:")
                && n.text != "0:00"
        })?;
        self.tap_text("Pause video")?;
        self.wait_for_node("paused player", WAIT_TIMEOUT, &|n| n.label_is("Play video"))?;
        let position = self.wait_for_node("paused position", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_video_elapsed")
        })?;
        self.paused_position = Some(position.text);
        Ok(())
    }

    pub(super) fn check_video_position(&self) -> Result<()> {
        let position = self
            .paused_position
            .as_ref()
            .context("no paused video position")?;
        self.wait_for_node("preserved paused position", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, "benchmark_video_elapsed") && n.text == *position
        })?;
        self.wait_for_node("play control", WAIT_TIMEOUT, &|n| n.label_is("Play video"))?;
        self.wait_until_gone("active playback", WAIT_TIMEOUT, &|n| {
            n.label_is("Pause video")
        })
    }
}
