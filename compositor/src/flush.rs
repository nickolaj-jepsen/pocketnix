//! After each dispatch: lays the windows out from the Wayland state, and
//! hands that scene to the emitters.

use std::collections::HashSet;
use std::time::Duration;

use serde_json::Value;
use serde_json::json;
use smithay::reexports::calloop::timer::TimeoutAction;
use smithay::reexports::calloop::timer::Timer;
use smithay::reexports::wayland_protocols::xdg::decoration::zv1::server::zxdg_toplevel_decoration_v1::Mode as DecorationMode;
use smithay::reexports::wayland_server::Resource;
use smithay::reexports::wayland_server::protocol::wl_output;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::Logical;
use smithay::utils::Point;
use smithay::utils::Transform;
use smithay::wayland::compositor;
use smithay::wayland::compositor::SubsurfaceCachedState;
use smithay::wayland::compositor::SurfaceAttributes;
use smithay::wayland::compositor::TraversalAction;
use smithay::wayland::shell::xdg::SurfaceCachedState;
use smithay::wayland::shell::xdg::XdgPopupSurfaceData;
use smithay::wayland::shell::xdg::XdgToplevelSurfaceData;

use crate::emitter::Limit;
use crate::scene::Layer;
use crate::scene::SceneView;
use crate::scene::ToplevelView;
use crate::scene::WindowView;
use crate::state::State;
use crate::state::toplevel_root;
use crate::state::window_geometry;
use crate::surface::with_surf;
use crate::video;
use crate::windows::Member;

impl State {
    pub fn flush(&mut self) {
        let start = std::time::Instant::now();
        self.grabs.retain(|p| p.alive());
        self.update_tree();
        self.touch_unmapped();
        let windows: Vec<(u32, Vec<Member>)> = self.tree.windows.iter().map(|w| (w.id, w.members.clone())).collect();
        let mut layouts = std::collections::HashMap::new();
        for (window, members) in &windows {
            let mut layers = Vec::new();
            for m in members {
                let origin = self.tree.origin.get(&m.id).copied().unwrap_or_default();
                self.collect_layers(m, origin, &mut layers);
            }
            let scale = self.window_scale(*window);
            for layer in &layers {
                self.apply_scale(&layer.surface, scale, layer.role == "toplevel");
            }
            layouts.insert(*window, layers);
        }
        self.layouts = layouts;

        if self.gui.active.is_some() {
            let views: Vec<WindowView> = windows.iter().map(|(window, members)| self.window_view(*window, members)).collect();
            let mut scene = SceneView {
                windows: &views,
                layouts: &self.layouts,
                of: &self.tree.of,
                meta: &mut self.meta,
                start: self.start,
            };
            for emitter in self.gui.emitters_mut() {
                if emitter.backlogged() {
                    self.stats.add("backlogged", 1);
                } else {
                    emitter.flush(&mut scene, &mut self.stats);
                }
            }
        }
        self.pace();
        self.video_idle_check();
        self.windowless_callbacks();
        self.sync_text_input();
        self.stats.add("flushes", 1);
        self.stats.time("flushNs", start.elapsed());
    }

    /// The windows as the last flush laid them out, for the stats socket:
    /// each layer's buffer size and where it shows.
    pub fn stats_windows(&self) -> Value {
        let mut ids: Vec<&u32> = self.layouts.keys().collect();
        ids.sort();
        let windows: Vec<Value> = ids
            .into_iter()
            .map(|id| {
                let layers: Vec<Value> = self.layouts[id]
                    .iter()
                    .map(|l| {
                        let buffer = compositor::with_states(&l.surface, |d| {
                            with_surf(d, |s| s.mirror.as_ref().map(|m| (m.width, m.height))).flatten()
                        });
                        let (width, height) = buffer.unwrap_or_default();
                        json!({"id": l.id, "role": l.role, "width": width, "height": height,
                               "logicalWidth": l.size.w, "logicalHeight": l.size.h})
                    })
                    .collect();
                json!({"id": id, "scale": self.window_scale(*id), "layers": layers})
            })
            .collect();
        json!(windows)
    }

