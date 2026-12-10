//! The desktop's unit, which holds sway and every client it starts.

use anyhow::{Context, Result, bail};
use std::path::PathBuf;
use std::process::Command;

/// Where the desktop's unit is and what it says about itself.
pub struct Options {
    pub systemctl: PathBuf,
    pub unit: String,
    /// `WAYLAND_DISPLAY` and `POCKETNIX_DESKTOP_INSTANCE`, written before the unit is ready.
    pub env_file: PathBuf,
    /// Created once the input devices exist, for clients the default config starts after them.
    pub input_ready: PathBuf,
    /// The touch helper's socket; none for no touch.
    pub touch_socket: Option<PathBuf>,
}

/// A running desktop: its Wayland socket's name, and what's fixed for its lifetime.
pub struct Running {
    pub display: String,
    pub instance: String,
}

/// Starts the unit if it isn't running, and waits until it's ready.
pub fn start(o: &Options) -> Result<Running> {
    let out = Command::new(&o.systemctl).args(["--user", "start", &o.unit]).output().context("running systemctl")?;
    if !out.status.success() {
        bail!("{}: {}", o.unit, String::from_utf8_lossy(&out.stderr).trim());
    }
    let env = std::fs::read_to_string(&o.env_file).with_context(|| format!("reading {}", o.env_file.display()))?;
    parse_env(&env)
}

/// Stops the unit and its clients, and waits for that.
pub fn stop(o: &Options) {
    match Command::new(&o.systemctl).args(["--user", "stop", &o.unit]).status() {
        Ok(s) if s.success() => {}
        Ok(s) => eprintln!("stopping {}: {s}", o.unit),
        Err(e) => eprintln!("stopping {}: {e}", o.unit),
    }
}

fn parse_env(env: &str) -> Result<Running> {
    let var = |name: &str| {
        env.lines().find_map(|l| l.strip_prefix(name)?.strip_prefix('=')).filter(|v| !v.is_empty()).map(str::to_owned)
    };
    let (Some(display), Some(instance)) = (var("WAYLAND_DISPLAY"), var("POCKETNIX_DESKTOP_INSTANCE")) else {
        bail!("the desktop's environment file lacks a variable");
    };
    // It names a file in the runtime directory, and only that.
    if display.contains('/') {
        bail!("a Wayland display that's a path: {display}");
    }
    Ok(Running { display, instance })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_environment_file_gives_both_values() {
        let r = parse_env("WAYLAND_DISPLAY=wayland-2\nPOCKETNIX_DESKTOP_INSTANCE=abc\n").unwrap();
        assert_eq!(r.display, "wayland-2");
        assert_eq!(r.instance, "abc");
    }

    #[test]
    fn a_partial_environment_file_is_an_error() {
        assert!(parse_env("WAYLAND_DISPLAY=wayland-1\n").is_err());
        assert!(parse_env("WAYLAND_DISPLAY=\nPOCKETNIX_DESKTOP_INSTANCE=a\n").is_err());
        assert!(parse_env("WAYLAND_DISPLAY=../x\nPOCKETNIX_DESKTOP_INSTANCE=a\n").is_err());
    }
}
