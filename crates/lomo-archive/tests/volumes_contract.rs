#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "fixture and archive operations must succeed"
)]
mod tests {
    use std::{fs, io::Cursor};

    use lomo_archive::{VolumeWriter, restore_volumes, restore_volumes_with_control};
    use tempfile::tempdir;

    #[test]
    fn annual_volumes_round_trip_long_paths_and_binary_media() {
        let root = tempdir().expect("temporary root");
        let backup = root.path().join("backup");
        let restored = root.path().join("restored");
        let image = format!("images/2025-08/{}.png", "图".repeat(60));
        let entries = [
            (".trash/memo.md", b"trashed".as_slice()),
            ("2026/2026_09_01.md", b"memo".as_slice()),
            (image.as_str(), b"\x00\xff\x00raw".as_slice()),
        ];
        let mut archive = VolumeWriter::begin(&backup).expect("begin archive");
        for (path, bytes) in entries {
            archive = archive
                .append(path, bytes.len() as u64, Cursor::new(bytes))
                .expect("append file");
        }
        assert_eq!(archive.finish().expect("publish archive"), 3);
        assert!(backup.join("archive-2026.tar").is_file());
        assert!(backup.join("archive-2025.tar").is_file());
        let manifest = backup.join("manifest.ndjson");
        let v2 = fs::read_to_string(&manifest).expect("manifest");
        fs::write(
            manifest,
            v2.replacen("lomo-pax-volumes-v2", "lomo-pax-volumes-v1", 1),
        )
        .expect("the original files-only manifest version");
        assert_eq!(restore_volumes(&backup, &restored).expect("restore"), 3);
        for (path, bytes) in entries {
            assert_eq!(
                fs::read(restored.join(path)).expect("read restored file"),
                bytes
            );
        }
    }

    #[test]
    fn missing_or_tampered_volume_never_publishes_a_workspace() {
        let root = tempdir().expect("temporary root");
        let backup = root.path().join("backup");
        let restored = root.path().join("restored");
        let archive = VolumeWriter::begin(&backup).expect("begin archive");
        let archive = archive
            .append("2026_09_01.md", 4, Cursor::new(b"memo"))
            .expect("append file");
        archive.finish().expect("publish archive");
        let volume = backup.join("archive-2026.tar");
        let original = fs::read(&volume).expect("tar");
        let mut tampered = original.clone();
        let offset = tampered
            .windows(4)
            .rposition(|window| window == b"memo")
            .expect("body");
        *tampered.get_mut(offset).expect("body byte") = b'x';
        fs::write(&volume, tampered).expect("tamper volume");
        let error = restore_volumes(&backup, &restored).expect_err("tampered archive");
        assert_eq!(error.code(), "archive_volume_invalid");
        assert!(!restored.exists());
        let incremental = root.path().join("incremental");
        let reuse = VolumeWriter::begin(&incremental)
            .expect("begin incremental backup")
            .reuse_sealed_years(&backup, &[2026]);
        assert_eq!(
            reuse.err().expect("damaged sealed volume").code(),
            "archive_volume_invalid"
        );
        assert!(!incremental.exists());

        fs::remove_file(&volume).expect("remove volume");
        let error = restore_volumes(&backup, &restored).expect_err("missing volume");
        assert_eq!(error.code(), "archive_volume_io_failed");
        assert!(!restored.exists());

        fs::write(&volume, original).expect("replace volume");
        assert_eq!(
            restore_volumes(&backup, &restored).expect("valid volume"),
            1
        );
    }

    #[test]
    fn sealed_year_keeps_both_compressed_text_and_uncompressed_media() {
        let root = tempdir().expect("temporary root");
        let backup = root.path().join("backup");
        let note = "2026/2026_09_01.md";
        let photo = "images/2026-09/photo.png";
        let body = b"Markdown streaming across a compressed volume.\n".repeat(1024);
        let archive = VolumeWriter::begin(&backup)
            .expect("start")
            .with_text_compression()
            .append(note, body.len() as u64, body.as_slice())
            .expect("note")
            .append(photo, 5, b"photo".as_slice())
            .expect("media")
            .append_control(7, b"control".as_slice())
            .expect("control");
        assert_eq!(archive.finish().expect("publish"), 2);
        let text = backup.join("archive-2026-text.tar.zst");
        assert!(text.metadata().expect("compressed text").len() < body.len() as u64);
        assert!(backup.join("archive-2026.tar").is_file());
        assert!(backup.join("archive-control.tar.zst").is_file());

        let incremental = root.path().join("incremental");
        VolumeWriter::begin(&incremental)
            .expect("start next generation")
            .reuse_sealed_years(&backup, &[2026])
            .expect("reuse both files")
            .append_control(3, b"new".as_slice())
            .expect("new control")
            .finish()
            .expect("publish increment");
        let restored = root.path().join("restored");
        assert_eq!(
            restore_volumes_with_control(&incremental, &restored, |_| Ok(())).expect("restore"),
            2
        );
        assert_eq!(
            fs::read(restored.join("workspace").join(note)).expect("note"),
            body
        );
        assert_eq!(
            fs::read(restored.join("workspace").join(photo)).expect("media"),
            b"photo"
        );
        assert_eq!(
            fs::read(restored.join("private/control.db")).expect("control"),
            b"new"
        );

        let mut bytes = fs::read(&text).expect("frame");
        *bytes.last_mut().expect("checksum") ^= 1;
        fs::write(text, bytes).expect("alter checksum");
        let corrupt_restore = root.path().join("corrupt");
        assert_eq!(
            restore_volumes(&backup, &corrupt_restore)
                .expect_err("checksum mismatch")
                .code(),
            "archive_volume_io_failed",
        );
        assert!(!corrupt_restore.exists());
    }
}