    /// A toplevel's layers: its own surface tree, then the popups it opened.
    fn collect_layers(&self, member: &Member, origin: Point<i32, Logical>, layers: &mut Vec<Layer>) {
        let root = member.toplevel.wl_surface();
        let geometry = window_geometry(root);
        let first = layers.len();
        push_tree(root, origin - geometry.loc, "toplevel", 0, member.id, layers);
        for popup in self.xdg_shell_state.popup_surfaces() {
            let surface = popup.wl_surface();
            if !popup.alive() || toplevel_root(surface).as_ref() != Some(root) {
                continue;
            }
            let Some(parent) = popup.get_parent_surface() else { continue };
            let Some((parent_loc, parent_id)) =
                layers[first..].iter().find(|l| l.surface == parent).map(|l| (l.loc, l.id))
            else {
                continue;
            };
            let parent_geometry = window_geometry(&parent);
            let popup_geometry = compositor::with_states(surface, |d| {
                d.data_map
                    .get::<XdgPopupSurfaceData>()
                    .map(|p| p.lock().unwrap().current.geometry.loc)
                    .unwrap_or_default()
            });
            let own = window_geometry(surface);
            let origin = parent_loc + parent_geometry.loc + popup_geometry - own.loc;
            push_tree(surface, origin, "popup", parent_id, member.id, layers);
        }
    }

    /// Tells a surface the scale its window renders at, and the client its
    /// integer scale, when they changed.
    pub fn apply_scale(&mut self, surface: &WlSurface, scale: f64, root: bool) {
        let changed = compositor::with_states(surface, |d| {
            let changed = with_surf(d, |s| {
                let changed = s.applied_scale != Some(scale);
                s.applied_scale = Some(scale);
                changed
            })
            .unwrap_or(false);
            if changed {
                smithay::wayland::fractional_scale::with_fractional_scale(d, |fs| fs.set_preferred_scale(scale));
                compositor::send_surface_state(surface, d, scale.ceil() as i32, Transform::Normal);
            }
            changed
        });
        let Some(client) = surface.client().filter(|_| root) else { return };
        let integer = scale.ceil().max(1.0) as i32;
        if (changed || !self.client_scales.contains_key(&client.id()))
            && self.client_scales.get(&client.id()) != Some(&integer)
        {
            self.client_scales.insert(client.id(), integer);
            for output in self.output.client_outputs(&client) {
                if output.version() >= 2 {
                    output.scale(integer);
                    if output.version() >= wl_output::EVT_DONE_SINCE {
                        output.done();
                    }
                }
            }
        }
    }

    fn window_view(&self, window: u32, members: &[Member]) -> WindowView {
        WindowView {
            id: window,
            scale: self.window_scale(window),
            visible: self.windows.get(&window).is_some_and(|c| c.visible),
            toplevels: members.iter().map(|m| self.toplevel_view(m)).collect(),
        }
    }

    fn toplevel_view(&self, member: &Member) -> ToplevelView {
        let root = member.toplevel.wl_surface();
        let (title, app_id) = compositor::with_states(root, |d| {
            d.data_map
                .get::<XdgToplevelSurfaceData>()
                .map(|t| {
                    let t = t.lock().unwrap();
                    (t.title.clone(), t.app_id.clone())
                })
                .unwrap_or_default()
        });
        let app_id = app_id.unwrap_or_default();
        let (min_size, max_size) = compositor::with_states(root, |d| {
            let mut guard = d.cached_state.get::<SurfaceCachedState>();
            let c = guard.current();
            (c.min_size, c.max_size)
        });
        let meta = self.meta.get(&member.id);
        let tab = if member.parent == 0 { meta.map(|m| m.tab.as_str()).unwrap_or_default() } else { "" };
        ToplevelView {
            id: member.id,
            parent: member.parent,
            title: title.unwrap_or_default(),
            app: self.app_of(member.id, &app_id),
            app_id,
            launch: meta.map(|m| m.launch.clone()).unwrap_or_default(),
            tab: tab.to_owned(),
            size: window_geometry(root).size,
            min_size,
            max_size,
            server_side: member.toplevel.current_state().decoration_mode == Some(DecorationMode::ServerSide),
            touch: self.client_has_touch(root),
        }
    }

