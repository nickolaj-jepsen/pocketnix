//! Smithay protocol handler implementations and per-client state for [State].

use std::os::unix::net::UnixStream;
use std::sync::Mutex;
use std::time::Instant;

use smithay::input::Seat;
use smithay::input::SeatHandler;
use smithay::input::SeatState;
use smithay::input::pointer::CursorImageStatus;
use smithay::output::Output;
use smithay::reexports::wayland_protocols::xdg::decoration::zv1::server::zxdg_toplevel_decoration_v1::Mode as DecorationMode;
use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel;
use smithay::reexports::wayland_server::Client;
use smithay::reexports::wayland_server::Resource;
use smithay::reexports::wayland_server::backend::ClientData;
use smithay::reexports::wayland_server::backend::ClientId;
use smithay::reexports::wayland_server::backend::DisconnectReason;
use smithay::reexports::wayland_server::protocol::wl_buffer::WlBuffer;
use smithay::reexports::wayland_server::protocol::wl_output::WlOutput;
use smithay::reexports::wayland_server::protocol::wl_seat::WlSeat;
use smithay::reexports::wayland_server::protocol::wl_surface;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::Logical;
use smithay::utils::Rectangle;
use smithay::utils::Serial;
use smithay::utils::Size;
use smithay::wayland::buffer::BufferHandler;
use smithay::wayland::compositor;
use smithay::wayland::compositor::BufferAssignment;
use smithay::wayland::compositor::CompositorClientState;
use smithay::wayland::compositor::CompositorHandler;
use smithay::wayland::compositor::CompositorState;
use smithay::wayland::compositor::Damage;
use smithay::wayland::compositor::RectangleKind;
use smithay::wayland::compositor::RegionAttributes;
use smithay::wayland::compositor::SurfaceAttributes;
use smithay::wayland::fractional_scale::FractionalScaleHandler;
use smithay::wayland::output::OutputHandler;
use smithay::wayland::selection::SelectionHandler;
use smithay::wayland::selection::data_device::ClientDndGrabHandler;
use smithay::wayland::selection::data_device::DataDeviceHandler;
use smithay::wayland::selection::data_device::DataDeviceState;
use smithay::wayland::selection::data_device::ServerDndGrabHandler;
use smithay::wayland::selection::data_device::set_data_device_focus;
use smithay::wayland::selection::primary_selection::PrimarySelectionHandler;
use smithay::wayland::selection::primary_selection::PrimarySelectionState;
use smithay::wayland::selection::primary_selection::set_primary_focus;
use smithay::wayland::selection::{ext_data_control, wlr_data_control};
use smithay::wayland::shell::xdg::PopupSurface;
use smithay::wayland::shell::xdg::PositionerState;
use smithay::wayland::shell::xdg::ShellClient;
use smithay::wayland::shell::xdg::ToplevelSurface;
use smithay::wayland::shell::xdg::XdgShellHandler;
use smithay::wayland::shell::xdg::XdgShellState;
use smithay::wayland::shell::xdg::decoration::XdgDecorationHandler;
use smithay::wayland::shell::xdg::dialog::XdgDialogHandler;
use smithay::wayland::shm;
use smithay::wayland::shm::ShmHandler;
use smithay::wayland::shm::ShmState;
use smithay::wayland::tablet_manager::TabletSeatHandler;
use smithay::wayland::viewporter::ViewportCachedState;
use smithay::wayland::xdg_foreign::XdgForeignHandler;
use smithay::wayland::xdg_foreign::XdgForeignState;
use tracing::warn;

use crate::damage::Viewport;
use crate::damage::surface_damage_to_buffer;
use crate::popup::solve_in_toplevel;
use crate::protocol;
use crate::protocol::Rect;
use crate::state::State;
use crate::state::surface_id;
use crate::surface::PixelFormat;
use crate::surface::Surf;
use crate::surface::SurfCell;
use crate::surface::with_surf;
use crate::windows::Drag;

impl CompositorHandler for State {
    fn compositor_state(&mut self) -> &mut CompositorState {
        &mut self.compositor_state
    }

