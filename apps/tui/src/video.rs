//! Video posters run on the graphics worker. Only the host may hand the terminal to mpv.
use crate::{
    config::VideoPlayback,
    error::TuiError,
    graphics::{ImageRequest, TerminalImage, prepare_image},
    model::CancelToken,
    ops::TuiRuntime,
};
use ratatui_image::picker::ProtocolType;
use std::{
    fs,
    io::Seek,
    path::Path,
    process::{Command, Stdio},
    time::{Duration, Instant},
};

/// External playback keeps the configured player. Only explicit terminal mode
/// requests character rendering on terminals without Kitty or Sixel.
#[must_use]
pub const fn terminal_output(
    mode: VideoPlayback,
    protocol: Option<ProtocolType>,
) -> Option<&'static str> {
    match (mode, protocol) {
        (VideoPlayback::External, _) => None,
        (_, Some(ProtocolType::Kitty)) => Some("kitty"),
        (_, Some(ProtocolType::Sixel)) => Some("sixel"),
        (VideoPlayback::Terminal, _) => Some("tct"),
        (VideoPlayback::Auto, _) => None,
    }
}

#[derive(serde::Deserialize)]
struct Probe {
    streams: Vec<Dimensions>,
    format: Format,
}
#[derive(serde::Deserialize)]
struct Dimensions {
    width: u32,
    height: u32,
}
#[derive(serde::Deserialize)]
struct Format {
    duration: Option<String>,
}

impl Probe {
    fn label(&self, bytes: u64) -> Result<String, TuiError> {
        let size = self
            .streams
            .first()
            .ok_or_else(|| TuiError::io("no video stream"))?;
        let duration = match &self.format.duration {
            Some(raw) => {
                let (whole, _) = raw.split_once('.').unwrap_or((raw, ""));
                let seconds = whole
                    .parse::<u64>()
                    .map_err(|e| TuiError::io(format!("video duration: {e}")))?;
                format!("{}:{:02} · ", seconds / 60, seconds % 60)
            }
            None => String::new(),
        };
        let kib = bytes.div_ceil(1024);
        let length = if kib >= 1024 {
            format!("{} MiB", kib.div_ceil(1024))
        } else {
            format!("{kib} KiB")
        };
        Ok(format!(
            "{duration}{}×{} · {length}",
            size.width, size.height
        ))
    }
}

pub(crate) fn poster(
    runtime: &TuiRuntime,
    request: &ImageRequest,
    token: &CancelToken,
    mut source: fs::File,
) -> Result<TerminalImage, TuiError> {
    let (digest, bytes) = lomo_media::ContentDigest::stream_from_reader(&mut source)?;
    let key = runtime
        .paths
        .cache_dir
        .join(format!("attachment-{}", digest.as_str()));
    let metadata = key.with_extension("video-v1.json");
    let frame = key.with_extension("video-v1.jpg");
    let probe = cached_output(&metadata, &mut source, token, || {
        let mut cmd = Command::new("ffprobe");
        cmd.args([
            "-v",
            "error",
            "-protocol_whitelist",
            "fd",
            "-f",
            "mov",
            "-select_streams",
            "V:0",
            "-show_entries",
            "stream=width,height:format=duration",
            "-of",
            "json",
            "-i",
        ])
        .arg("fd:");
        cmd
    })?;
    let info: Probe =
        serde_json::from_slice(&probe).map_err(|e| TuiError::io(format!("ffprobe: {e}")))?;
    let label = info.label(bytes)?;
    let jpeg = cached_output(&frame, &mut source, token, || {
        let mut cmd = Command::new("ffmpeg");
        cmd.args([
            "-nostdin",
            "-v",
            "error",
            "-protocol_whitelist",
            "fd",
            "-threads",
            "1",
            "-f",
            "mov",
            "-i",
        ])
        .arg("fd:")
        .args([
            "-map",
            "0:V:0",
            "-frames:v",
            "1",
            "-vf",
            "scale=640:640:force_original_aspect_ratio=decrease",
            "-threads",
            "1",
            "-c:v",
            "mjpeg",
            "-f",
            "image2pipe",
            "pipe:1",
        ]);
        cmd
    })?;
    let mut image = prepare_image(&jpeg, request.columns, request.rows, &request.picker, token)?;
    image.video_label = Some(label);
    Ok(image)
}

// Redirect stdout to the private temporary file so a full pipe can never stall cancellation.
fn cached_output(
    path: &Path,
    source: &mut fs::File,
    token: &CancelToken,
    command: impl FnOnce() -> Command,
) -> Result<Vec<u8>, TuiError> {
    if token.is_cancelled() {
        return Err(TuiError::io("video preview cancelled"));
    }
    if !path.try_exists()? {
        // fd: gives the decoder seekable input without passing it a workspace path.
        source.rewind()?;
        crate::drafts::atomic_write_with(path, |file| {
            let mut cmd = command();
            let tool = cmd.get_program().to_string_lossy().into_owned();
            let mut child = cmd
                .stdin(source.try_clone()?)
                .stdout(file.try_clone()?)
                .stderr(Stdio::null())
                .spawn()
                .map_err(|e| TuiError::io(format!("{tool}: {e}")))?;
            let start = Instant::now();
            loop {
                if let Some(status) = child.try_wait()? {
                    if status.success() && file.metadata()?.len() > 0 {
                        return Ok(());
                    }
                    return Err(TuiError::io(format!("{tool}: no video preview ({status})")));
                }
                if token.is_cancelled() || start.elapsed() > Duration::from_secs(10) {
                    child.kill()?;
                    child.wait()?;
                    return Err(TuiError::io(format!(
                        "{tool}: preview cancelled or timed out"
                    )));
                }
                std::thread::sleep(Duration::from_millis(25));
            }
        })?;
    }
    if path.metadata()?.len() > 2 * 1024 * 1024 {
        return Err(TuiError::io("video preview exceeds 2 MiB"));
    }
    Ok(fs::read(path)?)
}
