//! Behavior Contract
//! Capability: config parsing, XDG path isolation, CLI flags, and first-run config mint.
//! Scenarios: missing workspace fails; editor absence is allowed until edit time; runtime dir is
//! required; missing `config.toml` is minted once from CLI override or `$HOME/Notes`.
//! Observable outcomes: parsed `AppConfig`, persisted `config.toml` bytes, `RuntimePaths`, `CliAction`.
//! TDD proof: first-run used to fail closed on a missing config file.
//! Excludes: writing a real `$HOME` config from this process; overwriting an existing file.

#[cfg(test)]
#[expect(clippy::expect_used, reason = "contract tests fail closed on config")]
mod tests {
    use std::path::{Path, PathBuf};

    use lomo_tui::cli::{CliAction, parse_cli};
    use lomo_tui::config::{AppConfig, ConfigProbe, mint_config, parse_config_toml, probe_config};
    use lomo_tui::error::TuiError;
    use lomo_tui::xdg::{HostDirs, RuntimePaths, resolve_paths};
    use tempfile::tempdir;

    /// The `dirs` output for a Linux user with the given `home`: `dirs` merges
    /// every XDG default off the profile, so a resolvable home implies the
    /// config/state/cache bases. `runtime`/`data` stay explicit.
    #[cfg(all(unix, not(target_os = "macos")))]
    fn host(home: Option<&str>, runtime: Option<&str>, data: Option<&str>) -> HostDirs {
        let home = home.map(PathBuf::from);
        HostDirs {
            config: home.as_ref().map(|dir| dir.join(".config")),
            state: home.as_ref().map(|dir| dir.join(".local/state")),
            cache: home.as_ref().map(|dir| dir.join(".cache")),
            home,
            runtime: runtime.map(PathBuf::from),
            data: data.map(PathBuf::from),
            ..HostDirs::default()
        }
    }

    fn paths_in(dir: &Path, default_workspace: Option<PathBuf>) -> RuntimePaths {
        RuntimePaths {
            config_dir: dir.join("cfg"),
            capture_dir: dir.join("capture"),
            exchange_dir: dir.join("ex"),
            state_dir: dir.join("state"),
            cache_dir: dir.join("cache"),
            runtime_dir: dir.join("run"),
            home_dir: Some(dir.join("home")),
            default_workspace,
        }
    }

    #[test]
    fn incremental_archive_cli_requires_a_previous_backup_and_named_years() {
        let args = [
            "lomo",
            "--backup-volumes",
            "next",
            "--previous-backup",
            "old",
            "--sealed-year",
            "2023",
            "--sealed-year",
            "2024",
            "--compress-text",
        ];
        assert_eq!(
            parse_cli(args.map(str::to_owned)).expect("incremental backup"),
            CliAction::BackupVolumes {
                workspace_override: None,
                destination: "next".into(),
                previous: Some("old".into()),
                sealed_years: vec![2023, 2024],
                compress_text: true,
            },
        );
        assert!(matches!(
            parse_cli(
                ["lomo", "--backup-volumes", "next", "--sealed-year", "2023"].map(str::to_owned)
            ),
            Err(TuiError::Config { .. })
        ));
    }

    #[test]
    fn workspace_is_required_and_editor_may_be_absent() {
        let config = parse_config_toml(
            "workspace = \"/notes\"\ntime_zone = \"Asia/Shanghai\"\n",
            None,
            None,
        )
        .expect("parse");
        assert_eq!(config.workspace, Path::new("/notes"));
        assert_eq!(config.time_zone, "Asia/Shanghai");
        assert!(config.editor.is_none());
        #[cfg(all(unix, not(target_os = "macos")))]
        assert_eq!(config.player, vec!["xdg-open".to_owned()]);
        #[cfg(target_os = "macos")]
        assert_eq!(config.player, vec!["open".to_owned()]);
        #[cfg(target_os = "windows")]
        assert_eq!(
            config.player,
            vec![
                "powershell".to_owned(),
                "-NoProfile".to_owned(),
                "-Command".to_owned(),
                "Start-Process".to_owned()
            ]
        );
        let error = parse_config_toml("workspace = \"\"\n", None, None).expect_err("empty");
        assert!(matches!(error, TuiError::Config { .. }));
    }

