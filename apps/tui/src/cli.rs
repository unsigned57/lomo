use std::path::PathBuf;

use clap::{CommandFactory, Parser, ValueEnum, error::ErrorKind};
use clap_complete::Shell;

use crate::error::TuiError;

/// CLI verbs. Unknown flags fail closed.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum CliAction {
    Help,
    Version,
    Completions(Shell),
    WorkspaceLayout {
        workspace_override: Option<PathBuf>,
        action: WorkspaceLayoutAction,
    },
    BackupVolumes {
        workspace_override: Option<PathBuf>,
        destination: PathBuf,
        previous: Option<PathBuf>,
        sealed_years: Vec<u16>,
        compress_text: bool,
    },
    RestoreVolumes {
        archive: PathBuf,
        destination: PathBuf,
        with_history: bool,
    },
    Run {
        workspace_override: Option<PathBuf>,
        open_restored: bool,
    },
}

/// The key table embedded in `--help` is rendered straight from
/// `KEY_BINDINGS` — the same rows `command_from_key` dispatches on — so an
/// advertised key can never drift from a bound key (E-16).
#[derive(Parser)]
#[command(
    name = "lomo",
    version,
    about = "Terminal UI for a Lomo workspace",
    after_help = crate::event::keys_help()
)]
struct Cli {
    /// Workspace directory to bind for this run; on first run the setup wizard proposes it (only written once you confirm).
    workspace: Option<PathBuf>,
    /// Print shell completions to stdout.
    #[arg(long, value_name = "SHELL")]
    generate_completions: Option<CompletionShell>,
    /// Inspect the workspace layout or move an existing library to sharded directories.
    #[arg(long, value_name = "ACTION", conflicts_with = "generate_completions")]
    workspace_layout: Option<WorkspaceLayoutAction>,
    /// Write a new directory containing annual PAX archive volumes.
    #[arg(long, value_name = "DIRECTORY", conflicts_with_all = ["generate_completions", "workspace_layout", "restore_volumes"])]
    backup_volumes: Option<PathBuf>,
    /// Reuse sealed volumes from an existing archive directory.
    #[arg(long, value_name = "DIRECTORY", requires_all = ["backup_volumes", "sealed_year"])]
    previous_backup: Option<PathBuf>,
    /// Keep this year as captured in the previous backup. Repeat for multiple years.
    #[arg(long, value_name = "YEAR", requires = "previous_backup", value_parser = clap::value_parser!(u16).range(1..=9999))]
    sealed_year: Vec<u16>,
    /// Store Markdown and the control snapshot in separate Zstandard volumes.
    #[arg(long, requires = "backup_volumes")]
    compress_text: bool,
    /// Restore annual PAX volumes to the new workspace directory given as the positional argument.
    #[arg(long, value_name = "DIRECTORY", conflicts_with_all = ["generate_completions", "workspace_layout"], requires = "workspace")]
    restore_volumes: Option<PathBuf>,
    /// Restore notes and media in workspace/ and their private history in private/.
    #[arg(long, requires = "restore_volumes")]
    with_history: bool,
    /// Open a complete restore directory with its recovered history.
    #[arg(long, requires = "workspace", conflicts_with_all = ["generate_completions", "workspace_layout", "backup_volumes", "restore_volumes"])]
    open_restored: bool,
}

/// An explicit workspace layout maintenance command.
#[derive(Clone, Copy, Debug, Eq, PartialEq, ValueEnum)]
pub enum WorkspaceLayoutAction {
    Status,
    Migrate,
}

/// Shells we ship completions for. Restricting at parse time keeps `--help`
/// honest: unsupported `clap_complete` shells are rejected as invalid values.
#[derive(Clone, Copy, Debug, Eq, PartialEq, ValueEnum)]
enum CompletionShell {
    Bash,
    Zsh,
    Fish,
    #[value(name = "powershell")]
    PowerShell,
}

impl From<CompletionShell> for Shell {
    fn from(shell: CompletionShell) -> Self {
        match shell {
            CompletionShell::Bash => Self::Bash,
            CompletionShell::Zsh => Self::Zsh,
            CompletionShell::Fish => Self::Fish,
            CompletionShell::PowerShell => Self::PowerShell,
        }
    }
}

/// Parses argv including the binary name.
///
/// # Errors
/// Unknown flags, extra positionals, or unsupported shells.
pub fn parse_cli(args: impl IntoIterator<Item = String>) -> Result<CliAction, TuiError> {
    match Cli::try_parse_from(args) {
        Ok(cli) if cli.backup_volumes.is_some() || cli.restore_volumes.is_some() => {
            if let Some(destination) = cli.backup_volumes {
                Ok(CliAction::BackupVolumes {
                    workspace_override: cli.workspace,
                    destination,
                    previous: cli.previous_backup,
                    sealed_years: cli.sealed_year,
                    compress_text: cli.compress_text,
                })
            } else if let (Some(archive), Some(destination)) = (cli.restore_volumes, cli.workspace)
            {
                Ok(CliAction::RestoreVolumes {
                    archive,
                    destination,
                    with_history: cli.with_history,
                })
            } else {
                Err(TuiError::config(
                    "provide the destination workspace for restore",
                ))
            }
        }
        Ok(cli) => match (cli.generate_completions, cli.workspace_layout) {
            (Some(shell), _) => Ok(CliAction::Completions(shell.into())),
            (None, Some(action)) => Ok(CliAction::WorkspaceLayout {
                workspace_override: cli.workspace,
                action,
            }),
            (None, None) => Ok(CliAction::Run {
                workspace_override: cli.workspace,
                open_restored: cli.open_restored,
            }),
        },
        Err(error) => {
            if error.kind() == ErrorKind::DisplayHelp {
                Ok(CliAction::Help)
            } else if error.kind() == ErrorKind::DisplayVersion {
                Ok(CliAction::Version)
            } else {
                Err(TuiError::config(error.render().to_string()))
            }
        }
    }
}

/// Renders `--help` output: usage, flags, and the key table.
#[must_use]
pub fn render_help() -> String {
    Cli::command().render_long_help().to_string()
}

/// The clap command definition used for shell completion generation.
#[must_use]
pub fn command() -> clap::Command {
    Cli::command()
}
