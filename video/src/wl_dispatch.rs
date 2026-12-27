//! `wayland_client::Dispatch` implementations for [Bridge].

use std::time::Instant;
use wayland_client::globals::GlobalListContents;
use wayland_client::protocol::wl_shm::{Format, WlShm};
use wayland_client::protocol::{wl_buffer, wl_callback, wl_output, wl_registry, wl_seat, wl_shm_pool};
use wayland_client::{Connection, Dispatch, Proxy, QueueHandle, WEnum, event_created_child};
use wayland_protocols::ext::image_capture_source::v1::client::ext_image_capture_source_v1::ExtImageCaptureSourceV1;
use wayland_protocols::ext::image_capture_source::v1::client::ext_output_image_capture_source_manager_v1::ExtOutputImageCaptureSourceManagerV1;
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_frame_v1::{
    self, ExtImageCopyCaptureFrameV1, FailureReason,
};
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_manager_v1::ExtImageCopyCaptureManagerV1;
use wayland_protocols::ext::image_copy_capture::v1::client::ext_image_copy_capture_session_v1::{
    self, ExtImageCopyCaptureSessionV1,
};
use wayland_protocols_misc::zwp_input_method_v2::client::zwp_input_method_manager_v2::ZwpInputMethodManagerV2;
use wayland_protocols_misc::zwp_input_method_v2::client::zwp_input_method_v2::{self, ZwpInputMethodV2};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1;
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1;
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_configuration_head_v1::ZwlrOutputConfigurationHeadV1;
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_configuration_v1::{
    self, ZwlrOutputConfigurationV1,
};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_head_v1::{self, ZwlrOutputHeadV1};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_manager_v1::{self, ZwlrOutputManagerV1};
use wayland_protocols_wlr::output_management::v1::client::zwlr_output_mode_v1::ZwlrOutputModeV1;
use wayland_protocols_wlr::virtual_pointer::v1::client::zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1;
use wayland_protocols_wlr::virtual_pointer::v1::client::zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1;

use crate::bridge::Bridge;
use crate::encoder::PixelOrder;
use crate::wl::{Constraints, ImFields, RETRY, Ready};

/// Wayland events that carry nothing this bridge reads.
macro_rules! ignore_events {
    ($($iface:ty),* $(,)?) => {
        $(impl Dispatch<$iface, ()> for Bridge {
            fn event(_: &mut Self, _: &$iface, _: <$iface as Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
        })*
    };
}

ignore_events!(
    wl_seat::WlSeat,
    WlShm,
    wl_output::WlOutput,
    wl_shm_pool::WlShmPool,
    wl_buffer::WlBuffer,
    ExtOutputImageCaptureSourceManagerV1,
    ExtImageCaptureSourceV1,
    ExtImageCopyCaptureManagerV1,
    ZwlrVirtualPointerManagerV1,
    ZwlrVirtualPointerV1,
    ZwpVirtualKeyboardManagerV1,
    ZwpVirtualKeyboardV1,
    ZwpInputMethodManagerV2,
    ZwlrOutputConfigurationHeadV1,
    ZwlrOutputModeV1,
);

/// The syncs after `ime`s, by [InputQueue::check](crate::input_queue::InputQueue::check).
impl Dispatch<wl_callback::WlCallback, u32> for Bridge {
    fn event(
        state: &mut Self,
        _: &wl_callback::WlCallback,
        event: wl_callback::Event,
        check: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_callback::Event::Done { .. } = event {
            state.ime_checked(*check);
        }
    }
}

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Bridge {
    fn event(
        _: &mut Self,
        _: &wl_registry::WlRegistry,
        _: wl_registry::Event,
        _: &GlobalListContents,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<ZwlrOutputManagerV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        _: &ZwlrOutputManagerV1,
        event: zwlr_output_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(d) = state.desktop.as_mut() else {
            return;
        };
        match event {
            zwlr_output_manager_v1::Event::Head { head } => {
                d.head.get_or_insert(head);
            }
            zwlr_output_manager_v1::Event::Done { serial } => {
                d.config_serial = serial;
                if d.applying.is_none()
                    && let Some(next) = d.next_apply.take()
                {
                    d.request_output(next.0, next.1, next.2);
                }
            }
            _ => {}
        }
    }

    event_created_child!(Bridge, ZwlrOutputManagerV1, [
        zwlr_output_manager_v1::EVT_HEAD_OPCODE => (ZwlrOutputHeadV1, ()),
    ]);
}

impl Dispatch<ZwlrOutputHeadV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        head: &ZwlrOutputHeadV1,
        event: zwlr_output_head_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let zwlr_output_head_v1::Event::Finished = event
            && let Some(d) = state.desktop.as_mut()
            && d.head.as_ref() == Some(head)
        {
            d.head = None;
        }
    }

    event_created_child!(Bridge, ZwlrOutputHeadV1, [
        zwlr_output_head_v1::EVT_MODE_OPCODE => (ZwlrOutputModeV1, ()),
    ]);
}