    /// Fires the frame callbacks that are due, and sees to it that a flush comes for the next.
    fn pace(&mut self) {
        let limit = Limit::new(self.output_cfg.refresh, self.animation_rate);
        let time = self.time_ms();
        // The app reports a key, button or finger held still only once.
        let mut held: Vec<u32> = self.touch.points.keys().map(|(window, _)| *window).collect();
        held.extend(self.keyboard_window().filter(|_| !self.pressed_keys.is_empty()));
        held.extend(self.pointer_window.filter(|_| !self.pressed_buttons.is_empty()));
        let Some(conn) = self.gui.active_conn_mut() else { return };
        for window in held {
            conn.touched(window, time, &mut self.stats);
        }
        let Some(next) = conn.pace(limit, time, &mut self.stats) else { return };
        if let Some((at, token)) = self.pace_timer.take() {
            if at <= next {
                self.pace_timer = Some((at, token));
                return;
            }
            self.lh.remove(token);
        }
        let timer = self.lh.insert_source(Timer::from_deadline(next), |_, _, state| {
            state.pace_timer = None;
            TimeoutAction::Drop
        });
        match timer {
            Ok(token) => self.pace_timer = Some((next, token)),
            Err(e) => tracing::warn!("frame pacing timer: {e}"),
        }
    }

    /// Keeps flushes coming while a surface is in video: nothing else would, with its client idle.
    fn video_idle_check(&mut self) {
        if self.video_check_armed || !self.gui.active_conn().is_some_and(|e| e.has_video()) {
            return;
        }
        let timer = self.lh.insert_source(Timer::from_duration(video::IDLE_CHECK), |_, _, state| {
            state.video_check_armed = false;
            TimeoutAction::Drop
        });
        match timer {
            Ok(_) => self.video_check_armed = true,
            Err(e) => tracing::warn!("video idle timer: {e}"),
        }
    }

    /// Fires the callbacks of surfaces no window shows, at about the
    /// display's pace, while an app is connected.
    fn windowless_callbacks(&mut self) {
        self.cb_surfaces.retain(|s| {
            s.is_alive() && compositor::with_states(s, |d| with_surf(d, |s| !s.callbacks.is_empty())).unwrap_or(false)
        });
        if self.gui.active.is_none() {
            return;
        }
        let shown: HashSet<&WlSurface> = self.layouts.values().flatten().map(|l| &l.surface).collect();
        let mut fire = Vec::new();
        for surface in self.cb_surfaces.iter().filter(|s| !shown.contains(s)) {
            compositor::with_states(surface, |d| with_surf(d, |s| fire.append(&mut s.callbacks)));
        }
        if fire.is_empty() {
            return;
        }
        let interval = Duration::from_micros(1_000_000_000 / self.output_cfg.refresh.max(1000) as u64);
        let timer = self.lh.insert_source(Timer::from_duration(interval), move |_, _, state| {
            let time = state.time_ms();
            for cb in fire.drain(..) {
                if cb.is_alive() {
                    cb.done(time);
                }
            }
            TimeoutAction::Drop
        });
        if let Err(e) = timer {
            tracing::warn!("frame callback timer: {e}");
        }
    }
}

/// Adds `surface` and its subsurfaces to `out`, in their stacking order.
fn push_tree(
    surface: &WlSurface,
    origin: Point<i32, Logical>,
    role: &'static str,
    parent: u32,
    toplevel: u32,
    out: &mut Vec<Layer>,
) {
    fn offset(d: &compositor::SurfaceData) -> Point<i32, Logical> {
        if d.role == Some("subsurface") {
            d.cached_state.get::<SubsurfaceCachedState>().current().location
        } else {
            Point::from((0, 0))
        }
    }
    // smithay's upward is bottom to top, as `out` is.
    compositor::with_surface_tree_upward(
        surface,
        (origin, parent),
        |_, d, (loc, _)| {
            let id = with_surf(d, |s| s.id).unwrap_or(0);
            TraversalAction::DoChildren((*loc + offset(d), id))
        },
        |s, d, (loc, parent)| {
            let Some((id, size, mapped)) = with_surf(d, |st| (st.id, st.logical_size(), st.mirror.is_some())) else {
                return;
            };
            let input = d.cached_state.get::<SurfaceAttributes>().current().input_region.clone();
            out.push(Layer {
                surface: s.clone(),
                id,
                toplevel,
                role: if s == surface { role } else { "subsurface" },
                parent: *parent,
                loc: *loc + offset(d),
                size,
                mapped,
                input,
            });
        },
        |_, _, _| true,
    );
}
