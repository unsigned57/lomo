use lomo_tui::{
    cli::{self, CliAction, WorkspaceLayoutAction},
    config::{ConfigProbe, probe_config},
    crash::install_panic_hook,
    error::TuiError,
    logging::init_logging,
    model::AppModel,
    ops::{BootstrapSpec, LaunchConfig, RuntimeSlot, SetupSpec, TuiRuntime, open_runtime},
    xdg::{HostDirs, env_nonempty, resolve_paths},
};
use std::{
    collections::BTreeMap,
    io::{self, Write},
    path::{Path, PathBuf},
    sync::Arc,
};

fn main() -> Result<(), TuiError> {
    match cli::parse_cli(std::env::args())? {
        CliAction::Help => {
            writeln!(io::stdout(), "{}", cli::render_help())?;
            Ok(())
        }
        CliAction::Version => {
            writeln!(io::stdout(), "lomo {}", env!("CARGO_PKG_VERSION"))?;
            Ok(())
        }
        CliAction::Completions(shell) => {
            clap_complete::generate(shell, &mut cli::command(), "lomo", &mut io::stdout());
            Ok(())
        }
        CliAction::WorkspaceLayout {
            workspace_override,
            action,
        } => {
            let runtime = open_configured_runtime(
                workspace_override.as_deref(),
                "finish workspace setup before running layout maintenance",
            )?;
            if action == WorkspaceLayoutAction::Migrate {
                runtime.session.migrate_workspace_layout(
                    lomo_application::WorkspaceLayoutDestination::Direct(&runtime.workspace),
                )?;
            }
            let health = runtime.session.workspace_layout_health()?;
            writeln!(
                io::stdout(),
                "{}  root journals {}  flat images {}",
                health.mode.token(),
                health.root_journals,
                health.flat_images
            )?;
            if health.should_migrate() {
                writeln!(
                    io::stdout(),
                    "Run lomo --workspace-layout migrate to shard this library."
                )?;
            }
            Ok(())
        }
        CliAction::BackupVolumes {
            workspace_override,
            destination,
            previous,
            sealed_years,
            compress_text,
        } => backup_volumes(
            workspace_override.as_deref(),
            &destination,
            previous.as_deref(),
            &sealed_years,
            compress_text,
        ),
        CliAction::RestoreVolumes {
            archive,
            destination,
            with_history,
        } => {
            let entries = if with_history {
                lomo_application::restore_archive_volumes_with_control(&archive, &destination)?
            } else {
                lomo_application::restore_archive_volumes(&archive, &destination)?
            };
            writeln!(
                io::stdout(),
                "Restored {entries} files to {}",
                destination.display()
            )?;
            Ok(())
        }
        CliAction::Run {
            workspace_override,
            open_restored,
        } => run_terminal(workspace_override, open_restored),
    }
}

fn run_terminal(workspace_override: Option<PathBuf>, open_restored: bool) -> Result<(), TuiError> {
    let (paths, workspace_override) = if open_restored {
        let bundle = workspace_override
            .ok_or_else(|| TuiError::config("provide the complete restore directory"))?;
        let (paths, workspace) = lomo_tui::xdg::restored_workspace_paths(&bundle)?;
        (paths, Some(workspace))
    } else {
        (resolve_paths(&HostDirs::detect())?, workspace_override)
    };
    install_panic_hook(paths.state_dir.clone());
    let _log_guard = init_logging(&paths.state_dir, env_nonempty("LOMO_LOG").as_deref());
    tracing::info!(version = env!("CARGO_PKG_VERSION"), "lomo starting");
    // An explicitly opened restore initializes its own config. Other
    // first runs still collect confirmation in the setup wizard.
    let launch = match probe_config(&paths, workspace_override.as_deref())? {
        ConfigProbe::Ready { config, .. } => LaunchConfig::Ready(config),
        ConfigProbe::FirstRun { file, proposal } if open_restored => {
            let config =
                lomo_tui::config::AppConfig::for_workspace(proposal.workspace, proposal.time_zone);
            lomo_tui::config::mint_config(&file, &config)?;
            LaunchConfig::Ready(config)
        }
        ConfigProbe::FirstRun { file, proposal } => {
            LaunchConfig::Setup(SetupSpec { file, proposal })
        }
    };
    // Terminal capabilities are queried from the terminal itself by
    // the graphics probe inside `host::run`; env here only gates the
    // conservative feature enables (mouse/paste/focus escapes).
    let env: BTreeMap<String, String> = std::iter::once("TERM")
        .filter_map(|key| env_nonempty(key).map(|value| (key.to_owned(), value)))
        .collect();
    let (columns, rows) = crossterm::terminal::size()?;
    let mut model = AppModel::new(columns, rows);
    // The workspace opens on an effect lane, not here: the UI loop
    // draws the Loading shell until the retained or rebuilt view is ready.
    let spec = BootstrapSpec {
        paths,
        launch,
        width: columns,
        height: rows,
    };
    lomo_tui::host::run(
        &Arc::new(RuntimeSlot::opening()),
        &spec,
        &mut model,
        lomo_tui::host::TerminalCapabilities::detect(&env),
    )
}

fn backup_volumes(
    workspace_override: Option<&Path>,
    destination: &Path,
    previous: Option<&Path>,
    sealed_years: &[u16],
    compress_text: bool,
) -> Result<(), TuiError> {
    let runtime = open_configured_runtime(
        workspace_override,
        "finish workspace setup before exporting an archive",
    )?;
    let sealed = previous.map(|path| (path, sealed_years));
    let entries = runtime.session.export_archive_volumes(
        destination,
        sealed,
        lomo_application::archive_cmd::ArchiveVolumeSource::BoundFile(&|path| {
            runtime.open_workspace_file(path)
        }),
        compress_text,
    )?;
    writeln!(
        io::stdout(),
        "Archived {entries} files to {}",
        destination.display(),
    )?;
    Ok(())
}

fn open_configured_runtime(
    workspace_override: Option<&Path>,
    setup_message: &str,
) -> Result<TuiRuntime, TuiError> {
    let paths = resolve_paths(&HostDirs::detect())?;
    let ConfigProbe::Ready { config, .. } = probe_config(&paths, workspace_override)? else {
        return Err(TuiError::config(setup_message));
    };
    open_runtime(paths, config)
}
