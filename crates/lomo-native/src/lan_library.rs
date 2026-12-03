//! Adapts the mounted workspace to the authenticated mirror protocol.

use std::{
    collections::{BTreeMap, btree_map},
    fs::{File, OpenOptions},
    io::{self, BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    path::PathBuf,
    sync::Arc,
};

use lomo_application::{
    WorkspaceSession,
    library_transfer::{LibraryControlSnapshot, LibraryFileStage, LibraryManifestSpool},
};
use lomo_core::{LomoError, RelativeWorkspacePath};
use lomo_lan::{
    MirrorAdmission, MirrorFile, MirrorFileStage, MirrorPartition, MirrorPartitionDigest,
    MirrorSource, MirrorTarget, lan_storage, lan_validation,
};

const MAX_MANIFEST_ROW: u64 = 16 * 1024;

struct PartitionSpool {
    ledger: PathBuf,
    digest: MirrorPartitionDigest,
}

pub struct LibrarySender {
    session: Arc<WorkspaceSession>,
    _spool: LibraryManifestSpool,
    partitions: btree_map::IntoIter<String, PartitionSpool>,
    active: Option<BufReader<File>>,
    control: LibraryControlSnapshot,
    control_bytes: u64,
    revision: u64,
}

impl LibrarySender {
    pub(super) fn prepare(
        session: Arc<WorkspaceSession>,
        require_active: impl Fn() -> Result<(), LomoError>,
    ) -> Result<Self, LomoError> {
        let (control, control_bytes, revision) = session.snapshot_library_control()?;
        let spool = session.create_library_manifest_spool()?;
        let mut partitions = BTreeMap::<String, PartitionSpool>::new();
        session.visit_library_files(|path, length| {
            require_active()?;
            let file =
                MirrorFile::measure(path.as_str(), length, session.open_library_file(path)?)?;
            let prefix = partition_for(path.as_str());
            let id = partitions.len();
            let entry = partitions
                .entry(prefix.to_owned())
                .or_insert_with(|| PartitionSpool {
                    ledger: spool.path().join(format!("{id}.ndjson")),
                    digest: MirrorPartitionDigest::default(),
                });
            entry.digest.record(&file);
            let output = OpenOptions::new()
                .create(true)
                .append(true)
                .open(&entry.ledger)
                .map_err(|error| io_failure(&error))?;
            let mut output = BufWriter::new(output);
            serde_json::to_writer(&mut output, &file).map_err(|error| manifest_failure(&error))?;
            output
                .write_all(b"\n")
                .and_then(|()| output.flush())
                .map_err(|error| io_failure(&error))
        })?;
        Ok(Self {
            session,
            _spool: spool,
            partitions: partitions.into_iter(),
            active: None,
            control,
            control_bytes,
            revision,
        })
    }
}

impl MirrorSource for LibrarySender {
    type Reader = File;

    fn next_partition(&mut self) -> Result<Option<MirrorPartition>, LomoError> {
        let Some((prefix, partition)) = self.partitions.next() else {
            self.active = None;
            return Ok(None);
        };
        self.active = Some(BufReader::new(
            File::open(partition.ledger).map_err(|error| io_failure(&error))?,
        ));
        Ok(Some(MirrorPartition {
            prefix,
            blake3: partition.digest.finish(),
        }))
    }

    fn next_file(&mut self) -> Result<Option<(MirrorFile, File)>, LomoError> {
        let Some(ledger) = self.active.as_mut() else {
            return Err(lan_validation(
                "lan_mirror_manifest_invalid",
                "no current partition",
            ));
        };
        let mut line = Vec::new();
        let size = ledger
            .take(MAX_MANIFEST_ROW + 1)
            .read_until(b'\n', &mut line)
            .map_err(|error| io_failure(&error))?;
        if size == 0 {
            return Ok(None);
        }
        if size as u64 > MAX_MANIFEST_ROW || !line.ends_with(b"\n") {
            return Err(lan_validation(
                "lan_mirror_manifest_invalid",
                "invalid mirror manifest row",
            ));
        }
        let file: MirrorFile =
            serde_json::from_slice(&line).map_err(|error| manifest_failure(&error))?;
        let path = RelativeWorkspacePath::parse(&file.path)?;
        let input = self.session.open_library_file(&path)?;
        if input.metadata().map_err(|error| io_failure(&error))?.len() != file.bytes {
            return Err(lan_validation(
                "lan_mirror_source_changed",
                "source size changed after the manifest was prepared",
            ));
        }
        Ok(Some((file, input)))
    }

    fn control_snapshot(&mut self) -> Result<Option<(MirrorFile, File)>, LomoError> {
        if self.session.projection_clock()?.core_revision != self.revision {
            return Err(lomo_lan::lan_conflict(
                "lan_mirror_source_changed",
                "the workspace changed while preparing or sending its files",
            ));
        }
        let mut input = self.control.reopen()?;
        let file = MirrorFile::measure("control.db", self.control_bytes, &mut input)?;
        input.rewind().map_err(|error| io_failure(&error))?;
        Ok(Some((file, input)))
    }
}

pub struct LibraryReceiver {
    session: Arc<WorkspaceSession>,
    revision: Option<u64>,
    received_control: bool,
}

impl LibraryReceiver {
    pub(super) const fn new(session: Arc<WorkspaceSession>) -> Self {
        Self {
            session,
            revision: None,
            received_control: false,
        }
    }

    pub(super) fn published_revision(&self) -> Result<u64, LomoError> {
        self.revision.ok_or_else(|| {
            lan_validation(
                "lan_mirror_not_published",
                "workspace projection is not available",
            )
        })
    }
}

impl MirrorTarget for LibraryReceiver {
    type Stage = IncomingFile;

    fn partition_matches(&mut self, partition: &MirrorPartition) -> Result<bool, LomoError> {
        let mut digest = MirrorPartitionDigest::default();
        let present = self
            .session
            .visit_library_partition(&partition.prefix, |path, size| {
                if partition_for(path.as_str()) == partition.prefix {
                    let file = MirrorFile::measure(
                        path.as_str(),
                        size,
                        self.session.open_library_file(path)?,
                    )?;
                    digest.record(&file);
                }
                Ok(())
            })?;
        Ok(present && digest.finish() == partition.blake3)
    }

    fn admit_file(&mut self, file: &MirrorFile) -> Result<MirrorAdmission<Self::Stage>, LomoError> {
        let path = RelativeWorkspacePath::parse(&file.path)?;
        if let Some(length) = self.session.library_file_length(&path)? {
            if length == file.bytes
                && MirrorFile::measure(&file.path, length, self.session.open_library_file(&path)?)?
                    == *file
            {
                return Ok(MirrorAdmission::Present);
            }
            return Err(lomo_lan::lan_conflict(
                "lan_mirror_destination_conflict",
                "destination already has different bytes at the advertised path",
            ));
        }
        let stage = self
            .session
            .stage_library_file(path, &file.checkpoint_key(), file.bytes)?;
        Ok(MirrorAdmission::Stage(IncomingFile(stage)))
    }

    fn admit_control_snapshot(
        &mut self,
        file: &MirrorFile,
    ) -> Result<MirrorAdmission<Self::Stage>, LomoError> {
        let stage = self
            .session
            .stage_library_control(&file.checkpoint_key(), file.bytes)?;
        self.received_control = true;
        Ok(MirrorAdmission::Stage(IncomingFile(stage)))
    }

    fn finish(&mut self) -> Result<(), LomoError> {
        if !self.received_control {
            return Err(lan_validation(
                "lan_mirror_control_missing",
                "workspace transfer requires a control snapshot",
            ));
        }
        self.revision = Some(self.session.rebuild_projection()?.high_water_revision);
        Ok(())
    }
}

pub struct IncomingFile(LibraryFileStage);

impl Read for IncomingFile {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        self.0.file_mut().read(output)
    }
}
impl Write for IncomingFile {
    fn write(&mut self, input: &[u8]) -> io::Result<usize> {
        self.0.file_mut().write(input)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.0.file_mut().flush()
    }
}
impl Seek for IncomingFile {
    fn seek(&mut self, position: SeekFrom) -> io::Result<u64> {
        self.0.file_mut().seek(position)
    }
}
impl MirrorFileStage for IncomingFile {
    fn checkpoint(&mut self) -> Result<(), LomoError> {
        self.0.checkpoint()
    }
    fn publish(self) -> Result<(), LomoError> {
        self.0.publish()
    }
    fn discard(self) -> Result<(), LomoError> {
        self.0.discard()
    }
}

fn partition_for(path: &str) -> &str {
    let Some((directory, tail)) = path.split_once('/') else {
        return "";
    };
    if let Some((month, _)) = tail.split_once('/')
        && let Some(prefix) = path.get(..directory.len() + month.len() + 1)
        && lomo_workspace::layout::is_media_month_partition(prefix)
    {
        return prefix;
    }
    directory
}

fn io_failure(error: &io::Error) -> LomoError {
    lan_storage("lan_library_io", &error.to_string())
}
fn manifest_failure(error: &serde_json::Error) -> LomoError {
    lan_storage("lan_library_manifest_io", &error.to_string())
}
