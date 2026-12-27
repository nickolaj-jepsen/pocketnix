//! The video bridge: the guest side of docs/video-protocol.md. It serves one stream at a time from
//! a headless desktop in its own unit, capturing over Wayland, encoding with x264 and injecting
//! input through the virtual pointer and keyboard. The agent hands streams to its socket.

mod bridge;
// The helper decodes what the bridge encodes.
#[allow(dead_code)]
mod contact;
mod desktop;
mod encoder;
mod handover;
mod input_queue;
mod keyboard;
mod proto;
mod stream;
mod touch;
mod wl;
mod wl_dispatch;

use anyhow::{Context, Result, bail};
use std::path::PathBuf;

use crate::stream::{Cmd, Cmds};

const USAGE: &str = "usage: pocketnix-video --systemctl PATH --desktop-unit NAME --desktop-env PATH --input-ready PATH \
    [--touch-socket PATH]\n\
    Socket-activated: the socket the agent hands streams to is the one systemd passes. Touch is \
    pocketnix-touch's, at --touch-socket.";

fn options() -> Result<desktop::Options> {
    let (mut systemctl, mut unit, mut env_file, mut input_ready, mut touch_socket) = (None, None, None, None, None);
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        let slot = match arg.as_str() {
            "--systemctl" => &mut systemctl,
            "--desktop-unit" => &mut unit,
            "--desktop-env" => &mut env_file,
            "--input-ready" => &mut input_ready,
            "--touch-socket" => &mut touch_socket,
            _ => bail!("unknown argument {arg}\n{USAGE}"),
        };
        *slot = Some(args.next().with_context(|| format!("{arg} takes a value"))?);
    }
    let (Some(systemctl), Some(unit), Some(env_file), Some(input_ready)) = (systemctl, unit, env_file, input_ready)
    else {
        bail!("{USAGE}");
    };
    Ok(desktop::Options {
        systemctl: systemctl.into(),
        unit,
        env_file: env_file.into(),
        input_ready: PathBuf::from(input_ready),
        touch_socket: touch_socket.map(PathBuf::from),
    })
}

fn main() -> Result<()> {
    let options = options()?;
    let listener = handover::activated_listener()?;
    let (cmds, rx, wake) = Cmds::new()?;
    let takes = cmds.clone();
    std::thread::Builder::new()
        .name("handover".into())
        .spawn(move || handover::serve(listener, |fd, hello| takes.send(Cmd::NewStream(fd, hello))))?;
    bridge::Bridge::new(options, cmds, rx, wake).run()
}