    fn client_compositor_state<'a>(&self, client: &'a Client) -> &'a CompositorClientState {
        &client.get_data::<ClientState>().unwrap().compositor_state
    }

    fn new_surface(&mut self, surface: &WlSurface) {
        let id = self.next_surface_id;
        self.next_surface_id = self.next_surface_id.checked_add(1).expect("surface ids exhausted");
        compositor::with_states(surface, |data| {
            data.data_map.insert_if_missing_threadsafe(|| SurfCell(Mutex::new(Surf::new(id))));
        });
    }

    fn commit(&mut self, surface: &WlSurface) {
        if let Some(toplevel) = self.toplevel(surface) {
            if !toplevel.is_initial_configure_sent() {
                self.initial_configure(&toplevel);
            }
        } else if let Some(popup) = self.popup(surface)
            && !popup.is_initial_configure_sent()
            && let Err(err) = popup.send_configure()
        {
            warn!("popup configure: {err}");
        }

        let mut took = None;
        let (removed, has_callbacks, entered, refused) = compositor::with_states(surface, |data| {
            let mut guard = data.cached_state.get::<SurfaceAttributes>();
            let attrs = guard.current();
            let buffer = attrs.buffer.take();
            let damage = std::mem::take(&mut attrs.damage);
            let callbacks = std::mem::take(&mut attrs.frame_callbacks);
            let scale = attrs.buffer_scale;
            let transform = attrs.buffer_transform.into();
            let opaque_region = attrs.opaque_region.clone();
            drop(guard);
            let viewport = {
                let mut guard = data.cached_state.get::<ViewportCachedState>();
                let current = guard.current();
                Viewport {
                    src: current.src,
                    dst: current.dst,
                }
            };
            with_surf(data, |s| {
                s.buffer_scale = scale;
                s.transform = transform;
                s.viewport = viewport;
                let mut removed = false;
                let mut refused = None;
                match buffer {
                    Some(BufferAssignment::NewBuffer(buffer)) => {
                        let start = Instant::now();
                        refused = take_buffer(s, &buffer, &damage).err();
                        buffer.release();
                        took = Some(start.elapsed());
                    }
                    Some(BufferAssignment::Removed) => {
                        s.remove_buffer();
                        removed = true;
                    }
                    None => {}
                }
                s.opaque = opaque_region.as_ref().is_some_and(|r| covers(r, s.logical_size()));
                s.callbacks.extend(callbacks);
                let entered = std::mem::replace(&mut s.entered_output, true);
                (removed, !s.callbacks.is_empty(), entered, refused)
            })
            .unwrap_or((false, false, true, None))
        });
        if let Some(d) = took {
            self.stats.add("buffersTaken", 1);
            self.stats.time("takeBufferNs", d);
        }
        if let Some(why) = refused {
            surface.post_error(wl_surface::Error::InvalidSize, why);
            return;
        }
        if !entered {
            self.output.enter(surface);
        }
        if has_callbacks && !self.cb_surfaces.contains(surface) {
            self.cb_surfaces.push(surface.clone());
        }
        // An unmapped toplevel starts over with a new initial configure.
        if removed && let Some(toplevel) = self.toplevel(surface) {
            toplevel.reset_initial_configure_sent();
        }
    }
}

/// Whether `region` holds a whole surface of `size`. A union of rects that happens to is not
/// recognized, which only leaves a surface treated as having alpha.
fn covers(region: &RegionAttributes, size: Size<i32, Logical>) -> bool {
    let whole = Rectangle::from_size(size);
    region.rects.iter().fold(false, |covered, (kind, rect)| match kind {
        RectangleKind::Add => covered || rect.contains_rect(whole),
        RectangleKind::Subtract => covered && !rect.overlaps(whole),
    })
}

