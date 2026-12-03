use std::{
    fs::{self, File},
    io::{self, BufRead, BufReader, BufWriter, Read, Write},
    path::Path,
};
use tempfile::{NamedTempFile, TempDir};

use lomo_core::{LomoError, Sha256Digest};
use lomo_workspace::WorkspaceRelativePath;
use sha2::{Digest, Sha256};
use tar::Archive;

use crate::{
    ArchiveRecord, CONTROL_FILE, CONTROL_VOLUME, EntryRecord, FORMAT, FORMAT_COMPRESSED, FORMAT_V1,
    HashReader, MANIFEST, MAX_METADATA_BYTES, TAR_END_BYTES, VolumeRecord, ZSTD_WINDOW_LOG,
    archive_path_cmp, base_volume_name, checked_path, invalid, io_error, is_text, is_volume_name,
    parent_dir, read_line, read_record, require_new, text_volume_name, volume_name, volume_path,
};

/// Verifies and restores a portable archive into a new directory.
///
/// # Errors
/// Returns an error for invalid entries, incomplete manifests, duplicates, or I/O failures.
pub fn restore_volumes(archive_root: &Path, destination: &Path) -> Result<u64, LomoError> {
    restore(
        archive_root,
        destination,
        None::<fn(&Path) -> Result<(), LomoError>>,
    )
}

/// Restores a workspace and its control snapshot into the new `workspace` and `private` siblings.
///
/// # Errors
/// Returns an error if the snapshot is missing, verification fails, or publication fails.
pub fn restore_volumes_with_control(
    archive_root: &Path,
    destination: &Path,
    validate_control: impl FnOnce(&Path) -> Result<(), LomoError>,
) -> Result<u64, LomoError> {
    restore(archive_root, destination, Some(validate_control))
}

/// Restores an archive from a provider that can fetch a single named file to private storage.
///
/// # Errors
/// Missing or invalid data, integrity mismatch, destination conflict or provider errors.
pub fn restore_received_volumes_with_control(
    scratch: &Path,
    destination: &Path,
    mut fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    validate_control: impl FnOnce(&Path) -> Result<(), LomoError>,
) -> Result<u64, LomoError> {
    let incoming = tempfile::tempdir_in(scratch).map_err(|error| io_error(&error))?;
    fetch_manifest(incoming.path(), &mut fetch)?;
    restore_using(
        incoming.path(),
        destination,
        Some(validate_control),
        |staging, record| fetch_volume(&mut fetch, &incoming, staging, record),
    )
}

/// A byte-verified file from a portable backup. The staged path lives only for the callback.
pub struct VerifiedArchiveFile<'a> {
    pub workspace_path: &'a WorkspaceRelativePath,
    pub staged_path: &'a Path,
    pub sha256: Sha256Digest,
    record: &'a EntryRecord,
}

impl VerifiedArchiveFile<'_> {
    #[must_use]
    pub const fn length(&self) -> u64 {
        self.record.bytes
    }

    /// Compares an existing destination against the admitted record.
    ///
    /// # Errors
    /// The candidate cannot be read.
    pub fn matches(&self, candidate: impl Read) -> Result<bool, LomoError> {
        let mut candidate = HashReader::new(candidate.take(self.record.bytes.saturating_add(1)));
        io::copy(&mut candidate, &mut io::sink()).map_err(|error| io_error(&error))?;
        Ok(candidate.count == self.record.bytes
            && candidate.digest.finalize().to_hex().as_str() == self.record.blake3)
    }
}

