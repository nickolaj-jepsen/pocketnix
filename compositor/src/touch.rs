//! Touch input (docs/gui-protocol.md, Touch): the TOUCH_* frames as
//! `wl_touch` events, and which clients have a `wl_touch`.

use std::collections::HashMap;

use smithay::input::SeatState;
use smithay::input::touch::DownEvent;
use smithay::input::touch::GrabStartData;
use smithay::input::touch::MotionEvent;
use smithay::input::touch::TouchDownGrab;
use smithay::input::touch::TouchTarget;
use smithay::input::touch::UpEvent;
use smithay::reexports::wayland_server::Client;
use smithay::reexports::wayland_server::DataInit;
use smithay::reexports::wayland_server::Dispatch;
use smithay::reexports::wayland_server::DisplayHandle;
use smithay::reexports::wayland_server::Resource;
use smithay::reexports::wayland_server::backend::ClientId;
use smithay::reexports::wayland_server::protocol::wl_data_device;
use smithay::reexports::wayland_server::protocol::wl_data_device::WlDataDevice;
use smithay::reexports::wayland_server::protocol::wl_seat;
use smithay::reexports::wayland_server::protocol::wl_seat::WlSeat;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::protocol::wl_touch;
use smithay::reexports::wayland_server::protocol::wl_touch::WlTouch;
use smithay::utils::Logical;
use smithay::utils::Point;
use smithay::utils::SERIAL_COUNTER;
use smithay::utils::Serial;
use smithay::wayland::seat::SeatUserData;
use smithay::wayland::seat::TouchUserData;
use smithay::wayland::selection::data_device::DataDeviceState;
use smithay::wayland::selection::data_device::DataDeviceUserData;

use crate::state::State;

/// A point that is down, by window and Android pointer id.
pub struct TouchPoint {
    slot: u32,
    /// The surface it went down on, which it keeps, and that surface's origin, window logical.
    surface: WlSurface,
    origin: Point<f64, Logical>,
    /// Where it is now, window logical.
    pub at: Point<f64, Logical>,
    pub serial: Serial,
}

/// The touch points that are down and the clients that have a `wl_touch`.
#[derive(Default)]
pub struct Touch {
    pub points: HashMap<(u32, u32), TouchPoint>,
    /// The point a client's drag and drop follows: it goes to smithay's grab, not to its surface.
    pub drag: Option<(u32, u32)>,
    /// Surfaces sent events since the last frame.
    unframed: Vec<WlSurface>,
    /// Live `wl_touch` objects per client.
    pub clients: HashMap<ClientId, usize>,
}

impl Touch {
    pub fn has_touch(&self, client: &ClientId) -> bool {
        self.clients.get(client).is_some_and(|n| *n > 0)
    }

    /// The lowest slot no point holds.
    fn free_slot(&self) -> u32 {
        (0..).find(|s| !self.points.values().any(|p| p.slot == *s)).unwrap_or(0)
    }
}

impl State {
    pub fn client_has_touch(&self, surface: &WlSurface) -> bool {
        surface.client().is_some_and(|c| self.touch.has_touch(&c.id()))
    }

    pub fn touch_down(&mut self, window: u32, id: u32, x: f32, y: f32) {
        if self.touch.points.contains_key(&(window, id)) {
            self.touch_up(window, id);
        }
        let p = self.to_logical(window, x, y);
        let hit = self.hit_layer(window, p);
        if hit.as_ref().is_some_and(|(_, _, t)| self.blocked_by_modal(*t)) {
            return;
        }
        self.grabs.retain(|p| p.alive());
        if !self.grabs.is_empty() && !hit.as_ref().is_some_and(|(s, _, _)| self.in_grab(s)) {
            // Outside a grabbing popup: it dismisses the popups and goes no further.
            self.dismiss_grabs(window);
            return;
        }
        let Some((surface, origin, toplevel)) = hit else { return };
        self.pressed_on(window, toplevel);
        if !self.client_has_touch(&surface) {
            return;
        }
        let slot = self.touch.free_slot();
        let serial = SERIAL_COUNTER.next_serial();
        let event = DownEvent {
            slot: Some(slot).into(),
            location: p - origin,
            serial,
            time: self.time_ms(),
        };
        let seat = self.seat.clone();
        surface.down(&seat, self, &event, SERIAL_COUNTER.next_serial());
        self.touch.unframed.push(surface.clone());
        let keyboard = self.seat.get_keyboard().and_then(|k| k.current_focus());
        if let Some(client) = surface.client()
            && keyboard.and_then(|k| k.client()).is_some_and(|k| k.id() == client.id())
        {
            self.input_serials.push(serial, client.id());
        }
        self.touch.points.insert((window, id), TouchPoint { slot, surface, origin, at: p, serial });
    }