    #[test]
    fn cli_help_and_workspace_override() {
        assert_eq!(
            parse_cli(["lomo".to_owned(), "--help".to_owned()]).expect("help"),
            CliAction::Help
        );
        match parse_cli(["lomo".to_owned(), "/tmp/ws".to_owned()]).expect("run") {
            CliAction::Run {
                workspace_override,
                open_restored,
            } => {
                assert_eq!(workspace_override, Some(PathBuf::from("/tmp/ws")));
                assert!(!open_restored);
            }
            CliAction::Help
            | CliAction::Version
            | CliAction::Completions(_)
            | CliAction::WorkspaceLayout { .. }
            | CliAction::BackupVolumes { .. }
            | CliAction::RestoreVolumes { .. } => {
                panic!("expected run action")
            }
        }
        let unknown = parse_cli(["lomo".to_owned(), "--nope".to_owned()]).expect_err("unknown");
        assert!(matches!(unknown, TuiError::Config { .. }));
        assert_eq!(
            parse_cli(["lomo".to_owned(), "--version".to_owned()]).expect("version"),
            CliAction::Version
        );
        match parse_cli(["lomo".to_owned()]).expect("default run") {
            CliAction::Run {
                workspace_override,
                open_restored,
            } => {
                assert!(workspace_override.is_none());
                assert!(!open_restored);
            }
            CliAction::Help
            | CliAction::Version
            | CliAction::Completions(_)
            | CliAction::WorkspaceLayout { .. }
            | CliAction::BackupVolumes { .. }
            | CliAction::RestoreVolumes { .. } => {
                panic!("expected default run")
            }
        }
        let extra = parse_cli(["lomo".to_owned(), "/tmp/ws".to_owned(), "more".to_owned()])
            .expect_err("extra");
        assert!(matches!(extra, TuiError::Config { .. }));
    }

    #[test]
    fn cli_restores_and_opens_the_bundle_with_its_history() {
        assert_eq!(
            parse_cli(
                [
                    "lomo",
                    "--restore-volumes",
                    "/archives/backup",
                    "/restored",
                    "--with-history"
                ]
                .map(str::to_owned)
            )
            .expect("restore command"),
            CliAction::RestoreVolumes {
                archive: PathBuf::from("/archives/backup"),
                destination: PathBuf::from("/restored"),
                with_history: true,
            }
        );
        assert_eq!(
            parse_cli(["lomo", "--open-restored", "/restored"].map(str::to_owned)).expect("open"),
            CliAction::Run {
                workspace_override: Some(PathBuf::from("/restored")),
                open_restored: true,
            }
        );
        let missing_archive = parse_cli(["lomo", "--with-history", "/restored"].map(str::to_owned))
            .expect_err("archive path required");
        assert!(matches!(missing_archive, TuiError::Config { .. }));
        let missing_bundle = parse_cli(["lomo", "--open-restored"].map(str::to_owned))
            .expect_err("bundle path required");
        assert!(matches!(missing_bundle, TuiError::Config { .. }));
    }

