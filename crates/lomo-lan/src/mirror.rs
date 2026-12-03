//! Resumable workspace transfer over one fresh, mutually authenticated LAN session.

use std::io::{Read, Seek, SeekFrom, Write};

use lomo_core::{LomoError, RelativeWorkspacePath};
use serde::{Deserialize, Serialize};

use crate::{
    AEAD_TAG_BYTES, ControlBinding, FrameKind, FrameStream, LanDirection, LanFrame, LanSessionId,
    MAX_CONTROL_PAYLOAD_BYTES, SessionControlKind, SessionKey,
    error::{authentication, resource_limit, storage, validation},
};

const BINDING: &str = "workspace-mirror-v2";
const CHUNK_BYTES: usize = MAX_CONTROL_PAYLOAD_BYTES - AEAD_TAG_BYTES - 1;
const CHECKPOINT_BYTES: u64 = 8 * 1024 * 1024;
const FILE_WINDOW: usize = 4;

/// A sorted group of files. The empty prefix denotes files directly in the workspace root.
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct MirrorPartition {
    pub prefix: String,
    pub blake3: [u8; 32],
}

/// Byte evidence for an individual portable file.
#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct MirrorFile {
    pub path: String,
    pub bytes: u64,
    pub blake3: [u8; 32],
}

impl MirrorFile {
    /// Creates an observation by hashing a file stream.
    ///
    /// # Errors
    /// Source reads, invalid paths or a mismatch with the observed length.
    pub fn measure(path: &str, bytes: u64, mut source: impl Read) -> Result<Self, LomoError> {
        portable_path(path)?;
        let mut hasher = blake3::Hasher::new();
        let mut content = (&mut source).take(bytes);
        hasher
            .update_reader(&mut content)
            .map_err(|error| transfer_io(&error))?;
        if content.limit() != 0 || source.read(&mut [0]).map_err(|error| transfer_io(&error))? != 0
        {
            return Err(invalid(
                "source length changed while computing the mirror manifest",
            ));
        }
        Ok(Self {
            path: path.to_owned(),
            bytes,
            blake3: *hasher.finalize().as_bytes(),
        })
    }

    /// Stable checkpoint key for one exact path and byte version.
    #[must_use]
    pub fn checkpoint_key(&self) -> String {
        let mut hasher = blake3::Hasher::new();
        hasher.update(self.path.as_bytes());
        hasher.update(&[0]);
        hasher.update(&self.bytes.to_be_bytes());
        hasher.update(&self.blake3);
        hasher.finalize().to_hex().to_string()
    }
}

/// Supplies files of the current partition in ascending path order. Advancing the partition
/// also skips any files the peer already proved it holds.
pub trait MirrorSource {
    type Reader: Read + Seek;

    /// # Errors
    /// Storage or source observation failure.
    fn next_partition(&mut self) -> Result<Option<MirrorPartition>, LomoError>;

    /// # Errors
    /// Storage or source observation failure.
    fn next_file(&mut self) -> Result<Option<(MirrorFile, Self::Reader)>, LomoError>;

    /// # Errors
    /// No consistent control snapshot could be obtained.
    fn control_snapshot(&mut self) -> Result<Option<(MirrorFile, Self::Reader)>, LomoError>;
}

/// Incremental BLAKE3 over the ordered file evidence in a partition.
#[derive(Default)]
pub struct MirrorPartitionDigest(blake3::Hasher);

impl MirrorPartitionDigest {
    pub fn record(&mut self, file: &MirrorFile) {
        self.0.update(file.path.as_bytes());
        self.0.update(&[0]);
        self.0.update(&file.bytes.to_be_bytes());
        self.0.update(&file.blake3);
    }

    #[must_use]
    pub fn finish(self) -> [u8; 32] {
        *self.0.finalize().as_bytes()
    }
}

/// The local owner may skip an already proven file or return a resumable private staging file.
pub enum MirrorAdmission<S> {
    Present,
    Stage(S),
}

/// A private stage for the one advertised path and digest. Its initial length is the durable
/// resume offset. The host truncates any incomplete checkpoint on reopening.
pub trait MirrorFileStage: Read + Write + Seek {
    /// Durably records the received prefix for future resume.
    ///
    /// # Errors
    /// A storage or journal failure leaves the previous checkpoint authoritative.
    fn checkpoint(&mut self) -> Result<(), LomoError>;

    /// Publishes the whole file atomically after size and digest verification by the LAN owner.
    ///
    /// # Errors
    /// Storage or workspace identity/precondition failure.
    fn publish(self) -> Result<(), LomoError>;

