use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, OpenOptions},
    io::{self, BufWriter, Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
};

use lomo_core::LomoError;
use lomo_workspace::WorkspaceRelativePath;
use tar::{Builder, EntryType, Header};
use tempfile::TempDir;

use crate::{
    ArchiveRecord, CONTROL_FILE, CONTROL_VOLUME, FORMAT, FORMAT_COMPRESSED, HashReader, MANIFEST,
    TAR_END_BYTES, VolumeRecord, ZSTD_WINDOW_LOG, archive_path_cmp, base_volume_name, checked_path,
    invalid, io_error, is_text, parent_dir, require_new, text_volume_name, volume_name,
    volume_path, write_record,
};

/// Streams a sorted workspace listing into private volumes.
pub struct VolumeWriter {
    target: PathBuf,
    staging: TempDir,
    volumes: BTreeMap<String, VolumeRecord>,
    sealed: BTreeSet<String>,
    entries: u64,
    latest_path: Option<String>,
    compress_text: bool,
}

/// Publishes one complete volume at a time. The manifest is the archive commit record.
pub struct VolumeHandoff<F> {
    staging: TempDir,
    records: BTreeMap<String, VolumeRecord>,
    publish: F,
    compress_text: bool,
}

impl<F> VolumeHandoff<F>
where
    F: FnMut(&str, &Path) -> Result<(), LomoError>,
{
    /// Opens scratch storage for the bounded handoff of finished volumes.
    ///
    /// # Errors
    /// Scratch storage is unavailable.
    pub fn new(scratch: &Path, publish: F) -> Result<Self, LomoError> {
        Ok(Self {
            staging: tempfile::tempdir_in(scratch).map_err(|error| io_error(&error))?,
            records: BTreeMap::new(),
            publish,
            compress_text: false,
        })
    }

    /// Enables separate compressed text and control volumes for newly archived data.
    #[must_use]
    pub const fn with_text_compression(mut self) -> Self {
        self.compress_text = true;
        self
    }

    /// Streams one annual volume using the regular PAX writer.
    ///
    /// # Errors
    /// Invalid writer output, repeated volumes, storage or publication failures.
    pub fn append(
        &mut self,
        add: impl FnOnce(VolumeWriter) -> Result<VolumeWriter, LomoError>,
    ) -> Result<(), LomoError> {
        let root = self.staging.path().join("next");
        let writer = VolumeWriter::begin(&root)?;
        let writer = if self.compress_text {
            writer.with_text_compression()
        } else {
            writer
        };
        add(writer)?.finish()?;
        crate::reader::read_manifest(&root, |record| self.publish_volume(&root, record))?;
        fs::remove_dir_all(&root).map_err(|error| io_error(&error))
    }

    /// Validates and copies selected sealed years from a previous backup one volume at a time.
    ///
    /// # Errors
    /// Invalid years, incomplete prior backup, damaged volume or provider failure.
    pub fn reuse_sealed_years(
        &mut self,
        years: &[u16],
        mut fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    ) -> Result<(), LomoError> {
        if years.is_empty() {
            return Ok(());
        }
        let required = selected_year_volumes(years)?;
        let mut missing = required.clone();
        let root = tempfile::tempdir_in(self.staging.path()).map_err(|error| io_error(&error))?;
        crate::reader::fetch_manifest(root.path(), &mut fetch)?;
        crate::reader::read_manifest(root.path(), |record| {
            let year = base_volume_name(&record.name);
            if required.contains(year) {
                missing.remove(year);
                let volume = tempfile::tempdir_in(root.path()).map_err(|error| io_error(&error))?;
                crate::reader::stage_received_volume(volume.path(), &mut fetch, &record)?;
                crate::reader::read_volume(volume.path(), None, &record)?;
                self.publish_volume(volume.path(), record)?;
            }
            Ok(())
        })?;
        require_selected_years_present(&missing)
    }

    fn publish_volume(&mut self, root: &Path, record: VolumeRecord) -> Result<(), LomoError> {
        if self.records.contains_key(&record.name) {
            return Err(invalid("archive handoff repeated a volume"));
        }
        for suffix in record.suffixes() {
            let name = format!("{}.{suffix}", record.name);
            (self.publish)(&name, &root.join(&name))?;
        }
        self.records.insert(record.name.clone(), record);
        Ok(())
    }

    /// Writes the final manifest after the caller has checked that the source stayed stable.
    ///
    /// # Errors
    /// Storage or publication failure.
    pub fn finish(mut self) -> Result<u64, LomoError> {
        let path = self.staging.path().join(MANIFEST);
        let count = write_manifest(&path, &self.records)?;
        (self.publish)(MANIFEST, &path)?;
        Ok(count)
    }
}