    #[test]
    fn cli_generates_shell_completions() {
        match parse_cli([
            "lomo".to_owned(),
            "--generate-completions".to_owned(),
            "bash".to_owned(),
        ])
        .expect("completions")
        {
            CliAction::Completions(shell) => {
                assert_eq!(shell, clap_complete::Shell::Bash);
            }
            CliAction::Help
            | CliAction::Version
            | CliAction::Run { .. }
            | CliAction::WorkspaceLayout { .. }
            | CliAction::BackupVolumes { .. }
            | CliAction::RestoreVolumes { .. } => {
                panic!("expected completions action")
            }
        }
        let missing = parse_cli(["lomo".to_owned(), "--generate-completions".to_owned()])
            .expect_err("missing shell");
        assert!(matches!(missing, TuiError::Config { .. }));
        match parse_cli([
            "lomo".to_owned(),
            "--generate-completions".to_owned(),
            "powershell".to_owned(),
        ])
        .expect("powershell completions")
        {
            CliAction::Completions(shell) => {
                assert_eq!(shell, clap_complete::Shell::PowerShell);
            }
            CliAction::Help
            | CliAction::Version
            | CliAction::Run { .. }
            | CliAction::WorkspaceLayout { .. }
            | CliAction::BackupVolumes { .. }
            | CliAction::RestoreVolumes { .. } => {
                panic!("expected completions action")
            }
        }
        let bogus = parse_cli([
            "lomo".to_owned(),
            "--generate-completions".to_owned(),
            "tcsh".to_owned(),
        ])
        .expect_err("unsupported shell");
        assert!(matches!(bogus, TuiError::Config { .. }));
        let help = lomo_tui::cli::render_help();
        assert!(help.contains("--generate-completions"));
        assert!(help.contains("Keys:"), "help keeps the key table: {help}");
    }

    /// Host-provided bases resolve as `<base>/lomo` on every supported
    /// platform; only the platform *defaults* the bases carry differ.
    #[test]
    fn layout_migration_requires_the_explicit_maintenance_action() {
        let action = parse_cli(["lomo", "--workspace-layout", "migrate"].map(str::to_owned))
            .expect("layout action");
        assert!(matches!(
            action,
            CliAction::WorkspaceLayout {
                action: lomo_tui::cli::WorkspaceLayoutAction::Migrate,
                ..
            }
        ));
    }

    #[test]
    fn provided_host_dirs_resolve_everywhere() {
        let paths = resolve_paths(&HostDirs {
            home: Some(PathBuf::from("/home/u")),
            config: Some(PathBuf::from("/cfg")),
            state: Some(PathBuf::from("/state")),
            cache: Some(PathBuf::from("/cache")),
            runtime: Some(PathBuf::from("/run/user/1")),
            ..HostDirs::default()
        })
        .expect("paths");
        assert_eq!(paths.config_dir, Path::new("/cfg/lomo"));
        assert_eq!(paths.capture_dir, Path::new("/state/lomo/capture"));
        assert_eq!(paths.runtime_dir, Path::new("/run/user/1/lomo"));
        assert_eq!(
            paths.default_workspace.as_deref(),
            Some(Path::new("/home/u/Notes"))
        );
        let data_fallback = resolve_paths(&HostDirs {
            config: Some(PathBuf::from("/cfg")),
            state: Some(PathBuf::from("/state")),
            cache: Some(PathBuf::from("/cache")),
            runtime: Some(PathBuf::from("/run/user/1")),
            data: Some(PathBuf::from("/data")),
            ..HostDirs::default()
        })
        .expect("data fallback");
        assert_eq!(
            data_fallback.default_workspace.as_deref(),
            Some(Path::new("/data/lomo/notes"))
        );
        let no_mint = resolve_paths(&HostDirs {
            config: Some(PathBuf::from("/cfg")),
            state: Some(PathBuf::from("/state")),
            cache: Some(PathBuf::from("/cache")),
            runtime: Some(PathBuf::from("/run/user/1")),
            ..HostDirs::default()
        })
        .expect("host dirs without home");
        assert!(no_mint.default_workspace.is_none());
    }

    /// Linux/Unix: host bases resolve to `<base>/lomo` and a missing runtime
    /// base fails closed — there is no portable runtime fallback.
    #[cfg(all(unix, not(target_os = "macos")))]
    #[test]
    fn unix_bases_resolve_and_runtime_required() {
        let error = resolve_paths(&host(Some("/home/u"), None, None)).expect_err("runtime");
        assert_eq!(error, TuiError::MissingRuntimeDir);
        let merged =
            resolve_paths(&host(Some("/home/u"), Some("/run/user/1"), None)).expect("merged bases");
        assert_eq!(merged.config_dir, Path::new("/home/u/.config/lomo"));
        assert_eq!(merged.state_dir, Path::new("/home/u/.local/state/lomo"));
        assert_eq!(merged.cache_dir, Path::new("/home/u/.cache/lomo"));
        let missing_config =
            resolve_paths(&host(None, Some("/run/user/1"), None)).expect_err("no config base");
        assert!(matches!(missing_config, TuiError::Config { .. }));
    }