    /// Removes an invalid staging file and its checkpoint.
    ///
    /// # Errors
    /// Reports storage failures while retiring the invalid stage.
    fn discard(self) -> Result<(), LomoError>;
}

pub trait MirrorTarget {
    type Stage: MirrorFileStage;

    /// # Errors
    /// Storage or observation failures. A match requires a verified local partition digest.
    fn partition_matches(&mut self, partition: &MirrorPartition) -> Result<bool, LomoError>;

    /// # Errors
    /// Storage or target precondition rejection. An existing unrelated file is a conflict.
    fn admit_file(&mut self, file: &MirrorFile) -> Result<MirrorAdmission<Self::Stage>, LomoError>;

    /// # Errors
    /// This receiver cannot admit the private control artifact.
    fn admit_control_snapshot(
        &mut self,
        file: &MirrorFile,
    ) -> Result<MirrorAdmission<Self::Stage>, LomoError>;

    /// Flushes the destination's readable state before acknowledging the whole transfer.
    ///
    /// # Errors
    /// Workspace or projection publication failure.
    fn finish(&mut self) -> Result<(), LomoError>;
}

/// One-shot transfer credentials taken from a fresh, mutually authenticated service session.
pub struct WorkspaceMirrorSession {
    id: LanSessionId,
    key: SessionKey,
    send: LanDirection,
    receive: LanDirection,
}

impl WorkspaceMirrorSession {
    /// Longer idle window for verified partition hashing and durable file publications.
    ///
    /// # Errors
    /// Invalid socket deadlines.
    pub fn socket_deadlines() -> Result<crate::LanDeadlines, LomoError> {
        let idle = std::time::Duration::from_mins(5);
        crate::LanDeadlines::new(idle, idle)
    }

    #[must_use]
    pub const fn new(
        id: LanSessionId,
        key: SessionKey,
        send: LanDirection,
        receive: LanDirection,
    ) -> Self {
        Self {
            id,
            key,
            send,
            receive,
        }
    }

    /// Streams only differing partitions and resumes files at the receiver's durable offset.
    ///
    /// # Errors
    /// Source drift, invalid peer evidence, authentication, and transport failures.
    pub fn send<S: Read + Write>(
        self,
        stream: FrameStream<S>,
        source: &mut impl MirrorSource,
    ) -> Result<(), LomoError> {
        let mut wire = MirrorWire::new(self, stream);
        let mut last_partition = None;
        while let Some(partition) = source.next_partition()? {
            admit_partition(&partition, &mut last_partition)?;
            wire.send_control(&Control::Partition(partition.clone()))?;
            let decision = wire.read_control()?;
            if matches!(decision, Control::Matched) {
                continue;
            }
            let Control::Request = decision else {
                return Err(invalid("expected a partition decision"));
            };
            let mut last_file = None;
            let mut digest = MirrorPartitionDigest::default();
            loop {
                let mut files = Vec::with_capacity(FILE_WINDOW);
                let mut inputs = Vec::with_capacity(FILE_WINDOW);
                for _ in 0..FILE_WINDOW {
                    let Some((file, input)) = source.next_file()? else {
                        break;
                    };
                    admit_file(&partition, &file, &mut last_file)?;
                    digest.record(&file);
                    inputs.push((file.bytes, input));
                    files.push(file);
                }
                if files.is_empty() {
                    break;
                }
                wire.send_control(&Control::Files(files))?;
                wire.send_files(&mut inputs)?;
            }
            verify_partition(&partition, digest)?;
            wire.send_control(&Control::PartitionEnd)?;
        }
        if let Some((file, input)) = source.control_snapshot()? {
            admit_control_snapshot(&file)?;
            let bytes = file.bytes;
            wire.send_control(&Control::Snapshot(file))?;
            wire.send_files(&mut [(bytes, input)])?;
        }
        wire.send_control(&Control::Complete)?;
        wire.expect_committed()
    }

    /// Receives and publishes only individually verified files. A new paired session can resume
    /// the same manifest using the target owner's durable prefix.
    ///
    /// # Errors
    /// Returns path, integrity, target admission, authentication and transport failures.
    pub fn receive<S: Read + Write>(
        self,
        stream: FrameStream<S>,
        target: &mut impl MirrorTarget,
    ) -> Result<(), LomoError> {
        self.receive_inbound(stream, None, target)
    }

    /// Receives a transfer after the listener has read its initial frame for dispatch.
    ///
    /// # Errors
    /// Eligibility, integrity, permission or network errors.
    pub fn receive_prefetched<S: Read + Write>(
        self,
        stream: FrameStream<S>,
        first: LanFrame,
        target: &mut impl MirrorTarget,
    ) -> Result<(), LomoError> {
        self.receive_inbound(stream, Some(first), target)
    }

