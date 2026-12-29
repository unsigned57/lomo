//! Start at the receiver's verified, private staging boundary. No device discovery or sockets.
//! Reopen the installation journal for every action, independent of the mounted workspace.

use anyhow::{Context, Result, ensure};
use lomo_application::{OperationId, load_workspace_generation};
use lomo_lan::{
    APPROVAL_TTL_MS, ATTACHMENT_SLOT_BODY, ApprovedGeneration, ChunkBinding, DeviceId, DisplayName,
    LanApproval, LanBatchId, LanBatchPlan, LanDurableBatch, LanItemPlan, LanJournal,
    LanJournalPaths, LanServiceManager, LanSessionId, RUNTIME_CHUNK_PLAINTEXT_BYTES,
};
use sha2::{Digest, Sha256};

use super::{CoreDriver, IncomingShare};

const OFFERED_AT: i64 = 1_700_000_000_000;
const MINUTE_MS: i64 = 60_000;

pub(super) fn drive(driver: &CoreDriver, action: IncomingShare<'_>) -> Result<()> {
    let private = driver.sandbox.path().join("device");
    let batch = LanBatchId::parse("nearby-transfer")?;
    let generation = load_workspace_generation(&driver.config.state_dir)?;
    let journal = || LanJournal::open(LanJournalPaths::new(&private)?);
    let (minutes, acknowledge) = match action {
        IncomingShare::Offer(body) => return stage(&mut journal()?, &batch, body),
        IncomingShare::Approve => {
            return Ok(journal()?.approve_batch(
                &batch,
                LanApproval::granted(batch.clone(), OFFERED_AT, APPROVAL_TTL_MS),
                ApprovedGeneration::capture(generation.as_str())?,
            )?);
        }
        IncomingShare::Decline => return Ok(journal()?.reject_batch(&batch, OFFERED_AT)?),
        IncomingShare::InterruptAfterSave => (0, false),
        IncomingShare::SaveAfterMinutes(minutes) => (minutes, true),
    };
    let mut receiver = LanServiceManager::open(&private)?;
    let authorized = receiver.authorize_received_item_create(
        &batch,
        0,
        generation.as_str(),
        OFFERED_AT + i64::from(minutes) * MINUTE_MS,
    )?;
    if let Some(item) = authorized {
        let result = driver.session()?.create_received_memo(
            OperationId::parse(item.item_id().as_str())?,
            item.content(),
            item.timestamp_ms(),
            [],
        )?;
        if acknowledge {
            receiver.record_received_item_committed(
                &batch,
                item.item_id(),
                result.memo_id.as_str(),
            )?;
        }
    } else {
        let saved = receiver
            .batch_recovery(&batch)
            .context("missing delivery receipt")?;
        ensure!(
            acknowledge && saved.snapshot().committed_memo_ids().len() == 1,
            "delivery skipped without a prior successful receipt"
        );
    }
    Ok(())
}

fn stage(journal: &mut LanJournal, batch: &LanBatchId, body: &str) -> Result<()> {
    let session = LanSessionId::parse("0123456789abcdef0123456789abcdef")?;
    let item = LanItemPlan::new(
        batch,
        0,
        OFFERED_AT,
        &data_encoding::HEXLOWER.encode(&Sha256::digest(body.as_bytes())),
        u64::try_from(body.len())?,
        body.lines().next().context("expected a nonempty memo")?,
        Vec::new(),
    )?;
    journal.store_batch(LanDurableBatch::pending(
        LanBatchPlan::new(batch.clone(), vec![item])?,
        session.clone(),
        DeviceId::parse(&"a".repeat(64))?,
        DisplayName::parse("Tablet")?,
    ))?;
    for (slot, bytes) in body
        .as_bytes()
        .chunks(RUNTIME_CHUNK_PLAINTEXT_BYTES)
        .enumerate()
    {
        let chunk = ChunkBinding::new(
            &session,
            batch.as_str(),
            0,
            ATTACHMENT_SLOT_BODY,
            u32::try_from(slot)?,
        )?;
        journal.stage_chunk(&chunk, bytes)?;
        journal.confirm_chunk(&chunk)?;
    }
    Ok(())
}
