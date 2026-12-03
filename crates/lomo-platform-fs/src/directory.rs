//! One immutable name observation per paginated directory scan. Metadata stays live per page.

use std::{
    collections::VecDeque,
    fs::File,
    io::{self, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    sync::{Arc, Mutex},
};

use extsort::{ExternalSorter, Sortable};
use lomo_core::{LomoError, RelativeWorkspacePath};

use crate::{
    error::{conflict, storage, validation},
    exchange::generate_random_nonce,
    sys::Dir,
};

const NAME_SLOT_BYTES: usize = 256;
const MEMORY_NAMES: usize = 2_048;
const SORT_RUN_NAMES: usize = 32_768;
const MAX_PENDING_LISTINGS: usize = 16;

#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct DirectoryName(String);

impl Sortable for DirectoryName {
    fn encode<W: Write>(&self, writer: &mut W) -> io::Result<()> {
        let name = self.0.as_bytes();
        let length = u8::try_from(name.len()).map_err(io::Error::other)?;
        let mut slot = [0; NAME_SLOT_BYTES];
        slot[0] = length;
        slot.get_mut(1..1 + usize::from(length))
            .ok_or_else(|| io::Error::other("directory name exceeds its spool slot"))?
            .copy_from_slice(name);
        writer.write_all(&slot)
    }

    fn decode<R: Read>(reader: &mut R) -> io::Result<Self> {
        let mut slot = [0; NAME_SLOT_BYTES];
        reader.read_exact(&mut slot)?;
        let length = usize::from(slot[0]);
        if length == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "empty directory name",
            ));
        }
        let bytes = slot
            .get(1..1 + length)
            .ok_or_else(|| io::Error::other("invalid directory name slot"))?;
        let name = std::str::from_utf8(bytes).map_err(io::Error::other)?;
        Ok(Self(name.to_owned()))
    }
}

#[derive(Debug)]
enum DirectoryNames {
    Memory(Vec<String>),
    Disk(Mutex<File>),
}

#[derive(Debug)]
pub struct DirectoryListing {
    names: DirectoryNames,
    count: usize,
    fingerprint: String,
    capability: String,
    path: String,
}

impl DirectoryListing {
    pub fn new(dir: &Dir, capability: &str, path: &str) -> Result<Self, LomoError> {
        let mut sorter = ExternalSorter::new()
            .with_segment_size(SORT_RUN_NAMES)
            .pushed();
        let mut count = 0;
        dir.visit_names(|name| {
            RelativeWorkspacePath::parse(name)?;
            sorter
                .push(DirectoryName(name.to_owned()))
                .map_err(listing_io)?;
            count += 1;
            Ok(())
        })?;
        let merged = sorter.done().map_err(listing_io)?;
        let names = if count <= MEMORY_NAMES {
            DirectoryNames::Memory(
                merged
                    .map(|name| name.map(|name| name.0))
                    .collect::<io::Result<_>>()
                    .map_err(listing_io)?,
            )
        } else {
            let mut spool = BufWriter::new(tempfile::tempfile().map_err(listing_io)?);
            for name in merged {
                name.map_err(listing_io)?
                    .encode(&mut spool)
                    .map_err(listing_io)?;
            }
            DirectoryNames::Disk(Mutex::new(spool.into_inner().map_err(listing_io)?))
        };
        Ok(Self {
            names,
            count,
            fingerprint: generate_random_nonce()?,
            capability: capability.to_owned(),
            path: path.to_owned(),
        })
    }

    pub fn start(&self, cursor: Option<&str>) -> Result<usize, LomoError> {
        let Some(cursor) = cursor else {
            return Ok(0);
        };
        let (fingerprint, offset) = decode_cursor(cursor)?;
        if fingerprint != self.fingerprint || offset >= self.count {
            return Err(invalid_cursor());
        }
        Ok(offset)
    }

    pub fn names(&self, start: usize, limit: usize) -> Result<Vec<String>, LomoError> {
        let count = self.count.saturating_sub(start).min(limit);
        match &self.names {
            DirectoryNames::Memory(names) => names
                .get(start..start + count)
                .map(<[String]>::to_vec)
                .ok_or_else(invalid_cursor),
            DirectoryNames::Disk(file) => {
                let mut file = file.lock().map_err(listing_io)?;
                let offset = (start as u64)
                    .checked_mul(NAME_SLOT_BYTES as u64)
                    .ok_or_else(invalid_cursor)?;
                file.seek(SeekFrom::Start(offset)).map_err(listing_io)?;
                let names = {
                    let mut reader = BufReader::new(&mut *file);
                    (0..count)
                        .map(|_| {
                            DirectoryName::decode(&mut reader)
                                .map(|name| name.0)
                                .map_err(listing_io)
                        })
                        .collect()
                };
                drop(file);
                names
            }
        }
    }

    pub fn cursor_after(&self, offset: usize) -> Option<String> {
        (offset < self.count).then(|| format!("d2.{}.{offset}", self.fingerprint))
    }
}

fn listing_io(error: impl std::fmt::Display) -> LomoError {
    storage("directory_listing_spool", &error.to_string())
}

/// A completed or evicted observation fails explicitly on resume.
#[derive(Debug, Default)]
pub struct DirectoryPages {
    pending: VecDeque<Arc<DirectoryListing>>,
}

impl DirectoryPages {
    pub fn resume(
        &self,
        cursor: &str,
        capability: &str,
        path: &str,
    ) -> Result<Arc<DirectoryListing>, LomoError> {
        let (fingerprint, _) = decode_cursor(cursor)?;
        let listing = self
            .pending
            .iter()
            .find(|entry| entry.fingerprint == fingerprint)
            .ok_or_else(|| {
                conflict(
                    "stale_directory_cursor",
                    "directory snapshot finished or was evicted; restart enumeration",
                )
            })?;
        if listing.capability != capability || listing.path != path {
            return Err(invalid_cursor());
        }
        Ok(Arc::clone(listing))
    }

    pub fn retain(&mut self, listing: Arc<DirectoryListing>) {
        if self
            .pending
            .iter()
            .any(|entry| entry.fingerprint == listing.fingerprint)
        {
            return;
        }
        if self.pending.len() >= MAX_PENDING_LISTINGS {
            self.pending.pop_front();
        }
        self.pending.push_back(listing);
    }

    pub fn complete(&mut self, listing: &DirectoryListing) {
        if let Some(index) = self
            .pending
            .iter()
            .position(|entry| entry.fingerprint == listing.fingerprint)
        {
            self.pending.remove(index);
        }
    }
}

fn decode_cursor(cursor: &str) -> Result<(&str, usize), LomoError> {
    let (fingerprint, offset) = cursor
        .strip_prefix("d2.")
        .and_then(|raw| raw.rsplit_once('.'))
        .ok_or_else(invalid_cursor)?;
    if fingerprint.len() != 32 || !fingerprint.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err(invalid_cursor());
    }
    let offset = offset.parse::<usize>().map_err(|_error| invalid_cursor())?;
    if offset == 0 {
        return Err(invalid_cursor());
    }
    Ok((fingerprint, offset))
}

fn invalid_cursor() -> LomoError {
    validation(
        "invalid_directory_cursor",
        "directory cursor must bind a retained snapshot and a valid bound",
    )
}