    /// macOS: the state base falls back to `~/Library/Application Support` and
    /// the runtime dir to a private `run` dir because macOS provides none.
    #[cfg(target_os = "macos")]
    #[test]
    fn macos_bases_resolve_with_library_fallbacks() {
        let paths = resolve_paths(&HostDirs {
            home: Some(PathBuf::from("/Users/u")),
            config: Some(PathBuf::from("/Users/u/Library/Application Support")),
            state: None,
            cache: Some(PathBuf::from("/Users/u/Library/Caches")),
            runtime: None,
            ..HostDirs::default()
        })
        .expect("macos paths");
        let app_support = Path::new("/Users/u/Library/Application Support/lomo");
        assert_eq!(paths.config_dir, app_support);
        assert_eq!(paths.state_dir, app_support);
        assert_eq!(paths.cache_dir, Path::new("/Users/u/Library/Caches/lomo"));
        assert_eq!(paths.runtime_dir, app_support.join("run"));
        // An explicit runtime base still wins.
        let explicit = resolve_paths(&HostDirs {
            home: Some(PathBuf::from("/Users/u")),
            config: Some(PathBuf::from("/Users/u/Library/Application Support")),
            cache: Some(PathBuf::from("/Users/u/Library/Caches")),
            runtime: Some(PathBuf::from("/tmp/run")),
            ..HostDirs::default()
        })
        .expect("explicit");
        assert_eq!(explicit.runtime_dir, Path::new("/tmp/run/lomo"));
    }

    /// Windows: the roaming config base carries config while the local base
    /// carries state/cache/runtime; there is no runtime env to require.
    #[cfg(windows)]
    #[test]
    fn windows_bases_resolve_with_local_fallbacks() {
        let paths = resolve_paths(&HostDirs {
            home: Some(PathBuf::from("C:\\Users\\u")),
            config: Some(PathBuf::from("C:\\Users\\u\\AppData\\Roaming")),
            data_local: Some(PathBuf::from("C:\\Users\\u\\AppData\\Local")),
            cache: Some(PathBuf::from("C:\\Users\\u\\AppData\\Local")),
            ..HostDirs::default()
        })
        .expect("windows paths");
        assert_eq!(
            paths.config_dir,
            Path::new("C:\\Users\\u\\AppData\\Roaming\\lomo")
        );
        assert_eq!(
            paths.state_dir,
            Path::new("C:\\Users\\u\\AppData\\Local\\lomo")
        );
        assert_eq!(
            paths.cache_dir,
            Path::new("C:\\Users\\u\\AppData\\Local\\lomo\\cache")
        );
        assert_eq!(
            paths.runtime_dir,
            Path::new("C:\\Users\\u\\AppData\\Local\\lomo\\run")
        );
        assert_eq!(
            paths.default_workspace.as_deref(),
            Some(Path::new("C:\\Users\\u\\Notes"))
        );
        let missing = resolve_paths(&HostDirs::default()).expect_err("no config base");
        assert!(matches!(missing, TuiError::Config { .. }));
    }

    /// The wizard's confirmed config built straight from a probe proposal —
    /// the same shape `confirm_setup` mints after user confirmation.
    fn mintable(proposal: &lomo_tui::config::ConfigProposal) -> AppConfig {
        AppConfig {
            media_dir: proposal.workspace.join("media"),
            workspace: proposal.workspace.clone(),
            time_zone: proposal.time_zone.clone(),
            date_format: lomo_application::calendar::DateFormat::default(),
            editor: None,
            player: lomo_tui::config::default_player(),
        }
    }

