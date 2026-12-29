//! Checks the two visible ends of a nearby transfer and the resulting files in each granted tree.

use std::{path::Path, time::Duration};

use anyhow::{Context, Result, ensure};
use lomo_webdriver::{adb_checked, verify_device_pair};
use sha2::{Digest, Sha256};

use super::{AndroidDriver, WAIT_TIMEOUT, XmlNode, resource_id_matches};
use crate::driver::{NearbyExchange, SystemDriver};

const DISCOVERY_WAIT: Duration = Duration::from_secs(35);
const PEER: &str = "benchmark_lan_peer_name";
const PAIR: &str = "benchmark_lan_pairing_root";
const CODE: &str = "benchmark_lan_pairing_code";
const BATCH: &str = "benchmark_lan_batch_root";
const APPROVE: &str = "benchmark_lan_batch_approve";
const REJECT: &str = "benchmark_lan_batch_reject";
const SUCCESS: &str = "benchmark_lan_transfer_success";
const REJECTED: &str = "benchmark_lan_transfer_error";

#[derive(Debug)]
pub(super) struct Exchange {
    peer: AndroidDriver,
    photo: String,
    reply: String,
    original_reply: Option<String>,
    first_name: String,
    second_name: String,
}

impl Exchange {
    pub(super) fn capture(&mut self, dir: &Path) -> Result<()> {
        let path = dir.join("peer");
        std::fs::create_dir_all(&path)?;
        self.peer.dump_diagnostics(&path)
    }

    fn run(&mut self, first: &mut AndroidDriver, action: NearbyExchange<'_>) -> Result<()> {
        let second = &mut self.peer;
        match action {
            NearbyExchange::Open { .. } => {
                second.reset_and_launch_empty_workspace()?;
                // Names, pair decisions and media grants are local to this scenario.
                second.workspace_authorized = false;
                second.shared_media_folder()?;
                second.create_memo(&self.reply)?;
                first.verify_photos(&self.photo)?;
                let original = second.workspace_markdown_concat()?;
                ensure!(
                    original.matches(&self.reply).count() == 1 && !original.contains(&self.photo),
                    "recipient must start with just its own note"
                );
                ensure!(
                    second.image_inventory()?.is_empty(),
                    "recipient already has attachments"
                );
                self.original_reply = Some(original);
                first.open_share(&self.photo, &self.first_name)?;
                second.open_share(&self.reply, &self.second_name)
            }
            NearbyExchange::Discover => {
                first.peer_row(&self.second_name, &self.first_name)?;
                second.peer_row(&self.first_name, &self.second_name)?;
                Ok(())
            }
            NearbyExchange::RequestPairing => first.offer(&self.second_name, &self.first_name),
            NearbyExchange::CompareCodes => self.compare_codes(first),
            NearbyExchange::Confirm => {
                self.compare_codes(first)?;
                first.tap_anchor("benchmark_lan_pairing_confirm")?;
                self.peer.tap_anchor("benchmark_lan_pairing_confirm")?;
                first.wait_closed(PAIR)?;
                self.peer.wait_closed(PAIR)
            }
            NearbyExchange::Decline => {
                first.offer(&self.second_name, &self.first_name)?;
                second.respond(REJECT, &self.first_name)
            }
            NearbyExchange::VerifyRejection => {
                first.wait_for_node("explicit transfer rejection", WAIT_TIMEOUT, &|n| {
                    resource_id_matches(n, REJECTED)
                        && (n.combined_text().contains("Transfer rejected")
                            || n.combined_text().contains("拒绝"))
                })?;
                let expected = self
                    .original_reply
                    .as_ref()
                    .context("missing original reply")?;
                ensure!(
                    second.workspace_markdown_concat()? == *expected,
                    "declined transfer changed the recipient's notes"
                );
                ensure!(
                    second.image_inventory()?.is_empty(),
                    "declined transfer left a file behind"
                );
                Ok(())
            }
            NearbyExchange::AcceptPhotos => {
                first.offer(&self.second_name, &self.first_name)?;
                second.respond(APPROVE, &self.first_name)?;
                first.wait_sent()
            }
            NearbyExchange::FindPhotos => {
                second.return_to_main_feed_via_back()?;
                second.find_in_search(&self.photo)?;
                second.verify_photos(&self.photo)
            }
            NearbyExchange::AcceptReply => {
                second.open_share(&self.reply, &self.second_name)?;
                second.offer(&self.first_name, &self.second_name)?;
                first.respond(APPROVE, &self.second_name)?;
                second.wait_sent()
            }
            NearbyExchange::FindReply => {
                first.return_to_main_feed_via_back()?;
                first.find_in_search(&self.reply)
            }
            NearbyExchange::Restart => {
                first.reopen()?;
                second.reopen()
            }
            NearbyExchange::VerifyBoth => {
                for device in [first, &mut *second] {
                    device.find_in_search(&self.photo)?;
                    device.find_in_search(&self.reply)?;
                    device.verify_photos(&self.photo)?;
                }
                // A paired suite may continue for many minutes with single-device scenarios.
                // Return the peer's port and remove the dedicated tree as soon as its work ends.
                second
                    .detach_server()
                    .context("missing peer session")?
                    .shutdown()
            }
        }
    }

