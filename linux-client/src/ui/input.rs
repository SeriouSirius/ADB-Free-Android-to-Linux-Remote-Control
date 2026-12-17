use sdl2::keyboard::{Keycode, Mod};

use crate::protocol::pb;

// Android android.view.KeyEvent meta state flags.
pub const META_SHIFT_ON: u32 = 0x0000_0001;
pub const META_ALT_ON: u32 = 0x0000_0002;
pub const META_CTRL_ON: u32 = 0x0000_1000;
pub const META_META_ON: u32 = 0x0001_0000;

// Android android.view.KeyEvent KEYCODE_* constants.
pub const KEYCODE_HOME: u32 = 3;
pub const KEYCODE_BACK: u32 = 4;
pub const KEYCODE_DPAD_UP: u32 = 19;
pub const KEYCODE_DPAD_DOWN: u32 = 20;
pub const KEYCODE_DPAD_LEFT: u32 = 21;
pub const KEYCODE_DPAD_RIGHT: u32 = 22;
pub const KEYCODE_VOLUME_UP: u32 = 24;
pub const KEYCODE_VOLUME_DOWN: u32 = 25;
pub const KEYCODE_A: u32 = 29;
pub const KEYCODE_TAB: u32 = 61;
pub const KEYCODE_ENTER: u32 = 66;
pub const KEYCODE_DEL: u32 = 67;
pub const KEYCODE_PAGE_UP: u32 = 92;
pub const KEYCODE_PAGE_DOWN: u32 = 93;
pub const KEYCODE_ESCAPE: u32 = 111;
pub const KEYCODE_FORWARD_DEL: u32 = 112;
pub const KEYCODE_MOVE_HOME: u32 = 122;
pub const KEYCODE_MOVE_END: u32 = 123;
pub const KEYCODE_NUMPAD_ENTER: u32 = 160;

/// Configurable mouse-button actions for SDL2 input capture.
#[derive(Debug, Clone, Copy)]
pub struct InputConfig {
    pub right_click_action: Option<pb::global_action::Type>,
    pub middle_click_action: Option<pb::global_action::Type>,
}

impl Default for InputConfig {
    fn default() -> Self {
        Self {
            right_click_action: Some(pb::global_action::Type::Back),
            middle_click_action: Some(pb::global_action::Type::Home),
        }
    }
}

pub fn map_sdl_mod_to_android_meta(keymod: Mod) -> u32 {
    let mut meta = 0u32;
    if keymod.intersects(Mod::LSHIFTMOD | Mod::RSHIFTMOD) {
        meta |= META_SHIFT_ON;
    }
    if keymod.intersects(Mod::LALTMOD | Mod::RALTMOD) {
        meta |= META_ALT_ON;
    }
    if keymod.intersects(Mod::LCTRLMOD | Mod::RCTRLMOD) {
        meta |= META_CTRL_ON;
    }
    if keymod.intersects(Mod::LGUIMOD | Mod::RGUIMOD) {
        meta |= META_META_ON;
    }
    meta
}

/// Maps desktop shortcuts (`Ctrl+Tab` for Recents, `Alt+<key>` for navigation/system actions)
/// to Android GlobalAction commands.
pub fn map_shortcut_to_global_action(
    keycode: Keycode,
    keymod: Mod,
) -> Option<pb::global_action::Type> {
    if keycode == Keycode::Tab && keymod.intersects(Mod::LCTRLMOD | Mod::RCTRLMOD) {
        return Some(pb::global_action::Type::Recents);
    }
    if !keymod.intersects(Mod::LALTMOD | Mod::RALTMOD) {
        return None;
    }
    match keycode {
        Keycode::B => Some(pb::global_action::Type::Back),
        Keycode::H => Some(pb::global_action::Type::Home),
        Keycode::R => Some(pb::global_action::Type::Recents),
        Keycode::N => Some(pb::global_action::Type::Notifications),
        Keycode::P => Some(pb::global_action::Type::PowerDialog),
        Keycode::L => Some(pb::global_action::Type::LockScreen),
        _ => None,
    }
}