impl VolumeWriter {
    /// Opens a temporary archive set beside a new target directory.
    ///
    /// # Errors
    /// Fails when the target already exists or its parent is unavailable.
    pub fn begin(target: &Path) -> Result<Self, LomoError> {
        require_new(target)?;
        Ok(Self {
            target: target.to_owned(),
            staging: tempfile::tempdir_in(parent_dir(target)).map_err(|error| io_error(&error))?,
            volumes: BTreeMap::new(),
            sealed: BTreeSet::new(),
            entries: 0,
            latest_path: None,
            compress_text: false,
        })
    }

    /// Enables separate compressed text and control volumes for newly archived data.
    #[must_use]
    pub const fn with_text_compression(mut self) -> Self {
        self.compress_text = true;
        self
    }

    /// Carries explicitly sealed years forward from an earlier archive generation.
    ///
    /// # Errors
    /// Fails if a requested year is missing, its archive is damaged, or a link or copy fails.
    pub fn reuse_sealed_years(mut self, previous: &Path, years: &[u16]) -> Result<Self, LomoError> {
        if self.entries != 0 {
            return Err(invalid("choose valid sealed years before appending files"));
        }
        self.sealed = selected_year_volumes(years)?;
        let mut missing = self.sealed.clone();
        crate::reader::read_manifest(previous, |record| {
            let year = base_volume_name(&record.name);
            if self.sealed.contains(year) {
                missing.remove(year);
                for suffix in record.suffixes() {
                    let source = volume_path(previous, &record.name, suffix);
                    let metadata =
                        fs::symlink_metadata(&source).map_err(|error| io_error(&error))?;
                    if !metadata.is_file() {
                        return Err(invalid("sealed volumes must be regular files"));
                    }
                    let destination = volume_path(self.staging.path(), &record.name, suffix);
                    reuse_file(&source, &destination)?;
                }
                crate::reader::read_volume(self.staging.path(), None, &record)?;
                self.entries = self
                    .entries
                    .checked_add(record.entries)
                    .ok_or_else(|| invalid("archive entry count overflow"))?;
                self.volumes.insert(record.name.clone(), record);
            }
            Ok(())
        })?;
        require_selected_years_present(&missing)?;
        Ok(self)
    }

    /// Appends a single regular file; paths must arrive in strictly ascending component order.
    ///
    /// # Errors
    /// Invalid paths, duplicates, inconsistent byte counts and stream errors abort the export.
    pub fn append(mut self, path: &str, size: u64, input: impl Read) -> Result<Self, LomoError> {
        let path = checked_path(path)?;
        if self
            .latest_path
            .as_deref()
            .is_some_and(|latest| !archive_path_cmp(latest, path.as_str()).is_lt())
        {
            return Err(invalid("archive source paths must be strictly ordered"));
        }
        let volume = if self.compress_text && is_text(path.as_str()) {
            text_volume_name(&path)
        } else {
            volume_name(&path)
        };
        self.append_file(&volume, &path, size, input)?;
        self.latest_path = Some(path.as_str().to_owned());
        Ok(self)
    }

