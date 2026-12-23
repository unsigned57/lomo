#[cfg(test)]
mod tests {
    use boltffi::__private::{set_last_error_display, set_last_error_len, take_last_error};

    #[test]
    fn status_helpers_preserve_bounded_decode_context() {
        set_last_error_len("payload", "wire decode failed", 12);
        assert_eq!(
            take_last_error().as_deref(),
            Some("payload: wire decode failed (buf_len=12)"),
        );

        set_last_error_display("payload", "invalid UTF-8", &"bad bytes", 4);
        assert_eq!(
            take_last_error().as_deref(),
            Some("payload: invalid UTF-8: bad bytes (buf_len=4)"),
        );
    }
}