/// Maps SDL2 navigation/control keys (and Ctrl+letter shortcuts) to Android `KEYCODE_*`.
/// Normal printable characters are sent via `Event::TextInput` (`pb::TextInput`) instead.
pub fn map_sdl_keycode_to_android(keycode: Keycode, keymod: Mod) -> Option<u32> {
    let has_ctrl = keymod.intersects(Mod::LCTRLMOD | Mod::RCTRLMOD);

    match keycode {
        Keycode::Return => Some(KEYCODE_ENTER),
        Keycode::KpEnter => Some(KEYCODE_NUMPAD_ENTER),
        Keycode::Backspace => Some(KEYCODE_DEL),
        Keycode::Delete => Some(KEYCODE_FORWARD_DEL),
        Keycode::Tab => Some(KEYCODE_TAB),
        Keycode::Escape => Some(KEYCODE_ESCAPE),
        Keycode::Up => Some(KEYCODE_DPAD_UP),
        Keycode::Down => Some(KEYCODE_DPAD_DOWN),
        Keycode::Left => Some(KEYCODE_DPAD_LEFT),
        Keycode::Right => Some(KEYCODE_DPAD_RIGHT),
        Keycode::Home => Some(KEYCODE_MOVE_HOME),
        Keycode::End => Some(KEYCODE_MOVE_END),
        Keycode::PageUp => Some(KEYCODE_PAGE_UP),
        Keycode::PageDown => Some(KEYCODE_PAGE_DOWN),
        Keycode::VolumeUp => Some(KEYCODE_VOLUME_UP),
        Keycode::VolumeDown => Some(KEYCODE_VOLUME_DOWN),
        Keycode::AcHome => Some(KEYCODE_HOME),
        Keycode::AcBack => Some(KEYCODE_BACK),
        // Forward Ctrl+A..Z (e.g. Ctrl+A, Ctrl+C, Ctrl+V, Ctrl+X) as KeyEvents with META_CTRL_ON.
        k if has_ctrl => letter_keycode_to_android(k),
        _ => None,
    }
}

fn letter_keycode_to_android(keycode: Keycode) -> Option<u32> {
    let code = keycode.into_i32();
    let a = Keycode::A.into_i32();
    let z = Keycode::Z.into_i32();
    if (a..=z).contains(&code) {
        Some(KEYCODE_A + (code - a) as u32)
    } else {
        None
    }
}

/// Normalizes `(mx, my)` relative to `dst`, clamping into `[0.0, 1.0]` even when the pointer
/// moves outside `dst` during an ongoing drag.
pub fn clamp_coords_for_drag(mx: i32, my: i32, dst: (i32, i32, u32, u32)) -> Option<(f32, f32)> {
    let (dx, dy, dw, dh) = dst;
    if dw == 0 || dh == 0 {
        return None;
    }
    let norm_x = ((mx - dx) as f32 / dw as f32).clamp(0.0, 1.0);
    let norm_y = ((my - dy) as f32 / dh as f32).clamp(0.0, 1.0);
    Some((norm_x, norm_y))
}

pub fn make_touch_envelope(
    action: pb::touch_event::Action,
    pointer_id: u32,
    x: f32,
    y: f32,
    pressure: f32,
) -> pb::Envelope {
    pb::Envelope {
        payload: Some(pb::envelope::Payload::Touch(pb::TouchEvent {
            action: action as i32,
            pointer_id,
            x: x.clamp(0.0, 1.0),
            y: y.clamp(0.0, 1.0),
            pressure,
        })),
    }
}

pub fn make_key_envelope(
    action: pb::key_event::Action,
    android_keycode: u32,
    meta_state: u32,
) -> pb::Envelope {
    pb::Envelope {
        payload: Some(pb::envelope::Payload::Key(pb::KeyEvent {
            action: action as i32,
            android_keycode,
            meta_state,
        })),
    }
}

pub fn make_text_envelope(text: String) -> pb::Envelope {
    pb::Envelope {
        payload: Some(pb::envelope::Payload::Text(pb::TextInput { text })),
    }
}