    fn compare_codes(&self, first: &AndroidDriver) -> Result<()> {
        let a = first.pairing_code(&self.second_name)?;
        let b = self.peer.pairing_code(&self.first_name)?;
        ensure!(a == b, "pairing codes differ");
        Ok(())
    }
}

impl AndroidDriver {
    pub(super) fn nearby(&mut self, action: NearbyExchange<'_>) -> Result<()> {
        if let NearbyExchange::Open { photo, reply } = action {
            ensure!(self.exchange.is_none(), "nearby exchange already open");
            let serial = std::env::var("LOMO_BDD_ANDROID_PEER")
                .context("nearby sharing requires a second dedicated test device")?;
            verify_device_pair(&self.adb, &self.serial, &serial)?;
            let peer = Self::connect_device(self.adb.clone(), serial)?;
            self.workspace_authorized = false;
            let id = self
                .workspace_folder
                .strip_prefix("lomo-bdd-")
                .context("missing BDD workspace id")?
                .parse::<u128>()?
                % 100_000_000;
            self.exchange = Some(Box::new(Exchange {
                peer,
                photo: photo.to_owned(),
                reply: reply.to_owned(),
                original_reply: None,
                first_name: format!("Sender{id}"),
                second_name: format!("Receiver{id}"),
            }));
        }
        let mut exchange = self
            .exchange
            .take()
            .context("nearby sharing has not been opened")?;
        let result = exchange.run(self, action);
        self.exchange = Some(exchange);
        result
    }