    pub fn touch_motion(&mut self, window: u32, id: u32, x: f32, y: f32) {
        let p = self.to_logical(window, x, y);
        let Some(point) = self.touch.points.get_mut(&(window, id)) else { return };
        point.at = p;
        let (slot, surface, origin) = (point.slot, point.surface.clone(), point.origin);
        if let Some(drag) = &self.drag
            && drag.touch == Some((window, id))
        {
            let offset = drag.start_offset + (p - drag.start).to_i32_round();
            self.dialogs.entry(drag.dialog).or_default().offset = Some(offset);
        }
        let mut event = MotionEvent {
            slot: Some(slot).into(),
            location: p,
            time: self.time_ms(),
        };
        let seat = self.seat.clone();
        if self.touch.drag == Some((window, id)) {
            let over = self.hit_test(window, p);
            if let Some(touch) = seat.get_touch() {
                touch.motion(self, over, &event);
            }
            return;
        }
        event.location -= origin;
        surface.motion(&seat, self, &event, SERIAL_COUNTER.next_serial());
        self.touch.unframed.push(surface);
    }

    pub fn touch_up(&mut self, window: u32, id: u32) {
        let Some(point) = self.touch.points.remove(&(window, id)) else { return };
        if self.drag.as_ref().is_some_and(|d| d.touch == Some((window, id))) {
            self.drag = None;
        }
        let event = UpEvent {
            slot: Some(point.slot).into(),
            serial: SERIAL_COUNTER.next_serial(),
            time: self.time_ms(),
        };
        let seat = self.seat.clone();
        if self.touch.drag == Some((window, id)) {
            self.touch.drag = None;
            if let Some(touch) = seat.get_touch() {
                touch.up(self, &event);
            }
            return;
        }
        point.surface.up(&seat, self, &event, SERIAL_COUNTER.next_serial());
        self.touch.unframed.push(point.surface);
    }

    pub fn touch_frame(&mut self) {
        let seat = self.seat.clone();
        // The one sequence number makes it one frame for a client with several of the surfaces.
        let seq = SERIAL_COUNTER.next_serial();
        for surface in std::mem::take(&mut self.touch.unframed) {
            surface.frame(&seat, self, seq);
        }
    }

    /// Ends every point in `window` without effect.
    pub fn touch_cancel(&mut self, window: u32) {
        if self.drag.as_ref().is_some_and(|d| d.touch.is_some_and(|(w, _)| w == window)) {
            self.drag = None;
        }
        let seat = self.seat.clone();
        let ended: Vec<((u32, u32), TouchPoint)> = self.touch.points.extract_if(|(w, _), _| *w == window).collect();
        let seq = SERIAL_COUNTER.next_serial();
        for (key, point) in ended {
            if self.touch.drag != Some(key) {
                self.touch.unframed.retain(|s| *s != point.surface);
                point.surface.cancel(&seat, self, seq);
                continue;
            }
            self.touch.drag = None;
            let Some(touch) = seat.get_touch() else { continue };
            // Smithay's grab drops on what the point is over, even when cancelled.
            let event = MotionEvent {
                slot: Some(point.slot).into(),
                location: point.at,
                time: self.time_ms(),
            };
            touch.motion(self, None, &event);
            touch.cancel(self);
        }
    }

    /// Cancels the points of windows that are gone.
    pub fn touch_unmapped(&mut self) {
        let gone: Vec<u32> = self
            .touch
            .points
            .keys()
            .map(|(w, _)| *w)
            .filter(|w| !self.tree.windows.iter().any(|t| t.id == *w))
            .collect();
        for window in gone {
            self.touch_cancel(window);
        }
    }

