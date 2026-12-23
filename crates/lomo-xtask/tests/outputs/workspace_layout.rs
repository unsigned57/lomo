#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests fail closed on missing layout facts"
)]
mod tests {
    #[test]
    fn generated_artifacts_live_under_lomo_namespace() {
        lomo_xtask::check_generated_artifact_layout()
            .expect("generated Lomo artifacts must stay under target/lomo");
    }
}