pub fn make_global_action_envelope(action: pb::global_action::Type) -> pb::Envelope {
    pb::Envelope {
        payload: Some(pb::envelope::Payload::GlobalAction(pb::GlobalAction {
            r#type: action as i32,
        })),
    }
}

/// Converts accumulated vertical mouse wheel notches (`wheel_y > 0` = scroll up / drag down)
/// into a smooth normalized touch swipe around `(norm_x, norm_y)`.
pub fn build_scroll_swipe_envelopes(norm_x: f32, norm_y: f32, wheel_y: i32) -> Vec<pb::Envelope> {
    if wheel_y == 0 {
        return Vec::new();
    }
    let delta = (wheel_y.clamp(-3, 3) as f32) * 0.09;
    let start_x = norm_x.clamp(0.05, 0.95);
    let start_y = norm_y.clamp(0.20, 0.80);
    let end_y = (start_y + delta).clamp(0.02, 0.98);
    if (end_y - start_y).abs() < 0.005 {
        return Vec::new();
    }
    vec![
        make_touch_envelope(pb::touch_event::Action::Down, 0, start_x, start_y, 1.0),
        make_touch_envelope(pb::touch_event::Action::Move, 0, start_x, end_y, 1.0),
        make_touch_envelope(pb::touch_event::Action::Up, 0, start_x, end_y, 0.0),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_navigation_and_ctrl_keycodes() {
        assert_eq!(
            map_sdl_keycode_to_android(Keycode::Return, Mod::NOMOD),
            Some(KEYCODE_ENTER)
        );
        assert_eq!(
            map_sdl_keycode_to_android(Keycode::Backspace, Mod::NOMOD),
            Some(KEYCODE_DEL)
        );
        assert_eq!(
            map_sdl_keycode_to_android(Keycode::A, Mod::NOMOD),
            None
        );
        assert_eq!(
            map_sdl_keycode_to_android(Keycode::A, Mod::LCTRLMOD),
            Some(KEYCODE_A)
        );
        assert_eq!(
            map_sdl_keycode_to_android(Keycode::V, Mod::RCTRLMOD),
            Some(KEYCODE_A + 21)
        );
    }

    #[test]
    fn maps_alt_global_action_shortcuts() {
        assert_eq!(
            map_shortcut_to_global_action(Keycode::B, Mod::LALTMOD),
            Some(pb::global_action::Type::Back)
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::H, Mod::RALTMOD),
            Some(pb::global_action::Type::Home)
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::R, Mod::LALTMOD),
            Some(pb::global_action::Type::Recents)
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::Tab, Mod::LCTRLMOD),
            Some(pb::global_action::Type::Recents)
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::Tab, Mod::RCTRLMOD),
            Some(pb::global_action::Type::Recents)
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::Tab, Mod::NOMOD),
            None
        );
        assert_eq!(
            map_shortcut_to_global_action(Keycode::B, Mod::NOMOD),
            None
        );
    }

    #[test]
    fn maps_modifiers_and_drag_clamping() {
        let meta = map_sdl_mod_to_android_meta(Mod::LCTRLMOD | Mod::RSHIFTMOD);
        assert_eq!(meta, META_CTRL_ON | META_SHIFT_ON);

        let dst = (100, 50, 400, 800);
        assert_eq!(clamp_coords_for_drag(0, 0, dst), Some((0.0, 0.0)));
        assert_eq!(clamp_coords_for_drag(999, 999, dst), Some((1.0, 1.0)));
    }

    #[test]
    fn scroll_swipe_stays_normalized() {
        let envs = build_scroll_swipe_envelopes(0.5, 0.5, 2);
        assert_eq!(envs.len(), 3);
        for env in envs {
            match env.payload {
                Some(pb::envelope::Payload::Touch(t)) => {
                    assert!((0.0..=1.0).contains(&t.x));
                    assert!((0.0..=1.0).contains(&t.y));
                }
                other => panic!("expected TouchEvent, got {other:?}"),
            }
        }
    }
}