    fn receive_inbound<S: Read + Write>(
        self,
        stream: FrameStream<S>,
        first: Option<LanFrame>,
        target: &mut impl MirrorTarget,
    ) -> Result<(), LomoError> {
        let mut wire = MirrorWire::new(self, stream);
        wire.prefetched = first;
        let mut last_partition = None;
        let mut control_received = false;
        loop {
            let control = wire.read_control()?;
            if matches!(control, Control::Complete) {
                target.finish()?;
                return wire.send_control(&Control::Committed);
            }
            if control_received {
                return Err(invalid("private snapshot must be the final artifact"));
            }
            if let Control::Snapshot(file) = control {
                admit_control_snapshot(&file)?;
                let admission = target.admit_control_snapshot(&file)?;
                wire.receive_files([(file, admission)])?;
                control_received = true;
                continue;
            }
            let Control::Partition(partition) = control else {
                return Err(invalid("expected a partition or the transfer terminator"));
            };
            admit_partition(&partition, &mut last_partition)?;
            if target.partition_matches(&partition)? {
                wire.send_control(&Control::Matched)?;
                continue;
            }
            wire.send_control(&Control::Request)?;
            let mut last_file = None;
            let mut digest = MirrorPartitionDigest::default();
            loop {
                let control = wire.read_control()?;
                if matches!(control, Control::PartitionEnd) {
                    verify_partition(&partition, digest)?;
                    break;
                }
                let Control::Files(files) = control else {
                    return Err(invalid(
                        "expected a file window or the partition terminator",
                    ));
                };
                if files.is_empty() || files.len() > FILE_WINDOW {
                    return Err(invalid("invalid file window length"));
                }
                for file in &files {
                    admit_file(&partition, file, &mut last_file)?;
                    digest.record(file);
                }
                wire.receive_files(
                    files
                        .into_iter()
                        .map(|file| {
                            let admission = target.admit_file(&file)?;
                            Ok((file, admission))
                        })
                        .collect::<Result<Vec<_>, LomoError>>()?,
                )?;
            }
        }
    }
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
enum Control {
    Partition(MirrorPartition),
    Matched,
    Request,
    Files(Vec<MirrorFile>),
    #[serde(rename = "ControlSnapshot")]
    Snapshot(MirrorFile),
    Offsets(Vec<u64>),
    Committed,
    PartitionEnd,
    Complete,
}

struct MirrorWire<S> {
    keys: WorkspaceMirrorSession,
    stream: FrameStream<S>,
    next_send: u32,
    next_receive: u32,
    prefetched: Option<LanFrame>,
}

impl<S: Read + Write> MirrorWire<S> {
    const fn new(keys: WorkspaceMirrorSession, stream: FrameStream<S>) -> Self {
        Self {
            keys,
            stream,
            next_send: 0,
            next_receive: 0,
            prefetched: None,
        }
    }

    fn send_files(&mut self, inputs: &mut [(u64, impl Read + Seek)]) -> Result<(), LomoError> {
        let Control::Offsets(offsets) = self.read_control()? else {
            return Err(invalid("expected the receiver's resume offsets"));
        };
        if offsets.len() != inputs.len() {
            return Err(invalid("resume offset count differs from the file window"));
        }
        for ((remaining, input), offset) in inputs.iter_mut().zip(offsets) {
            *remaining = remaining
                .checked_sub(offset)
                .ok_or_else(|| invalid("resume offset exceeds the declared file length"))?;
            input
                .seek(SeekFrom::Start(offset))
                .map_err(|error| transfer_io(&error))?;
        }
        let mut buffer = vec![0; CHUNK_BYTES];
        while inputs.iter().any(|(remaining, _)| *remaining > 0) {
            for ((remaining, input), lane) in inputs.iter_mut().zip(1_u8..) {
                if *remaining == 0 {
                    continue;
                }
                let len = usize::try_from((*remaining).min(CHUNK_BYTES as u64))
                    .map_err(|error| invalid(&error.to_string()))?;
                let bytes = buffer
                    .get_mut(..len)
                    .ok_or_else(|| invalid("invalid chunk length"))?;
                input
                    .read_exact(bytes)
                    .map_err(|error| transfer_io(&error))?;
                self.send_frame(lane, bytes)?;
                *remaining -= len as u64;
            }
        }
        self.expect_committed()
    }

