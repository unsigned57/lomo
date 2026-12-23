#[cfg(test)]
mod tests {
    use crate::option_success::OptionTestExt;
    use crate::result_success::ResultTestExt;
    use lomo_workspace::header::{parse_memo_header_line, validate_filename_stem};

    #[test]
    fn header_line_accepts_supported_forms() {
        let with_minutes = parse_memo_header_line("- 09:30 hello").test_ok("header");
        assert_eq!(with_minutes.time_part(), "09:30");
        assert_eq!(with_minutes.content_part(), "hello");

        let single = parse_memo_header_line("  - 9:30 hi").test_ok("header");
        assert_eq!(single.time_part(), "9:30");
        assert_eq!(single.content_part(), "hi");

        let with_seconds = parse_memo_header_line("- 9:30:05 details").test_ok("header");
        assert_eq!(with_seconds.time_part(), "9:30:05");
        assert_eq!(with_seconds.content_part(), "details");

        let empty_content = parse_memo_header_line("- 09:30").test_ok("header");
        assert_eq!(empty_content.time_part(), "09:30");
        assert_eq!(empty_content.content_part(), "");
    }

    #[test]
    fn header_line_rejects_malformed_values() {
        for invalid in [
            "",
            "   ",
            "09:30 content",
            "-",
            "-    ",
            "- content only",
            "- 09 content",
            "- 24:01 overflow hour",
            "- 09:60 overflow minute",
            "- 09:10:60 overflow second",
            "- 09:30content",
        ] {
            assert!(
                parse_memo_header_line(invalid).is_none(),
                "expected reject for {invalid:?}"
            );
        }
    }

    #[test]
    fn header_line_ignores_bom_and_zero_width_separators() {
        let bom = parse_memo_header_line("\u{FEFF}- 17:56:16  body").test_ok("bom");
        assert_eq!(bom.time_part(), "17:56:16");
        assert_eq!(bom.content_part(), "body");

        let zws = parse_memo_header_line("-\u{200B}17:56:16  body").test_ok("zws");
        assert_eq!(zws.time_part(), "17:56:16");
        assert_eq!(zws.content_part(), "body");
    }

    #[test]
    fn filename_stem_accepts_product_date_patterns_and_rejects_controls() {
        // Five StorageFilenameFormats stems + plain note.
        for stem in [
            "2024_06_01", // yyyy_MM_dd (default)
            "2024-06-01", // yyyy-MM-dd
            "2024.06.01", // yyyy.MM.dd
            "20240601",   // yyyyMMdd
            "06-01-2024", // MM-dd-yyyy
            "plain-note",
        ] {
            validate_filename_stem(stem).test_ok("product stem");
        }
        assert!(validate_filename_stem("").is_err());
        assert!(validate_filename_stem("a\nb").is_err());
    }
}