    #[test]
    fn probe_reads_toml_and_applies_workspace_override() {
        let dir = tempdir().expect("tmp");
        let paths = paths_in(dir.path(), None);
        std::fs::create_dir_all(&paths.config_dir).expect("cfg");
        std::fs::write(
            paths.config_dir.join("config.toml"),
            "workspace = \"/notes\"\neditor = [\"kak\", \"-e\"]\nplayer = [\"mpv\"]\n",
        )
        .expect("write");
        let ConfigProbe::Ready { config: loaded, .. } =
            probe_config(&paths, Some(Path::new("/override"))).expect("load")
        else {
            panic!("an existing config.toml must probe Ready")
        };
        assert_eq!(loaded.workspace, Path::new("/override"));
        assert_eq!(
            loaded.editor.as_deref(),
            Some(&["kak".to_owned(), "-e".to_owned()][..])
        );
        let helix = parse_config_toml("workspace = \"/n\"\neditor = \"helix\"\n", None, None)
            .expect("prog");
        assert_eq!(helix.editor, Some(vec!["helix".to_owned()]));
        // An explicitly empty command spec fails closed — `editor` is omitted
        // for the $VISUAL/$EDITOR fallback, never blanked into silence.
        parse_config_toml("workspace = \"/n\"\neditor = \"\"\n", None, None)
            .expect_err("empty editor spec must be a config error");
        let invalid = parse_config_toml("not toml", None, None).expect_err("toml");
        assert!(matches!(invalid, TuiError::Config { .. }));
        assert!(
            TuiError::EditorNotConfigured
                .to_string()
                .contains("vim is not assumed")
        );
        assert!(
            TuiError::from(std::io::Error::other("pipe"))
                .to_string()
                .contains("io:")
        );
        let persisted =
            std::fs::read_to_string(paths.config_dir.join("config.toml")).expect("read");
        assert!(
            persisted.contains("/notes"),
            "existing config must not be rewritten on override: {persisted}"
        );
    }

    #[test]
    fn first_run_probe_proposes_then_confirmation_mints() {
        let dir = tempdir().expect("tmp");
        let notes = dir.path().join("Notes");
        let paths = paths_in(dir.path(), Some(notes.clone()));
        let ConfigProbe::FirstRun { file, proposal } =
            probe_config(&paths, None).expect("first run probe")
        else {
            panic!("a missing config.toml must probe FirstRun")
        };
        assert_eq!(proposal.workspace, notes);
        assert!(
            !file.exists() && !notes.exists(),
            "probing must not write the config or create the workspace"
        );
        mint_config(&file, &mintable(&proposal)).expect("confirmed mint");
        let persisted = std::fs::read_to_string(&file).expect("minted");
        assert!(
            persisted.contains(&notes.display().to_string()),
            "minted config must bind the default workspace: {persisted}"
        );
        assert!(
            persisted.contains("time_zone"),
            "minted config must be complete: {persisted}"
        );
        let ConfigProbe::Ready { config: again, .. } =
            probe_config(&paths, None).expect("second probe")
        else {
            panic!("a minted config must probe Ready")
        };
        assert_eq!(again.workspace, notes);
        let second = std::fs::read_to_string(&file).expect("stable");
        assert_eq!(
            persisted, second,
            "re-probing must not rewrite a valid minted file"
        );
    }

    #[test]
    fn first_run_mint_binds_the_cli_workspace() {
        let dir = tempdir().expect("tmp");
        let vault = dir.path().join("vault");
        let unused_default = dir.path().join("Notes");
        let paths = paths_in(dir.path(), Some(unused_default));
        let ConfigProbe::FirstRun { file, proposal } =
            probe_config(&paths, Some(&vault)).expect("cli first run")
        else {
            panic!("a missing config.toml must probe FirstRun")
        };
        assert_eq!(proposal.workspace, vault);
        mint_config(&file, &mintable(&proposal)).expect("confirmed mint");
        let persisted = std::fs::read_to_string(&file).expect("minted");
        assert!(
            persisted.contains(&vault.display().to_string()),
            "CLI workspace must be persisted: {persisted}"
        );
        assert!(
            !persisted.contains("Notes"),
            "default home Notes must not win over CLI: {persisted}"
        );
    }

