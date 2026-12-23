#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "feasibility contract harness fails closed with panics on missing probe facts"
)]
mod tests {
    use lomo_feasibility::{HttpsFixture, reset_http_probe_state, run_http_wire_matrix};

    #[test]
    fn https_wire_matrix_covers_p0_08_capabilities() {
        reset_http_probe_state();
        let fixture = HttpsFixture::start().expect("fixture starts");
        run_http_wire_matrix(&fixture).expect("wire matrix");
        assert!(fixture.stats().requests >= 8);
        // Drop-cancel path must surface a request-scoped stream write failure (not only a
        // global counter that timeout workers can race-increment).
        assert!(
            !fixture.stats().failed_stream_ids.is_empty(),
            "server must record at least one failed stream id after client cancel"
        );
        assert!(
            fixture.stats().stream_write_failures >= 1,
            "server must observe at least one stream write failure after client cancel"
        );
    }
}