/// Verifies and hands off files individually, then hands off the private control database.
///
/// # Errors
/// Missing or invalid volumes, path or byte validation, or consumer failure.
pub fn restore_received_files<R: Read>(
    scratch: &Path,
    mut fetch: impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    mut open: impl FnMut(&str) -> Result<R, LomoError>,
    mut publish: impl FnMut(VerifiedArchiveFile<'_>) -> Result<(), LomoError>,
    verify_control: impl FnOnce(&Path) -> Result<(), LomoError>,
    publish_control: impl FnOnce(&Path) -> Result<(), LomoError>,
) -> Result<u64, LomoError> {
    let incoming = tempfile::tempdir_in(scratch).map_err(|error| io_error(&error))?;
    fetch_manifest(incoming.path(), &mut fetch)?;
    let mut control_volume = None;
    read_manifest(incoming.path(), |volume| {
        if volume.name == CONTROL_VOLUME {
            control_volume = Some(volume);
        }
        Ok(())
    })?;
    let control_volume =
        control_volume.ok_or_else(|| invalid("archive contains no control snapshot"))?;
    let control = incoming.path().join(CONTROL_FILE);
    let tar = open(&format!(
        "{CONTROL_VOLUME}.{}",
        control_volume.data_suffix()
    ))?;
    let ledger = BufReader::new(open(&format!("{CONTROL_VOLUME}.ndjson"))?);
    visit_volume_entries(tar, ledger, &control_volume, |_path, record, input| {
        restore_file(input, &control, record)
    })?;
    verify_control(&control)?;

    let count = read_manifest(incoming.path(), |volume| {
        if volume.name == CONTROL_VOLUME {
            return Ok(());
        }
        let tar = open(&format!("{}.{}", volume.name, volume.data_suffix()))?;
        let ledger = BufReader::new(open(&format!("{}.ndjson", volume.name))?);
        visit_volume_entries(tar, ledger, &volume, |path, record, input| {
            let mut file =
                NamedTempFile::new_in(incoming.path()).map_err(|error| io_error(&error))?;
            let sha256 = {
                let mut output = Sha256Writer {
                    output: BufWriter::new(file.as_file_mut()),
                    hash: Sha256::new(),
                };
                copy_verified_file(input, &mut output, record)?;
                Sha256Digest::parse(&lomo_core::hex_encode(&output.hash.finalize()))?
            };
            file.as_file()
                .sync_all()
                .map_err(|error| io_error(&error))?;
            publish(VerifiedArchiveFile {
                workspace_path: path,
                staged_path: file.path(),
                sha256,
                record,
            })
        })
    })?;
    publish_control(&control)?;
    Ok(count)
}

fn fetch_volume(
    fetch: &mut impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    incoming: &TempDir,
    staging: Option<&Path>,
    record: &VolumeRecord,
) -> Result<(), LomoError> {
    stage_received_volume(incoming.path(), fetch, record)?;
    read_volume(incoming.path(), staging, record)?;
    for suffix in record.suffixes() {
        fs::remove_file(volume_path(incoming.path(), &record.name, suffix))
            .map_err(|error| io_error(&error))?;
    }
    Ok(())
}

pub fn fetch_manifest(
    root: &Path,
    fetch: &mut impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    fetch(MANIFEST, &root.join(MANIFEST), 2 * 1024 * 1024)
}

pub fn stage_received_volume(
    root: &Path,
    fetch: &mut impl FnMut(&str, &Path, u64) -> Result<(), LomoError>,
    record: &VolumeRecord,
) -> Result<(), LomoError> {
    let ledger_limit = record
        .entries
        .checked_mul(MAX_METADATA_BYTES)
        .ok_or_else(|| invalid("archive ledger size overflow"))?;
    for (suffix, limit) in [
        (record.data_suffix(), record.stored_bytes()),
        ("ndjson", ledger_limit),
    ] {
        let name = format!("{}.{suffix}", record.name);
        fetch(&name, &root.join(&name), limit)?;
    }
    Ok(())
}

fn restore(
    archive_root: &Path,
    destination: &Path,
    validate_control: Option<impl FnOnce(&Path) -> Result<(), LomoError>>,
) -> Result<u64, LomoError> {
    restore_using(
        archive_root,
        destination,
        validate_control,
        |staging, volume| read_volume(archive_root, staging, volume),
    )
}

fn restore_using(
    archive_root: &Path,
    destination: &Path,
    validate_control: Option<impl FnOnce(&Path) -> Result<(), LomoError>>,
    mut read: impl FnMut(Option<&Path>, &VolumeRecord) -> Result<(), LomoError>,
) -> Result<u64, LomoError> {
    require_new(destination)?;
    let staging =
        tempfile::tempdir_in(parent_dir(destination)).map_err(|error| io_error(&error))?;
    let include_control = validate_control.is_some();
    let private = staging.path().join("private");
    let workspace = if include_control {
        let workspace = staging.path().join("workspace");
        fs::create_dir(&workspace).map_err(|error| io_error(&error))?;
        fs::create_dir(&private).map_err(|error| io_error(&error))?;
        workspace
    } else {
        staging.path().to_owned()
    };
    let mut control_present = false;
    let entries = read_manifest(archive_root, |volume| {
        if volume.name == CONTROL_VOLUME {
            control_present = true;
            read(include_control.then_some(private.as_path()), &volume)
        } else {
            read(Some(&workspace), &volume)
        }
    })?;
    if let Some(validate) = validate_control {
        if !control_present {
            return Err(invalid("archive contains no control snapshot"));
        }
        validate(&private.join(CONTROL_FILE))?;
    }
    require_new(destination)?;
    fs::rename(staging.path(), destination).map_err(|error| io_error(&error))?;
    drop(staging.keep());
    Ok(entries)
}

pub fn read_manifest(
    archive_root: &Path,
    mut accept: impl FnMut(VolumeRecord) -> Result<(), LomoError>,
) -> Result<u64, LomoError> {
    let mut manifest = BufReader::new(open_regular(&archive_root.join(MANIFEST))?);
    let mut line = Vec::new();
    if !read_line(&mut manifest, &mut line)?
        || (line != FORMAT && line != FORMAT_V1 && line != FORMAT_COMPRESSED)
    {
        return Err(invalid("unsupported volume manifest format"));
    }
    let has_control_volume = line != FORMAT_V1;
    let admits_compression = line == FORMAT_COMPRESSED;
    if !read_line(&mut manifest, &mut line)? {
        return Err(invalid("archive volume manifest is missing its summary"));
    }
    let summary: ArchiveRecord = read_record(&line)?;
    let mut last = String::new();
    let mut entries = 0_u64;
    let mut control_entries = 0;
    let mut pending: Option<VolumeRecord> = None;
    for _ in 0..summary.volumes {
        if !read_line(&mut manifest, &mut line)? {
            return Err(invalid("archive volume manifest is incomplete"));
        }
        let volume: VolumeRecord = read_record(&line)?;
        let compressed = match volume.zstd_bytes {
            Some(0 | u64::MAX) => return Err(invalid("invalid compressed archive length")),
            Some(_) if !admits_compression => {
                return Err(invalid("manifest version cannot name compressed volumes"));
            }
            Some(_) => true,
            None => false,
        };
        let valid_name = if volume.name == CONTROL_VOLUME {
            control_entries = volume.entries;
            has_control_volume && control_entries == 1
        } else {
            let base = base_volume_name(&volume.name);
            is_volume_name(base) && compressed == (base != volume.name)
        };
        if !valid_name || volume.name <= last || volume.entries == 0 {
            return Err(invalid(
                "archive volume manifest is invalid or out of order",
            ));
        }
        entries = entries
            .checked_add(volume.entries)
            .ok_or_else(|| invalid("archive entry count overflow"))?;
        last.clone_from(&volume.name);
        if let Some(mut prior) = pending.take() {
            prior.media_only = base_volume_name(&volume.name) == prior.name;
            accept(prior)?;
        }
        pending = Some(volume);
    }
    if entries != summary.entries || read_line(&mut manifest, &mut line)? {
        return Err(invalid("archive volume manifest counts disagree"));
    }
    if let Some(volume) = pending {
        accept(volume)?;
    }
    Ok(entries - control_entries)
}

fn open_regular(path: &Path) -> Result<File, LomoError> {
    let info = fs::symlink_metadata(path).map_err(|error| io_error(&error))?;
    if !info.is_file() {
        return Err(invalid("archive volume paths must be regular files"));
    }
    File::open(path).map_err(|error| io_error(&error))
}

pub fn read_volume(
    root: &Path,
    staging: Option<&Path>,
    volume: &VolumeRecord,
) -> Result<(), LomoError> {
    let tar = open_regular(&volume_path(root, &volume.name, volume.data_suffix()))?;
    if tar.metadata().map_err(|error| io_error(&error))?.len() != volume.stored_bytes() {
        return Err(invalid("archive volume size disagrees with its manifest"));
    }
    let ledger = BufReader::new(open_regular(&volume_path(root, &volume.name, "ndjson"))?);
    visit_volume_entries(tar, ledger, volume, |path, record, entry| {
        if let Some(staging) = staging {
            restore_file(entry, &staging.join(path.as_str()), record)
        } else {
            copy_verified_file(entry, io::sink(), record)
        }
    })
}

fn visit_volume_entries(
    tar: impl Read,
    ledger: impl BufRead,
    volume: &VolumeRecord,
    consume: impl FnMut(&WorkspaceRelativePath, &EntryRecord, &mut dyn Read) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    let Some(bytes) = volume.zstd_bytes else {
        return visit_tar(tar, ledger, volume, consume);
    };
    let limit = bytes
        .checked_add(1)
        .ok_or_else(|| invalid("invalid compressed archive length"))?;
    let mut decoder = zstd::stream::read::Decoder::new(tar.take(limit))
        .map_err(|error| io_error(&error))?
        .single_frame();
    decoder
        .window_log_max(ZSTD_WINDOW_LOG)
        .map_err(|error| io_error(&error))?;
    visit_tar(&mut decoder, ledger, volume, consume)?;
    let mut source = decoder.finish();
    if source.read(&mut [0]).map_err(|error| io_error(&error))? != 0
        || source.get_ref().limit() != 1
    {
        return Err(invalid(
            "compressed archive size disagrees with its manifest",
        ));
    }
    Ok(())
}

fn visit_tar(
    tar: impl Read,
    mut ledger: impl BufRead,
    volume: &VolumeRecord,
    mut consume: impl FnMut(
        &WorkspaceRelativePath,
        &EntryRecord,
        &mut dyn Read,
    ) -> Result<(), LomoError>,
) -> Result<(), LomoError> {
    let mut archive = Archive::new(BufReader::new(tar));
    // Raw iteration lets us validate PAX header size before tar-rs allocates metadata.
    let mut tar_entries = archive
        .entries()
        .map_err(|error| io_error(&error))?
        .raw(true);
    let mut line = Vec::new();
    let mut last_path = String::new();
    let mut last_end = 0_u64;
    let mut padding = 0;
    for _ in 0..volume.entries {
        if !read_line(&mut ledger, &mut line)? {
            return Err(invalid("archive volume is missing manifest rows"));
        }
        let record: EntryRecord = read_record(&line)?;
        let path =
            if volume.name == CONTROL_VOLUME && record.path == CONTROL_FILE && record.bytes > 0 {
                WorkspaceRelativePath::parse(CONTROL_FILE)?
            } else {
                let path = checked_path(&record.path)?;
                if volume.media_only && is_text(path.as_str()) {
                    return Err(invalid("text entry is present in a dedicated media volume"));
                }
                let expected = if volume.zstd_bytes.is_some() && is_text(path.as_str()) {
                    text_volume_name(&path)
                } else {
                    volume_name(&path)
                };
                if expected != volume.name {
                    return Err(invalid("entry belongs to a different volume"));
                }
                path
            };
        if !archive_path_cmp(&last_path, &record.path).is_lt() {
            return Err(invalid(
                "volume contains a duplicate, unsorted or misplaced path",
            ));
        }
        read_pax_record(&mut tar_entries, &record)?;
        let mut entry = tar_entries
            .next()
            .ok_or_else(|| invalid("archive file entry is missing"))?
            .map_err(|error| io_error(&error))?;
        if !entry.header().entry_type().is_file() || entry.size() != record.bytes {
            return Err(invalid(
                "archive entry kind or size disagrees with its manifest",
            ));
        }
        last_end = entry
            .raw_file_position()
            .checked_add(
                record
                    .bytes
                    .checked_next_multiple_of(512)
                    .ok_or_else(|| invalid("tar size overflow"))?,
            )
            .ok_or_else(|| invalid("tar offset overflow"))?;
        padding = (512 - record.bytes % 512) % 512;
        consume(&path, &record, &mut entry)?;
        last_path = record.path;
    }
    if read_line(&mut ledger, &mut line)?
        || last_end.checked_add(TAR_END_BYTES as u64) != Some(volume.tar_bytes)
    {
        return Err(invalid("tar volume contains unexpected trailing data"));
    }
    verify_terminator(archive.into_inner(), padding)
}

fn read_pax_record<R: Read>(
    entries: &mut tar::Entries<'_, R>,
    record: &EntryRecord,
) -> Result<(), LomoError> {
    let mut meta = entries
        .next()
        .ok_or_else(|| invalid("PAX header is missing"))?
        .map_err(|error| io_error(&error))?;
    if !meta.header().entry_type().is_pax_local_extensions() || meta.size() > MAX_METADATA_BYTES {
        return Err(invalid("archive PAX header is invalid or oversized"));
    }
    let extensions = meta
        .pax_extensions()
        .map_err(|error| io_error(&error))?
        .ok_or_else(|| invalid("PAX header contains no extensions"))?;
    let mut path_seen = false;
    let mut size_seen = false;
    let size = record.bytes.to_string();
    for extension in extensions {
        let extension = extension.map_err(|error| io_error(&error))?;
        match extension.key_bytes() {
            b"path" if !path_seen && extension.value_bytes() == record.path.as_bytes() => {
                path_seen = true;
            }
            b"size" if !size_seen && extension.value_bytes() == size.as_bytes() => {
                size_seen = true;
            }
            _ => return Err(invalid("PAX metadata disagrees with its manifest")),
        }
    }
    if path_seen && size_seen {
        Ok(())
    } else {
        Err(invalid("PAX header lacks its path or size"))
    }
}

fn restore_file(input: impl Read, output: &Path, record: &EntryRecord) -> Result<(), LomoError> {
    fs::create_dir_all(parent_dir(output)).map_err(|error| io_error(&error))?;
    let file = File::create_new(output).map_err(|error| io_error(&error))?;
    let mut output = BufWriter::new(file);
    copy_verified_file(input, &mut output, record)?;
    output
        .get_ref()
        .sync_all()
        .map_err(|error| io_error(&error))
}

fn copy_verified_file(
    input: impl Read,
    mut output: impl Write,
    record: &EntryRecord,
) -> Result<(), LomoError> {
    let mut reader = HashReader::new(input);
    io::copy(&mut reader, &mut output).map_err(|error| io_error(&error))?;
    if reader.count != record.bytes || reader.digest.finalize().to_hex().as_str() != record.blake3 {
        return Err(invalid(
            "archive file bytes disagree with their BLAKE3 manifest",
        ));
    }
    output.flush().map_err(|error| io_error(&error))
}

struct Sha256Writer<W> {
    output: W,
    hash: Sha256,
}

impl<W: Write> Write for Sha256Writer<W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let written = self.output.write(bytes)?;
        let observed = bytes
            .get(..written)
            .ok_or_else(|| io::Error::other("invalid write length"))?;
        self.hash.update(observed);
        Ok(written)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.output.flush()
    }
}

fn verify_terminator(mut file: impl Read, padding: u64) -> Result<(), LomoError> {
    let padding = usize::try_from(padding).map_err(|error| invalid(&error.to_string()))?;
    let mut block = [0; 512];
    let padding = block
        .get_mut(..padding)
        .ok_or_else(|| invalid("invalid tar padding"))?;
    file.read_exact(padding).map_err(|error| io_error(&error))?;
    let mut trailer = [0_u8; TAR_END_BYTES];
    file.read_exact(&mut trailer)
        .map_err(|error| io_error(&error))?;
    if trailer.iter().any(|&byte| byte != 0) {
        return Err(invalid("tar volume has an invalid terminator"));
    }
    if file.read(&mut [0]).map_err(|error| io_error(&error))? != 0 {
        return Err(invalid("tar volume contains unexpected trailing bytes"));
    }
    Ok(())
}