    #[test]
    fn first_run_without_a_proposable_workspace_fails_closed() {
        let dir = tempdir().expect("tmp");
        let paths = paths_in(dir.path(), None);
        let error = probe_config(&paths, None).expect_err("no proposal");
        assert!(matches!(error, TuiError::Config { .. }));
        assert!(
            !paths.config_dir.join("config.toml").exists(),
            "must not write a placeholder config without a workspace binding"
        );
    }
    #[test]
    fn workspace_paths_normalize_home_and_reject_relative() {
        let home = Path::new("/home/u");
        let expanded =
            parse_config_toml("workspace = \"~/notes\"", None, Some(home)).expect("tilde expands");
        assert_eq!(expanded.workspace, Path::new("/home/u/notes"));
        let bare = parse_config_toml("workspace = \"~\"", None, Some(home))
            .expect("bare tilde is the home root");
        assert_eq!(bare.workspace, home);
        let override_expanded = parse_config_toml(
            "workspace = \"/ignored\"",
            Some(Path::new("~/vault")),
            Some(home),
        )
        .expect("override expands");
        assert_eq!(override_expanded.workspace, Path::new("/home/u/vault"));
        for (raw, label) in [
            ("workspace = \"~/notes\"", "tilde without a home"),
            ("workspace = \"notes/rel\"", "relative path"),
            ("workspace = \"./rel\"", "dot-relative path"),
            ("workspace = \"~root/notes\"", "other user's tilde"),
        ] {
            let home_arg = if label == "tilde without a home" {
                None
            } else {
                Some(home)
            };
            assert!(
                parse_config_toml(raw, None, home_arg).is_err(),
                "{label} must be rejected"
            );
        }
        assert!(
            parse_config_toml(
                "workspace = \"/abs\"",
                Some(Path::new("rel/vault")),
                Some(home)
            )
            .is_err(),
            "a relative CLI override must be rejected"
        );
    }

    #[test]
    fn open_runtime_requires_an_existing_workspace() {
        let dir = tempdir().expect("tmp");
        let paths = paths_in(dir.path(), None);
        let config = AppConfig {
            workspace: dir.path().join("missing-notes"),
            media_dir: dir.path().join("missing-notes/media"),
            time_zone: "UTC".to_owned(),
            date_format: lomo_application::calendar::DateFormat::default(),
            editor: None,
            player: vec!["echo".to_owned()],
        };
        let missing = lomo_tui::ops::open_runtime(paths.clone(), config.clone())
            .map(|_| ())
            .expect_err("missing workspace must fail, not materialize");
        assert!(
            matches!(missing, TuiError::Config { .. }),
            "a missing workspace is a configuration error: {missing}"
        );
        assert!(
            !config.workspace.exists(),
            "opening must never create the workspace directory"
        );
        std::fs::create_dir_all(&config.workspace).expect("explicit library creation");
        lomo_tui::ops::open_runtime(paths, config).expect("an existing workspace opens");
    }

    #[test]
    fn first_run_mint_creates_the_new_workspace() {
        let dir = tempdir().expect("tmp");
        let notes = dir.path().join("NewLibrary");
        let paths = paths_in(dir.path(), Some(notes.clone()));
        let ConfigProbe::FirstRun { file, proposal } =
            probe_config(&paths, None).expect("first run probe")
        else {
            panic!("a missing config.toml must probe FirstRun")
        };
        assert!(
            !notes.exists(),
            "probing is a read: nothing is created before confirmation"
        );
        mint_config(&file, &mintable(&proposal)).expect("confirmed mint");
        assert!(
            notes.is_dir(),
            "creating a new library is the confirmed mint's side effect"
        );
    }
}
