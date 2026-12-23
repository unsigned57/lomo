#[cfg(test)]
mod tests {
    use crate::option_success::OptionTestExt;
    use crate::result_failure::ResultFailureTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_core::ErrorCategory;
    use lomo_workspace::{
        LOMO_CODEC_SCHEMA, LOMO_MAGIC, LomoPayload, LomoRecordKind, WorkspaceLayout, decode_record,
        encode_record, read_record, write_record_atomic,
    };
    use std::fs;
    use tempfile::tempdir;

    #[test]
    fn encode_decode_round_trip_and_atomic_write() {
        let dir = tempdir().test_ok("tempdir");
        let paths = WorkspaceLayout::for_workspace(dir.path()).test_ok("workspace layout");
        paths.ensure_layout().test_ok("layout");

        let payload = LomoPayload {
            kind: LomoRecordKind::State,
            record_id: "memo-1".into(),
            body_json: r#"{"memo_id":"memo-1","pinned":true,"trashed":false}"#.into(),
        };
        let bytes = encode_record(&payload).test_ok("encode");
        assert_eq!(bytes.get(0..4), Some(LOMO_MAGIC.as_slice()));
        let schema_bytes = bytes.get(4..8).test_ok("schema bytes");
        let schema = u32::from_le_bytes(schema_bytes.try_into().test_ok("4 bytes"));
        assert_eq!(schema, LOMO_CODEC_SCHEMA);

        let decoded = decode_record(&bytes).test_ok("decode");
        assert_eq!(decoded.payload, payload);
        assert_ne!(decoded.checksum_hex, "");

        let path = paths.state.join("memo-1.rec");
        write_record_atomic(&path, &payload).test_ok("write");
        assert_eq!(read_record(&path).test_ok("read"), decoded);

        for kind in [LomoRecordKind::Manifest, LomoRecordKind::History] {
            let updated = LomoPayload {
                kind,
                ..payload.clone()
            };
            write_record_atomic(&path, &updated).test_ok("replace");
            assert_eq!(read_record(&path).test_ok("reopen").payload, updated);
        }
    }

    #[test]
    fn unknown_schema_checksum_and_magic_fail_closed() {
        let payload = LomoPayload {
            kind: LomoRecordKind::Operation,
            record_id: "op-1".into(),
            body_json: "{}".into(),
        };
        let mut bytes = encode_record(&payload).test_ok("encode");
        bytes
            .get_mut(4..8)
            .test_ok("schema mut")
            .copy_from_slice(&99u32.to_le_bytes());
        let err = decode_record(&bytes).test_err("unknown schema");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "lomo_unknown_schema");

        let mut bytes = encode_record(&payload).test_ok("encode");
        *bytes.get_mut(12).test_ok("first checksum byte") ^= 0xff;
        let err = decode_record(&bytes).test_err("bad checksum");
        assert_eq!(err.code(), "lomo_checksum_mismatch");

        let mut bytes = encode_record(&payload).test_ok("encode");
        *bytes.first_mut().test_ok("magic") = b'X';
        let err = decode_record(&bytes).test_err("bad magic");
        assert_eq!(err.code(), "lomo_bad_magic");
    }

    #[test]
    fn a_corrupt_record_remains_intact_and_distinguishable_from_a_missing_file() {
        let dir = tempdir().test_ok("folder");
        let path = dir.path().join("memo.rec");
        assert_eq!(
            read_record(&path).test_err("missing").code(),
            "lomo_read_failed"
        );
        let mut raw = encode_record(&LomoPayload {
            kind: LomoRecordKind::Operation,
            record_id: "bad".to_owned(),
            body_json: "{}".to_owned(),
        })
        .test_ok("frame");
        *raw.last_mut().test_ok("body") ^= 1;
        fs::write(&path, &raw).test_ok("damaged file");
        let error = read_record(&path).test_err("corrupt");
        assert_eq!(error.code(), "lomo_checksum_mismatch");
        assert_eq!(fs::read(path).test_ok("preserved"), raw);
    }

    #[test]
    fn truncated_and_length_mismatch_fail_closed() {
        let payload = LomoPayload {
            kind: LomoRecordKind::History,
            record_id: "hist-1".into(),
            body_json: r#"{"memo_id":"m","revision":1,"content":"x","file_fingerprint":"f"}"#
                .into(),
        };
        let bytes = encode_record(&payload).test_ok("encode");
        let truncated = bytes.get(0..20).test_ok("slice").to_vec();
        let err = decode_record(&truncated).test_err("truncated");
        assert_eq!(err.category(), ErrorCategory::Corruption);
        assert_eq!(err.code(), "lomo_record_truncated");

        let mut overstated = bytes;
        // Claim a larger payload length than bytes available.
        overstated
            .get_mut(8..12)
            .test_ok("len mut")
            .copy_from_slice(&10_000u32.to_le_bytes());
        let err = decode_record(&overstated).test_err("length");
        assert_eq!(err.code(), "lomo_record_truncated");
    }

    #[test]
    fn a_valid_checksum_cannot_hide_invalid_payload_json() {
        use sha2::{Digest, Sha256};

        // Valid envelope framing around non-JSON payload fails closed as payload decode.
        let bad_payload = b"not-json";
        let mut crafted = Vec::new();
        crafted.extend_from_slice(LOMO_MAGIC);
        crafted.extend_from_slice(&LOMO_CODEC_SCHEMA.to_le_bytes());
        crafted.extend_from_slice(
            &u32::try_from(bad_payload.len())
                .test_ok("len")
                .to_le_bytes(),
        );
        let checksum = Sha256::digest(bad_payload);
        crafted.extend_from_slice(&checksum);
        crafted.extend_from_slice(bad_payload);
        let err = decode_record(&crafted).test_err("bad json");
        assert_eq!(err.code(), "lomo_payload_decode_failed");
    }
}