/// Takes a committed buffer into the surface's mirror. Err for one larger
/// than the app takes, which would fail every replay: the client gets a
/// protocol error instead.
fn take_buffer(s: &mut Surf, buffer: &WlBuffer, damage: &[Damage]) -> Result<(), String> {
    let result = shm::with_buffer_contents(buffer, |ptr, len, spec| {
        let Some(format) = PixelFormat::from_shm(spec.format) else {
            warn!("unsupported shm format {:?}", spec.format);
            return Ok(());
        };
        let (width, height, stride) = (spec.width, spec.height, spec.stride);
        if width <= 0 || height <= 0 || stride < width * 4 {
            return Ok(());
        }
        if width as u32 > protocol::MAX_DIMENSION
            || height as u32 > protocol::MAX_DIMENSION
            || width as u64 * height as u64 * 4 > protocol::MAX_BUFFER_BYTES
        {
            return Err(format!(
                "buffer {width}x{height} is over {max} pixels a side or {bytes} bytes",
                max = protocol::MAX_DIMENSION,
                bytes = protocol::MAX_BUFFER_BYTES,
            ));
        }
        let start = spec.offset as usize;
        let size = stride as usize * height as usize;
        if start + size > len {
            return Ok(());
        }
        // SAFETY: smithay keeps the pool mapped for this closure and we
        // checked the range against its length.
        let src = unsafe { std::slice::from_raw_parts(ptr.add(start), size) };
        let rects = damage
            .iter()
            .map(|d| match d {
                Damage::Buffer(r) => *r,
                Damage::Surface(r) => {
                    surface_damage_to_buffer(*r, s.buffer_scale, s.transform, s.viewport, Some((width, height)))
                }
            })
            .filter_map(|r| {
                let x0 = r.loc.x.max(0);
                let y0 = r.loc.y.max(0);
                let x1 = r.loc.x.saturating_add(r.size.w);
                let y1 = r.loc.y.saturating_add(r.size.h);
                (x1 > x0 && y1 > y0).then(|| Rect {
                    x: x0 as u32,
                    y: y0 as u32,
                    w: (x1 - x0) as u32,
                    h: (y1 - y0) as u32,
                })
            })
            .collect();
        s.apply_buffer(src, width as u32, height as u32, stride as usize, format, rects);
        Ok(())
    });
    result.unwrap_or_else(|err| {
        warn!("buffer contents: {err:?}");
        Ok(())
    })
}

impl BufferHandler for State {
    fn buffer_destroyed(&mut self, _buffer: &WlBuffer) {}
}

impl ShmHandler for State {
    fn shm_state(&self) -> &ShmState {
        &self.shm_state
    }
}

impl XdgShellHandler for State {
    fn xdg_shell_state(&mut self) -> &mut XdgShellState {
        &mut self.xdg_shell_state
    }

    fn client_pong(&mut self, client: ShellClient) {
        self.answered(&client);
    }

    fn client_destroyed(&mut self, client: ShellClient) {
        self.answered(&client);
    }

    fn new_toplevel(&mut self, _surface: ToplevelSurface) {}

    fn new_popup(&mut self, surface: PopupSurface, positioner: PositionerState) {
        let (positioner, geometry) = solve_in_toplevel(surface.get_parent_surface(), positioner, |r| self.popup_space(r));
        surface.with_pending_state(|s| {
            s.positioner = positioner;
            s.geometry = geometry;
        });
    }

    fn grab(&mut self, surface: PopupSurface, _seat: WlSeat, _serial: Serial) {
        if !self.grabs.contains(&surface) {
            self.grabs.push(surface.clone());
        }
        let keyboard_window = self.keyboard_window();
        if keyboard_window.is_some() && keyboard_window == self.window_of(surface.wl_surface()) {
            self.set_keyboard_focus(Some(surface.wl_surface().clone()));
        }
    }

    fn reposition_request(&mut self, surface: PopupSurface, positioner: PositionerState, token: u32) {
        let (positioner, geometry) = solve_in_toplevel(surface.get_parent_surface(), positioner, |r| self.popup_space(r));
        surface.with_pending_state(|s| {
            s.positioner = positioner;
            s.geometry = geometry;
        });
        surface.send_repositioned(token);
    }