    /// Adds a single SQLite control snapshot to its own reserved volume.
    ///
    /// # Errors
    /// Duplicate control snapshots or incomplete streams.
    pub fn append_control(mut self, size: u64, input: impl Read) -> Result<Self, LomoError> {
        if self.volumes.contains_key(CONTROL_VOLUME) || size == 0 {
            return Err(invalid("expected one nonempty control snapshot"));
        }
        let path = WorkspaceRelativePath::parse(CONTROL_FILE)?;
        self.append_file(CONTROL_VOLUME, &path, size, input)?;
        Ok(self)
    }

    fn append_file(
        &mut self,
        volume: &str,
        path: &WorkspaceRelativePath,
        size: u64,
        mut input: impl Read,
    ) -> Result<(), LomoError> {
        if self.sealed.contains(base_volume_name(volume)) {
            return Err(invalid("cannot append files to a sealed volume"));
        }
        let root = self.staging.path();
        let state = self
            .volumes
            .entry(volume.to_owned())
            .or_insert_with(|| VolumeRecord {
                name: volume.to_owned(),
                entries: 0,
                tar_bytes: 0,
                zstd_bytes: None,
                media_only: false,
            });
        let file = open_volume(&volume_path(root, volume, "tar"), state.tar_bytes)?;
        let mut tar = Builder::new(BufWriter::new(file));
        let size_text = size.to_string();
        tar.append_pax_extensions([
            ("path", path.as_str().as_bytes()),
            ("size", size_text.as_bytes()),
        ])
        .map_err(|error| io_error(&error))?;
        let mut header = Header::new_ustar();
        header.set_path("file").map_err(|error| io_error(&error))?;
        header.set_entry_type(EntryType::Regular);
        header.set_mode(0o644);
        header.set_size(size);
        header.set_cksum();

        let mut reader = HashReader::new((&mut input).take(size));
        tar.append(&header, &mut reader)
            .map_err(|error| io_error(&error))?;
        let record = reader.record(path);
        if record.bytes != size || input.read(&mut [0]).map_err(|error| io_error(&error))? != 0 {
            return Err(invalid("file size changed while archiving"));
        }
        let mut output = tar.into_inner().map_err(|error| io_error(&error))?;
        output.flush().map_err(|error| io_error(&error))?;
        state.tar_bytes = output.stream_position().map_err(|error| io_error(&error))?;
        let mut ledger = OpenOptions::new()
            .create(true)
            .append(true)
            .open(volume_path(root, volume, "ndjson"))
            .map_err(|error| io_error(&error))?;
        write_record(&mut ledger, &record)?;
        state.entries += 1;
        self.entries += 1;
        Ok(())
    }

    /// Publishes the complete archive set and returns the number of entries.
    ///
    /// # Errors
    /// Returns storage failures while finalizing or publishing the set.
    pub fn finish(mut self) -> Result<u64, LomoError> {
        let root = self.staging.path();
        for state in self.volumes.values_mut() {
            if !self.sealed.contains(base_volume_name(&state.name)) {
                if self.compress_text
                    && (state.name == CONTROL_VOLUME || state.name.ends_with("-text"))
                {
                    compress_volume(root, state)?;
                }
                for suffix in state.suffixes() {
                    OpenOptions::new()
                        .write(true)
                        .open(volume_path(root, &state.name, suffix))
                        .and_then(|file| file.sync_all())
                        .map_err(|error| io_error(&error))?;
                }
            }
        }
        let count = write_manifest(&root.join(MANIFEST), &self.volumes)?;
        require_new(&self.target)?;
        fs::rename(root, &self.target).map_err(|error| io_error(&error))?;
        drop(self.staging.keep());
        Ok(count)
    }
}

