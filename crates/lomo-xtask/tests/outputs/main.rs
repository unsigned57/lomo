mod cache_prune;
mod cache_reuse;
mod directory_roots;
mod output_layout;
mod workspace_layout;

// Builds can prune as well. Keep all mutable command outputs inside the test library.
fn isolated_command(root: &std::path::Path, target: &std::path::Path) -> std::process::Command {
    let mut cli = std::process::Command::new(env!("CARGO_BIN_EXE_lomo-xtask"));
    cli.env("CARGO_TARGET_DIR", target)
        .env("LOMO_GENERATED_ROOT", target.join("lomo"))
        .env("LOMO_REPORTS_DIR", root.join("reports"))
        .env_remove("LOMO_KOTLIN_BUILD_DIR")
        .env_remove("LOMO_BOLTFFI_SWEEP_MAX_SIZE")
        .env_remove("LOMO_CARGO_SWEEP_MAX_SIZE");
    cli
}