    fn popup_destroyed(&mut self, surface: PopupSurface) {
        self.grabs.retain(|p| p != &surface && p.alive());
        let focused = self.seat.get_keyboard().and_then(|k| k.current_focus());
        if focused.as_ref() == Some(surface.wl_surface()) {
            let target = surface
                .get_parent_surface()
                .and_then(|p| self.window_of(&p))
                .and_then(|w| self.focus_target(w));
            self.set_keyboard_focus(target);
        }
    }

    fn toplevel_destroyed(&mut self, surface: ToplevelSurface) {
        let focused = self.seat.get_keyboard().and_then(|k| k.current_focus());
        if focused.as_ref() == Some(surface.wl_surface()) {
            // Straight to the dialog's parent: None in between would release the keys held.
            let target = surface_id(surface.wl_surface())
                .and_then(|id| self.tree.of.get(&id).copied())
                .filter(|(_, parent)| *parent != 0)
                .and_then(|(window, parent)| {
                    self.focus.insert(window, parent);
                    self.focus_target(window)
                });
            self.set_keyboard_focus(target);
        }
        if let Some(id) = surface_id(surface.wl_surface()) {
            self.forget_toplevel(id);
        }
    }

    fn maximize_request(&mut self, surface: ToplevelSurface) {
        self.state_request(&surface, "maximize");
    }

    fn unmaximize_request(&mut self, surface: ToplevelSurface) {
        self.state_request(&surface, "unmaximize");
    }

    fn fullscreen_request(&mut self, surface: ToplevelSurface, _output: Option<WlOutput>) {
        self.state_request(&surface, "fullscreen");
    }

    fn unfullscreen_request(&mut self, surface: ToplevelSurface) {
        self.state_request(&surface, "unfullscreen");
    }

    fn minimize_request(&mut self, surface: ToplevelSurface) {
        self.toplevel_request(&surface, "minimize");
    }

    fn move_request(&mut self, surface: ToplevelSurface, _seat: WlSeat, serial: Serial) {
        let Some(id) = surface_id(surface.wl_surface()) else { return };
        if !self.is_dialog(id) {
            self.toplevel_request(&surface, "move");
            return;
        }
        // A dialog follows the pointer while the button that started it is
        // held, or the touch point whose down it names until it lifts.
        let Some((window, parent)) = self.tree.of.get(&id).copied() else { return };
        let (touch, start) = match self.touch_point_by_serial(serial) {
            Some((point, at)) if point.0 == window => (Some(point), at),
            _ => {
                let Some(pointer) = self.seat.get_pointer() else { return };
                if self.pressed_buttons.is_empty() || self.pointer_window != Some(window) {
                    return;
                }
                (None, pointer.current_location())
            }
        };
        let origin = |id| self.tree.origin.get(&id).copied().unwrap_or_default();
        self.drag = Some(Drag {
            dialog: id,
            window,
            touch,
            start,
            start_offset: origin(id) - origin(parent),
        });
    }

    fn resize_request(
        &mut self,
        surface: ToplevelSurface,
        _seat: WlSeat,
        _serial: Serial,
        _edges: xdg_toplevel::ResizeEdge,
    ) {
        self.toplevel_request(&surface, "resize");
    }
}

impl XdgDecorationHandler for State {
    fn new_decoration(&mut self, toplevel: ToplevelSurface) {
        set_decoration(&toplevel, DecorationMode::ServerSide);
    }

    fn request_mode(&mut self, toplevel: ToplevelSurface, mode: DecorationMode) {
        set_decoration(&toplevel, mode);
    }

    fn unset_mode(&mut self, toplevel: ToplevelSurface) {
        set_decoration(&toplevel, DecorationMode::ServerSide);
    }
}

fn set_decoration(toplevel: &ToplevelSurface, mode: DecorationMode) {
    toplevel.with_pending_state(|s| s.decoration_mode = Some(mode));
    if toplevel.is_initial_configure_sent() {
        toplevel.send_pending_configure();
    }
}

impl SeatHandler for State {
    type KeyboardFocus = WlSurface;
    type PointerFocus = WlSurface;
    type TouchFocus = WlSurface;

    fn seat_state(&mut self) -> &mut SeatState<Self> {
        &mut self.seat_state
    }