impl Dispatch<ZwlrOutputConfigurationV1, ()> for Bridge {
    fn event(
        state: &mut Self,
        config: &ZwlrOutputConfigurationV1,
        event: zwlr_output_configuration_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(d) = state.desktop.as_mut() else {
            return;
        };
        let Some(applied) = d.applying.take() else {
            return;
        };
        match event {
            zwlr_output_configuration_v1::Event::Succeeded => d.size = Some(applied),
            zwlr_output_configuration_v1::Event::Failed => {
                eprintln!("the desktop refused the output {applied:?}")
            }
            // Its serial was stale: the latest goes again, with the serial known by now.
            zwlr_output_configuration_v1::Event::Cancelled => {
                d.next_apply.get_or_insert(applied);
            }
            _ => return,
        }
        config.destroy();
        match d.next_apply.take() {
            Some(next) => d.request_output(next.0, next.1, next.2),
            None => d.new_capture(),
        }
    }
}

impl Dispatch<ExtImageCopyCaptureSessionV1, u64> for Bridge {
    fn event(
        state: &mut Self,
        _: &ExtImageCopyCaptureSessionV1,
        event: ext_image_copy_capture_session_v1::Event,
        id: &u64,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(capture) = state.desktop.as_mut().and_then(|d| d.capture.as_mut()).filter(|c| c.id == *id) else {
            return;
        };
        use ext_image_copy_capture_session_v1::Event;
        match event {
            Event::BufferSize { width, height } => capture.constraints.size = Some((width, height)),
            Event::ShmFormat { format: WEnum::Value(format) } => {
                let order = match format {
                    Format::Xrgb8888 | Format::Argb8888 => PixelOrder::Xrgb,
                    Format::Xbgr8888 | Format::Abgr8888 => PixelOrder::Xbgr,
                    _ => return,
                };
                // Without alpha where it's offered: nothing here reads it.
                if capture.constraints.format.is_none() || matches!(format, Format::Xrgb8888 | Format::Xbgr8888) {
                    capture.constraints.format = Some((format, order));
                }
            }
            Event::Done => match (capture.constraints.size, capture.constraints.format) {
                (Some((width, height)), Some((format, order))) => {
                    capture.ready = Some(Ready { width, height, format, order });
                    capture.constraints = Constraints::default();
                }
                _ => eprintln!("the capture session offers no format this bridge converts"),
            },
            // The output went; its replacement's new session is the retry's.
            Event::Stopped => capture.retry_at = Some(Instant::now() + RETRY),
            _ => {}
        }
    }
}

impl Dispatch<ExtImageCopyCaptureFrameV1, u64> for Bridge {
    fn event(
        state: &mut Self,
        _: &ExtImageCopyCaptureFrameV1,
        event: ext_image_copy_capture_frame_v1::Event,
        id: &u64,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Self { desktop, stream, .. } = state;
        let Some(d) = desktop.as_mut() else { return };
        if d.capture.as_ref().is_none_or(|c| c.id != *id) {
            return;
        }
        use ext_image_copy_capture_frame_v1::Event;
        match event {
            Event::PresentationTime { tv_sec_hi, tv_sec_lo, tv_nsec } => {
                let secs = (tv_sec_hi as u64) << 32 | tv_sec_lo as u64;
                if let Some(c) = d.capture.as_mut() {
                    c.frame_time = Some(secs * 1_000_000 + tv_nsec as u64 / 1000);
                }
            }
            Event::Ready => {
                if let Some(stream) = stream.as_mut() {
                    d.on_frame_ready(stream);
                }
            }
            Event::Failed { reason } => {
                let Some(c) = d.capture.as_mut() else { return };
                if let Some(frame) = c.frame.take() {
                    frame.destroy();
                }
                // The session's own events follow a change of constraints.
                match reason {
                    WEnum::Value(FailureReason::BufferConstraints) => {}
                    other => {
                        eprintln!("a capture failed: {other:?}");
                        c.retry_at = Some(Instant::now() + RETRY);
                    }
                }
            }
            _ => {}
        }
    }
}

impl Dispatch<ZwpInputMethodV2, ()> for Bridge {
    fn event(
        state: &mut Self,
        _: &ZwpInputMethodV2,
        event: zwp_input_method_v2::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Self { desktop, stream, .. } = state;
        let Some(d) = desktop.as_mut() else { return };
        use zwp_input_method_v2::Event;
        match event {
            Event::Activate => {
                // Each activation starts from nothing.
                d.im.pending = ImFields { active: true, ..Default::default() };
                d.im.activated = true;
            }
            Event::Deactivate => d.im.pending.active = false,
            Event::SurroundingText { text, cursor, anchor } => d.im.pending.surrounding = Some((text, cursor, anchor)),
            Event::TextChangeCause { cause } => d.im.pending.cause_input_method = u32::from(cause) == 0,
            Event::ContentType { hint, purpose } => {
                d.im.pending.hint = hint.into();
                d.im.pending.purpose = purpose.into();
            }
            Event::Done => d.on_im_done(stream.as_ref()),
            Event::Unavailable => {
                eprintln!("the seat already has an input method: text-input stays silent")
            }
            _ => {}
        }
    }
}