    fn receive_files<T: MirrorFileStage>(
        &mut self,
        files: impl IntoIterator<Item = (MirrorFile, MirrorAdmission<T>)>,
    ) -> Result<(), LomoError> {
        let mut offsets = Vec::with_capacity(FILE_WINDOW);
        let mut active = Vec::with_capacity(FILE_WINDOW);
        for (file, admission) in files {
            match admission {
                MirrorAdmission::Present => {
                    offsets.push(file.bytes);
                    active.push(None);
                }
                MirrorAdmission::Stage(stage) => {
                    let incoming = Incoming::open(file, stage)?;
                    offsets.push(incoming.received);
                    if incoming.complete() {
                        incoming.publish()?;
                        active.push(None);
                    } else {
                        active.push(Some(incoming));
                    }
                }
            }
        }
        self.send_control(&Control::Offsets(offsets))?;
        while active.iter().any(Option::is_some) {
            let payload = self.read_frame()?;
            let Some((&lane, chunk)) = payload.split_first() else {
                return Err(invalid("expected an authenticated file chunk"));
            };
            let slot = lane
                .checked_sub(1)
                .and_then(|index| active.get_mut(usize::from(index)))
                .ok_or_else(|| invalid("chunk refers to a file outside the window"))?;
            let mut incoming = slot
                .take()
                .ok_or_else(|| invalid("chunk refers to an already completed file"))?;
            incoming.append(chunk)?;
            if incoming.complete() {
                incoming.publish()?;
            } else {
                *slot = Some(incoming);
            }
        }
        self.send_control(&Control::Committed)
    }

    fn expect_committed(&mut self) -> Result<(), LomoError> {
        let Control::Committed = self.read_control()? else {
            return Err(invalid("expected a commit acknowledgement"));
        };
        Ok(())
    }

    fn send_control(&mut self, control: &Control) -> Result<(), LomoError> {
        let json = serde_json::to_vec(control).map_err(|error| invalid(&error.to_string()))?;
        self.send_frame(0, &json)
    }

    fn read_control(&mut self) -> Result<Control, LomoError> {
        let plaintext = self.read_frame()?;
        let Some((&0, bytes)) = plaintext.split_first() else {
            return Err(invalid("expected a mirror control frame"));
        };
        serde_json::from_slice(bytes).map_err(|error| invalid(&error.to_string()))
    }

    fn send_frame(&mut self, kind: u8, bytes: &[u8]) -> Result<(), LomoError> {
        let bound = sequence(&self.keys.id, &mut self.next_send)?;
        let mut payload = Vec::with_capacity(1 + bytes.len() + AEAD_TAG_BYTES);
        payload.push(kind);
        payload.extend_from_slice(bytes);
        let sealed = self
            .keys
            .key
            .seal_control(self.keys.send, &bound, payload)?;
        self.stream
            .write_frame(&LanFrame::new(FrameKind::WorkspaceMirror, sealed)?)
    }

    fn read_frame(&mut self) -> Result<Vec<u8>, LomoError> {
        let frame = match self.prefetched.take() {
            Some(frame) => frame,
            None => self.stream.read_frame()?,
        };
        if frame.kind() != FrameKind::WorkspaceMirror {
            return Err(invalid("stream does not carry a workspace mirror frame"));
        }
        let bound = sequence(&self.keys.id, &mut self.next_receive)?;
        self.keys
            .key
            .open_control(self.keys.receive, &bound, frame.into_payload())
    }
}

struct Incoming<T> {
    file: MirrorFile,
    stage: T,
    digest: blake3::Hasher,
    received: u64,
    checkpoint: u64,
}

impl<T: MirrorFileStage> Incoming<T> {
    fn open(file: MirrorFile, mut stage: T) -> Result<Self, LomoError> {
        let offset = stage
            .seek(SeekFrom::End(0))
            .map_err(|error| transfer_io(&error))?;
        if offset > file.bytes {
            return Err(invalid("local checkpoint exceeds the declared file length"));
        }
        stage.rewind().map_err(|error| transfer_io(&error))?;
        let mut digest = blake3::Hasher::new();
        let mut prefix = (&mut stage).take(offset);
        digest
            .update_reader(&mut prefix)
            .map_err(|error| transfer_io(&error))?;
        if prefix.limit() != 0 {
            return Err(invalid("local checkpoint was truncated"));
        }
        Ok(Self {
            file,
            stage,
            digest,
            received: offset,
            checkpoint: offset,
        })
    }