fn compress_volume(root: &Path, volume: &mut VolumeRecord) -> Result<(), LomoError> {
    let raw = volume_path(root, &volume.name, "tar");
    let mut input = File::open(&raw).map_err(|error| io_error(&error))?;
    let compressed = volume_path(root, &volume.name, "tar.zst");
    let output = File::create_new(compressed).map_err(|error| io_error(&error))?;
    let mut encoder = zstd::stream::Encoder::new(output, 3).map_err(|error| io_error(&error))?;
    encoder
        .window_log(ZSTD_WINDOW_LOG)
        .and_then(|()| encoder.include_checksum(true))
        .and_then(|()| encoder.set_pledged_src_size(Some(volume.tar_bytes)))
        .map_err(|error| io_error(&error))?;
    io::copy(&mut input, &mut encoder).map_err(|error| io_error(&error))?;
    let output = encoder.finish().map_err(|error| io_error(&error))?;
    volume.zstd_bytes = Some(output.metadata().map_err(|error| io_error(&error))?.len());
    fs::remove_file(raw).map_err(|error| io_error(&error))
}

fn selected_year_volumes(years: &[u16]) -> Result<BTreeSet<String>, LomoError> {
    if years.is_empty() || years.iter().any(|year| !(1..=9999).contains(year)) {
        return Err(invalid("choose valid sealed years before appending files"));
    }
    Ok(years
        .iter()
        .map(|year| format!("archive-{year:04}"))
        .collect())
}

fn require_selected_years_present(required: &BTreeSet<String>) -> Result<(), LomoError> {
    if required.is_empty() {
        Ok(())
    } else {
        Err(invalid(
            "previous archive is missing a requested sealed year",
        ))
    }
}

fn write_manifest(path: &Path, records: &BTreeMap<String, VolumeRecord>) -> Result<u64, LomoError> {
    let mut manifest = BufWriter::new(File::create(path).map_err(|error| io_error(&error))?);
    let format = if records.values().any(|record| record.zstd_bytes.is_some()) {
        FORMAT_COMPRESSED
    } else {
        FORMAT
    };
    manifest
        .write_all(format)
        .map_err(|error| io_error(&error))?;
    let entries = records.values().try_fold(0_u64, |count, record| {
        count
            .checked_add(record.entries)
            .ok_or_else(|| invalid("archive entry count overflow"))
    })?;
    write_record(
        &mut manifest,
        &ArchiveRecord {
            volumes: records.len() as u64,
            entries,
        },
    )?;
    for state in records.values() {
        write_record(&mut manifest, state)?;
    }
    manifest.flush().map_err(|error| io_error(&error))?;
    manifest
        .get_ref()
        .sync_all()
        .map_err(|error| io_error(&error))?;
    Ok(entries - u64::from(records.contains_key(CONTROL_VOLUME)))
}

fn open_volume(path: &Path, previous_size: u64) -> Result<File, LomoError> {
    if previous_size == 0 {
        return File::create_new(path).map_err(|error| io_error(&error));
    }
    let mut file = OpenOptions::new()
        .write(true)
        .open(path)
        .map_err(|error| io_error(&error))?;
    let offset = previous_size
        .checked_sub(TAR_END_BYTES as u64)
        .ok_or_else(|| invalid("archive volume lacks its terminating blocks"))?;
    file.seek(SeekFrom::Start(offset))
        .map_err(|error| io_error(&error))?;
    Ok(file)
}

fn reuse_file(source: &Path, target: &Path) -> Result<(), LomoError> {
    match fs::hard_link(source, target) {
        Ok(()) => Ok(()),
        Err(error)
            if matches!(
                error.kind(),
                io::ErrorKind::CrossesDevices | io::ErrorKind::Unsupported
            ) =>
        {
            let mut input = File::open(source).map_err(|error| io_error(&error))?;
            let mut output = File::create_new(target).map_err(|error| io_error(&error))?;
            io::copy(&mut input, &mut output).map_err(|error| io_error(&error))?;
            output.sync_all().map_err(|error| io_error(&error))
        }
        Err(error) => Err(io_error(&error)),
    }
}