    fn focus_changed(&mut self, seat: &Seat<Self>, focused: Option<&WlSurface>) {
        let client = focused.and_then(|s| self.dh.get_client(s.id()).ok());
        set_data_device_focus(&self.dh, seat, client.clone());
        set_primary_focus(&self.dh, seat, client);
        self.text_input_focus(focused.cloned());
    }

    fn cursor_image(&mut self, _seat: &Seat<Self>, image: CursorImageStatus) {
        let name = match image {
            CursorImageStatus::Hidden => "hidden".to_string(),
            CursorImageStatus::Named(icon) => icon.name().to_string(),
            // CURSOR_IMAGE is reserved, so a client-drawn cursor reports as the default.
            CursorImageStatus::Surface(_) => "default".to_string(),
        };
        let window = self.pointer_window.unwrap_or(0);
        if self.cursor != (window, name.clone()) {
            self.cursor = (window, name.clone());
            self.send_json(serde_json::json!({"type": "cursor", "window": window, "name": name}));
        }
    }
}

impl TabletSeatHandler for State {}

impl SelectionHandler for State {
    type SelectionUserData = ();
}

impl DataDeviceHandler for State {
    fn data_device_state(&self) -> &DataDeviceState {
        &self.data_device_state
    }
}

impl ClientDndGrabHandler for State {
    fn started(&mut self, _source: Option<smithay::reexports::wayland_server::protocol::wl_data_source::WlDataSource>, _icon: Option<WlSurface>, _seat: Seat<Self>) {
        self.dnd_active = true;
    }

    fn dropped(&mut self, _target: Option<WlSurface>, _validated: bool, _seat: Seat<Self>) {
        self.dnd_active = false;
    }
}

impl ServerDndGrabHandler for State {}

impl PrimarySelectionHandler for State {
    fn primary_selection_state(&self) -> &PrimarySelectionState {
        &self.primary_selection_state
    }
}

impl ext_data_control::DataControlHandler for State {
    fn data_control_state(&self) -> &ext_data_control::DataControlState {
        &self.ext_data_control_state
    }
}

impl wlr_data_control::DataControlHandler for State {
    fn data_control_state(&self) -> &wlr_data_control::DataControlState {
        &self.wlr_data_control_state
    }
}

impl OutputHandler for State {
    fn output_bound(&mut self, _output: Output, wl_output: WlOutput) {
        let Some(client) = wl_output.client() else { return };
        if let Some(scale) = self.client_scales.get(&client.id())
            && wl_output.version() >= 2
        {
            wl_output.scale(*scale);
            wl_output.done();
        }
    }
}

impl FractionalScaleHandler for State {
    fn new_fractional_scale(&mut self, surface: WlSurface) {
        let scale = self.window_of(&surface).map_or(self.output_cfg.scale, |w| self.window_scale(w));
        compositor::with_states(&surface, |data| {
            smithay::wayland::fractional_scale::with_fractional_scale(data, |fs| fs.set_preferred_scale(scale));
            with_surf(data, |s| s.applied_scale = Some(scale));
        });
    }
}

impl XdgDialogHandler for State {}

impl XdgForeignHandler for State {
    fn xdg_foreign_state(&mut self) -> &mut XdgForeignState {
        &mut self.xdg_foreign_state
    }
}

pub struct ClientState {
    pub compositor_state: CompositorClientState,
    /// The client's socket, which it doesn't see close while this is open.
    socket: Mutex<Option<UnixStream>>,
}

impl ClientState {
    pub fn new(stream: &UnixStream) -> std::io::Result<Self> {
        Ok(Self {
            compositor_state: CompositorClientState::default(),
            socket: Mutex::new(Some(stream.try_clone()?)),
        })
    }

    /// A descriptor of its own for the client's socket, or None when it's disconnected.
    pub fn socket(&self) -> Option<UnixStream> {
        self.socket.lock().unwrap().as_ref()?.try_clone().ok()
    }
}

impl ClientData for ClientState {
    fn initialized(&self, _client_id: ClientId) {}

    fn disconnected(&self, _client_id: ClientId, _reason: DisconnectReason) {
        self.socket.lock().unwrap().take();
    }
}