    /// The point a touch serial belongs to, for `xdg_toplevel.move`.
    pub fn touch_point_by_serial(&self, serial: Serial) -> Option<((u32, u32), Point<f64, Logical>)> {
        self.touch
            .points
            .iter()
            .find(|(_, p)| p.serial == serial)
            .map(|(k, p)| (*k, p.at))
    }
}

impl Dispatch<WlDataDevice, DataDeviceUserData> for State {
    /// Smithay starts a drag and drop only for the serial of the seat's one grab, which can't stand
    /// for several points: this sets one for the point the request names.
    fn request(
        state: &mut State,
        client: &Client,
        resource: &WlDataDevice,
        request: wl_data_device::Request,
        data: &DataDeviceUserData,
        dh: &DisplayHandle,
        data_init: &mut DataInit<'_, State>,
    ) {
        let mut asked = None;
        if let wl_data_device::Request::StartDrag { serial, .. } = &request
            && !state.dnd_active
            && let Some((key, point)) = state.touch.points.iter().find(|(_, p)| p.serial == Serial::from(*serial))
            && point.surface.client().is_some_and(|c| c.id() == client.id())
            && let Some(touch) = state.seat.get_touch()
        {
            let start_data = GrabStartData {
                focus: Some((point.surface.clone(), point.origin)),
                slot: Some(point.slot).into(),
                location: point.at,
            };
            asked = Some(*key);
            touch.set_grab(state, TouchDownGrab { start_data, touch_points: 1 }, Serial::from(*serial));
        }
        <DataDeviceState as Dispatch<WlDataDevice, DataDeviceUserData, State>>::request(
            state, client, resource, request, data, dh, data_init,
        );
        if asked.is_none() {
            return;
        }
        if state.dnd_active {
            state.touch.drag = asked;
        } else if let Some(touch) = state.seat.get_touch() {
            touch.unset_grab(state);
        }
    }

    fn destroyed(state: &mut State, client: ClientId, resource: &WlDataDevice, data: &DataDeviceUserData) {
        <DataDeviceState as Dispatch<WlDataDevice, DataDeviceUserData, State>>::destroyed(state, client, resource, data);
    }
}

// The seat's own dispatch, plus counting each client's wl_touch objects.

impl Dispatch<WlSeat, SeatUserData<State>> for State {
    fn request(
        state: &mut State,
        client: &Client,
        resource: &WlSeat,
        request: wl_seat::Request,
        data: &SeatUserData<State>,
        dh: &DisplayHandle,
        data_init: &mut DataInit<'_, State>,
    ) {
        if matches!(request, wl_seat::Request::GetTouch { .. }) {
            *state.touch.clients.entry(client.id()).or_default() += 1;
        }
        <SeatState<State> as Dispatch<WlSeat, SeatUserData<State>, State>>::request(
            state, client, resource, request, data, dh, data_init,
        );
    }

    fn destroyed(state: &mut State, client: ClientId, resource: &WlSeat, data: &SeatUserData<State>) {
        <SeatState<State> as Dispatch<WlSeat, SeatUserData<State>, State>>::destroyed(state, client, resource, data);
    }
}

impl Dispatch<WlTouch, TouchUserData<State>> for State {
    fn request(
        state: &mut State,
        client: &Client,
        resource: &WlTouch,
        request: wl_touch::Request,
        data: &TouchUserData<State>,
        dh: &DisplayHandle,
        data_init: &mut DataInit<'_, State>,
    ) {
        <SeatState<State> as Dispatch<WlTouch, TouchUserData<State>, State>>::request(
            state, client, resource, request, data, dh, data_init,
        );
    }

    fn destroyed(state: &mut State, client: ClientId, resource: &WlTouch, data: &TouchUserData<State>) {
        if let Some(n) = state.touch.clients.get_mut(&client) {
            *n = n.saturating_sub(1);
            if *n == 0 {
                state.touch.clients.remove(&client);
            }
        }
        <SeatState<State> as Dispatch<WlTouch, TouchUserData<State>, State>>::destroyed(state, client, resource, data);
    }
}