    fn open_share(&self, note: &str, name: &str) -> Result<()> {
        const FIELD: &str = "benchmark_lan_device_name_input";
        const SAVE: &str = "benchmark_lan_device_name_save";
        const PERMISSION: &str = "permission_allow_button";
        self.open_memo_menu_for(note)?;
        self.tap_anchor("benchmark_memo_action_share_menu")?;
        self.tap_anchor("benchmark_memo_action_lan_share")?;
        let entry = self.wait_for_node("nearby sharing or network grant", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, PERMISSION) || resource_id_matches(n, FIELD)
        })?;
        if resource_id_matches(&entry, PERMISSION) {
            self.tap_center(&entry)?;
        }
        let current = self.wait_for_node("nearby name", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, FIELD)
        })?;
        if current.text == name {
            return Ok(());
        }
        let field = self.find_wd_element_by_anchor(FIELD)?;
        self.set_element_text(&field, name, true)?;
        self.wait_for_node("entered device name", WAIT_TIMEOUT, &|n| {
            resource_id_matches(n, FIELD) && n.text == name
        })?;
        self.tap_stable(SAVE, None, &|n| resource_id_matches(n, SAVE) && n.enabled)?;
        Ok(())
    }

    fn peer_row(&self, remote: &str, local: &str) -> Result<XmlNode> {
        let named = |row: &XmlNode, name: &str| {
            resource_id_matches(row, PEER)
                && row
                    .combined_text()
                    .split_whitespace()
                    .any(|value| value == name)
        };
        let root = self.wait_for_node("named nearby device", DISCOVERY_WAIT, &|n| {
            resource_id_matches(n, "benchmark_lan_share_root")
                && n.first(&|row| named(row, remote) && row.enabled).is_some()
        })?;
        ensure!(
            root.first(&|row| named(row, local)).is_none(),
            "device listed itself"
        );
        let mut rows = Vec::new();
        root.find_all(&|row| named(row, remote), &mut rows);
        let [row] = rows.as_slice() else {
            anyhow::bail!(
                "expected one destination named {remote}, found {}",
                rows.len()
            );
        };
        Ok((*row).clone())
    }

    fn offer(&self, remote: &str, local: &str) -> Result<()> {
        self.tap_center(&self.peer_row(remote, local)?)
    }

    fn pairing_code(&self, remote: &str) -> Result<String> {
        let dialog = self.wait_for_node(
            "pairing dialog for the other test device",
            WAIT_TIMEOUT,
            &|n| resource_id_matches(n, PAIR) && n.combined_text().contains(remote),
        )?;
        let code = &dialog
            .first(&|n| resource_id_matches(n, CODE))
            .context("missing pairing code")?
            .text;
        ensure!(
            code.len() == 6 && code.bytes().all(|b| b.is_ascii_digit()),
            "expected six pairing digits"
        );
        Ok(code.clone())
    }

    fn wait_closed(&self, anchor: &str) -> Result<()> {
        self.wait_until_gone(anchor, WAIT_TIMEOUT, &|n| resource_id_matches(n, anchor))
    }

    fn respond(&self, decision: &str, sender: &str) -> Result<()> {
        let dialog = self.wait_for_node(
            "incoming transfer from the paired device",
            DISCOVERY_WAIT,
            &|n| resource_id_matches(n, BATCH) && n.combined_text().contains(sender),
        )?;
        ensure!(
            self.hierarchy()?
                .first(&|n| resource_id_matches(n, PAIR))
                .is_none(),
            "trusted device asked to pair again"
        );
        let button = dialog
            .first(&|n| resource_id_matches(n, decision) && n.enabled)
            .context("missing transfer decision button")?;
        self.tap_center(button)?;
        self.wait_closed(BATCH)
    }

    fn wait_sent(&self) -> Result<()> {
        self.wait_for_node("sender transfer success", DISCOVERY_WAIT, &|n| {
            resource_id_matches(n, SUCCESS)
        })?;
        Ok(())
    }

    fn find_in_search(&mut self, text: &str) -> Result<()> {
        let rows = self.search_memos(text)?;
        ensure!(
            rows.iter()
                .filter(|memo| memo.content.contains(text))
                .count()
                == 1,
            "expected one search hit for {text}"
        );
        self.clear_search()?;
        ensure!(
            self.workspace_markdown_concat()?.matches(text).count() == 1,
            "expected one durable copy of {text}"
        );
        Ok(())
    }

    fn image_inventory(&self) -> Result<Vec<(String, String)>> {
        let root = format!("/sdcard/Documents/{}/", self.workspace_folder);
        let command = format!(
            "find /sdcard/Documents/{} -type f ! -name '*.md' ! -path '*/.lomo/*' ! -path '*/.trash/*' -exec sha256sum {{}} \\;",
            self.workspace_folder
        );
        let files = adb_checked(&self.adb, &self.serial, &["shell", &command])?;
        files
            .lines()
            .map(|line| {
                let (sum, path) = line
                    .split_once(' ')
                    .context("missing workspace file digest")?;
                let file = path
                    .trim()
                    .strip_prefix(&root)
                    .context("attachment outside the granted test tree")?;
                Ok((sum.to_owned(), file.to_owned()))
            })
            .collect()
    }

    fn verify_photos(&self, text: &str) -> Result<()> {
        let content = self.workspace_markdown_concat()?;
        ensure!(
            content.matches(text).count() == 1,
            "expected a single photo note"
        );
        let note = content
            .split("\n- ")
            .find(|entry| entry.contains(text))
            .context("missing photo note")?;
        let images = self.image_inventory()?;
        ensure!(images.len() == 2, "expected two durable photos: {images:?}");
        for fixture in ["image-1.png", "image-2.png"] {
            let source = Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../fixtures/android")
                .join(fixture);
            let digest = data_encoding::HEXLOWER.encode(&Sha256::digest(std::fs::read(source)?));
            ensure!(
                images
                    .iter()
                    .any(|(sum, name)| *sum == digest && note.contains(&format!("]({name})"))),
                "no referenced photo matched {fixture}: {images:?}"
            );
        }
        Ok(())
    }
}