    fn append(&mut self, chunk: &[u8]) -> Result<(), LomoError> {
        if chunk.is_empty() || chunk.len() as u64 > self.file.bytes - self.received {
            return Err(invalid("chunk does not fit the remaining file"));
        }
        self.stage
            .write_all(chunk)
            .map_err(|error| transfer_io(&error))?;
        self.digest.update(chunk);
        self.received += chunk.len() as u64;
        if self.received - self.checkpoint >= CHECKPOINT_BYTES && !self.complete() {
            self.stage.checkpoint()?;
            self.checkpoint = self.received;
        }
        Ok(())
    }

    const fn complete(&self) -> bool {
        self.received == self.file.bytes
    }

    fn publish(mut self) -> Result<(), LomoError> {
        if self.digest.finalize().as_bytes() != &self.file.blake3 {
            self.stage.discard()?;
            return Err(authentication(
                "lan_mirror_digest_mismatch",
                "received file failed BLAKE3 verification",
            ));
        }
        self.stage.checkpoint()?;
        self.stage.publish()
    }
}

fn admit_control_snapshot(file: &MirrorFile) -> Result<(), LomoError> {
    if file.path != "control.db" || file.bytes == 0 {
        return Err(invalid("invalid private control snapshot metadata"));
    }
    Ok(())
}

pub fn authenticate_first_frame(
    id: &LanSessionId,
    key: &SessionKey,
    direction: LanDirection,
    frame: &LanFrame,
) -> Result<(), LomoError> {
    if frame.kind() != FrameKind::WorkspaceMirror {
        return Err(invalid("expected the first workspace mirror frame"));
    }
    let bound = sequence(id, &mut 0)?;
    let plaintext = key.open_control(direction, &bound, frame.payload().to_vec())?;
    let Some((&0, body)) = plaintext.split_first() else {
        return Err(invalid("expected the starting mirror control"));
    };
    let control =
        serde_json::from_slice::<Control>(body).map_err(|error| invalid(&error.to_string()))?;
    if !matches!(
        control,
        Control::Partition(_) | Control::Snapshot(_) | Control::Complete
    ) {
        return Err(invalid(
            "expected a partition or the completion of an empty workspace",
        ));
    }
    Ok(())
}

fn sequence(id: &LanSessionId, next: &mut u32) -> Result<ControlBinding, LomoError> {
    let indexed = ControlBinding::new(
        id,
        BINDING,
        FrameKind::WorkspaceMirror,
        SessionControlKind::WorkspaceMirror,
        *next,
    )?;
    *next = next.checked_add(1).ok_or_else(|| {
        resource_limit(
            "lan_mirror_sequence_exhausted",
            "resume workspace transfer with a fresh authenticated session",
        )
    })?;
    Ok(indexed)
}

fn admit_partition(
    partition: &MirrorPartition,
    last: &mut Option<String>,
) -> Result<(), LomoError> {
    if !partition.prefix.is_empty() {
        portable_path(&partition.prefix)?;
    }
    if last
        .as_ref()
        .is_some_and(|previous| previous >= &partition.prefix)
    {
        return Err(invalid("partition prefixes must be unique and sorted"));
    }
    *last = Some(partition.prefix.clone());
    Ok(())
}

fn verify_partition(
    partition: &MirrorPartition,
    digest: MirrorPartitionDigest,
) -> Result<(), LomoError> {
    if digest.finish() != partition.blake3 {
        return Err(invalid("listed files disagree with their partition digest"));
    }
    Ok(())
}

fn admit_file(
    partition: &MirrorPartition,
    file: &MirrorFile,
    last: &mut Option<String>,
) -> Result<(), LomoError> {
    portable_path(&file.path)?;
    if file.path == ".trash" {
        return Err(invalid("trash namespace requires a file beneath it"));
    }
    let in_partition = if partition.prefix.is_empty() {
        !file.path.contains('/')
    } else {
        file.path
            .strip_prefix(&partition.prefix)
            .is_some_and(|tail| tail.starts_with('/'))
    };
    if !in_partition
        || last
            .as_ref()
            .is_some_and(|previous| previous.split('/').cmp(file.path.split('/')).is_ge())
    {
        return Err(invalid(
            "file is outside the selected partition or violates path order",
        ));
    }
    *last = Some(file.path.clone());
    Ok(())
}

fn portable_path(path: &str) -> Result<(), LomoError> {
    RelativeWorkspacePath::parse(path)?;
    if path
        .split('/')
        .enumerate()
        .any(|(depth, part)| part.starts_with('.') && !(depth == 0 && part == ".trash"))
    {
        return Err(invalid("private workspace paths cannot be transferred"));
    }
    Ok(())
}

fn invalid(message: &str) -> LomoError {
    validation("lan_mirror_invalid", message)
}

fn transfer_io(error: &std::io::Error) -> LomoError {
    storage("lan_mirror_file_io", &error.to_string())
}
