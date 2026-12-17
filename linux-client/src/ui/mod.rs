pub mod input;

use std::time::{Duration, Instant};

use crossbeam_channel::Receiver;
use sdl2::event::{Event, WindowEvent};
use sdl2::keyboard::{Keycode, Mod};
use sdl2::mouse::MouseButton;
use sdl2::pixels::{Color, PixelFormatEnum};
use sdl2::rect::Rect;
use tokio::sync::mpsc;
use tracing::{debug, info, warn};

use crate::audio::{AudioEvent, SdlAudioPlayer};
use crate::protocol::pb;
use crate::ui::input::{
    build_pinch_zoom_envelopes, build_scroll_swipe_envelopes, clamp_coords_for_drag,
    make_global_action_envelope, make_key_envelope, make_text_envelope, make_touch_envelope,
    map_sdl_keycode_to_android, map_sdl_mod_to_android_meta, map_shortcut_to_global_action,
    InputConfig,
};
use crate::video::DecodedFrame;

/// Control notifications sent from the Tokio session to the SDL2 main-thread viewer.
#[derive(Debug, Clone)]
pub enum UiNotification {
    Connected {
        device_name: String,
        width: u32,
        height: u32,
        codec: String,
    },
    DisplayMetrics {
        width: u32,
        height: u32,
        rotation_deg: u32,
    },
    Reconnecting {
        attempt: u32,
        delay_secs: u64,
        reason: String,
    },
    Disconnected(String),
}

/// Computes the centered, aspect-ratio-preserving destination rectangle `(x, y, w, h)`
/// inside the SDL2 window.
pub fn compute_video_rect(
    window_w: u32,
    window_h: u32,
    video_w: u32,
    video_h: u32,
) -> (i32, i32, u32, u32) {
    if window_w == 0 || window_h == 0 || video_w == 0 || video_h == 0 {
        return (0, 0, window_w.max(1), window_h.max(1));
    }

    let win_aspect = window_w as f64 / window_h as f64;
    let vid_aspect = video_w as f64 / video_h as f64;

    let (dst_w, dst_h) = if win_aspect > vid_aspect {
        // Window is wider than video -> pillarbox
        let h = window_h;
        let w = ((h as f64) * vid_aspect).round().max(1.0) as u32;
        (w.min(window_w), h)
    } else {
        // Window is taller than video -> letterbox
        let w = window_w;
        let h = ((w as f64) / vid_aspect).round().max(1.0) as u32;
        (w, h.min(window_h))
    };

    let dst_x = ((window_w - dst_w) / 2) as i32;
    let dst_y = ((window_h - dst_h) / 2) as i32;
    (dst_x, dst_y, dst_w, dst_h)
}

/// Converts SDL2 window pointer coordinates `(mx, my)` into normalized `[0.0, 1.0]` coordinates
/// relative to the fitted video destination rectangle. Returns `None` if outside `dst`.
pub fn normalize_coords(mx: i32, my: i32, dst: (i32, i32, u32, u32)) -> Option<(f32, f32)> {
    let (dx, dy, dw, dh) = dst;
    if dw == 0 || dh == 0 {
        return None;
    }
    let right = dx + dw as i32;
    let bottom = dy + dh as i32;
    if mx < dx || mx > right || my < dy || my > bottom {
        return None;
    }
    let norm_x = ((mx - dx) as f32 / dw as f32).clamp(0.0, 1.0);
    let norm_y = ((my - dy) as f32 / dh as f32).clamp(0.0, 1.0);
    Some((norm_x, norm_y))
}

/// Runs the SDL2 viewer loop (video, input capture, and audio playback queue).
/// MUST ONLY be invoked on the OS main thread.
pub fn run_viewer(
    initial_title: &str,
    frame_rx: Receiver<DecodedFrame>,
    audio_rx: Receiver<AudioEvent>,
    ui_rx: Receiver<UiNotification>,
    outbound_tx: mpsc::Sender<pb::Envelope>,
    input_cfg: InputConfig,
    enable_audio: bool,
    audio_volume_percent: u8,
) -> Result<(), String> {
    // Enable linear/anisotropic texture filtering (default "0" is nearest-neighbor, which blurs/jags small UI text).
    if !sdl2::hint::set("SDL_RENDER_SCALE_QUALITY", "2") {
        let _ = sdl2::hint::set("SDL_RENDER_SCALE_QUALITY", "1");
    }

    let sdl_context = sdl2::init()?;
    let video_subsystem = sdl_context.video()?;
    // Enable UTF-8 SDL2 TextInput events for keyboard typing.
    video_subsystem.text_input().start();

    let mut audio_player = SdlAudioPlayer::new(&sdl_context, enable_audio, audio_volume_percent);

    let mut video_w: u32 = 540;
    let mut video_h: u32 = 960;

    let window = video_subsystem
        .window(initial_title, video_w, video_h)
        .position_centered()
        .resizable()
        .allow_highdpi()
        .build()
        .map_err(|e| e.to_string())?;

    let mut canvas = window
        .into_canvas()
        .accelerated()
        .present_vsync()
        .build()
        .map_err(|e| e.to_string())?;

    let texture_creator = canvas.texture_creator();
    let mut texture = texture_creator
        .create_texture_streaming(PixelFormatEnum::IYUV, video_w, video_h)
        .map_err(|e| e.to_string())?;
    let mut texture_dims = (video_w, video_h);

    let mut event_pump = sdl_context.event_pump()?;
    let mut has_frame = false;

    // Mouse / touch tracking state (pointer_id = 0).
    let mut left_down = false;
    let mut last_mouse_logical = (0i32, 0i32);
    let mut last_move_sent = Instant::now() - Duration::from_secs(1);
    let move_min_interval = Duration::from_millis(16);
    let mut pending_wheel_y: i32 = 0;
    let mut last_wheel_sent = Instant::now() - Duration::from_secs(1);
    let wheel_min_interval = Duration::from_millis(90);
    let mut pending_pinch_y: i32 = 0;
    let mut last_pinch_sent = Instant::now() - Duration::from_secs(1);
    let pinch_min_interval = Duration::from_millis(240);

    info!("SDL2 viewer window initialized on main thread");

    'running: loop {
        // 1. Drain UI control notifications from the network session.
        while let Ok(note) = ui_rx.try_recv() {
            match note {
                UiNotification::Connected {
                    device_name,
                    width,
                    height,
                    codec,
                } => {
                    let codec_tag = codec.to_ascii_uppercase();
                    let title = format!("Android Remote — {device_name} [{codec_tag}]");
                    let _ = canvas.window_mut().set_title(&title);
                    if width > 0 && height > 0 {
                        video_w = width;
                        video_h = height;
                    }
                }
                UiNotification::DisplayMetrics {
                    width,
                    height,
                    rotation_deg,
                } => {
                    debug!(width, height, rotation_deg, "UI received DisplayMetrics");
                    if width > 0 && height > 0 {
                        video_w = width;
                        video_h = height;
                    }
                    if left_down {
                        left_down = false;
                        let _ = outbound_tx.try_send(make_touch_envelope(
                            pb::touch_event::Action::Cancel,
                            0,
                            0.5,
                            0.5,
                            0.0,
                        ));
                    }
                }
                UiNotification::Reconnecting {
                    attempt,
                    delay_secs,
                    reason,
                } => {
                    warn!(attempt, delay_secs, %reason, "remote session lost; reconnecting");
                    left_down = false;
                    pending_wheel_y = 0;
                    pending_pinch_y = 0;
                    let _ = canvas.window_mut().set_title(&format!(
                        "Android Remote — Reconnecting (attempt {attempt}, retry in {delay_secs}s)..."
                    ));
                }
                UiNotification::Disconnected(reason) => {
                    warn!(%reason, "remote session disconnected");
                    left_down = false;
                    pending_wheel_y = 0;
                    pending_pinch_y = 0;
                    let _ = canvas
                        .window_mut()
                        .set_title(&format!("Android Remote — Disconnected ({reason})"));
                }
            }
        }

        // Compute logical destination rect for SDL2 mouse events (SDL2 reports mouse coords in logical window space).
        let (logical_w, logical_h) = canvas.window().size();
        let logical_dst = compute_video_rect(logical_w, logical_h, video_w, video_h);

        // 2. Pump SDL2 events on the OS main thread.
        for event in event_pump.poll_iter() {
            match event {
                Event::Quit { .. } => break 'running,

                Event::KeyDown {
                    keycode: Some(Keycode::Q),
                    keymod,
                    ..
                } if keymod.intersects(Mod::LCTRLMOD | Mod::RCTRLMOD) => {
                    break 'running;
                }

                Event::KeyDown {
                    keycode: Some(kc),
                    keymod,
                    repeat,
                    ..
                } => {
                    if let Some(action) = map_shortcut_to_global_action(kc, keymod) {
                        if !repeat {
                            debug!(?action, "sending GlobalAction shortcut");
                            let _ = outbound_tx.try_send(make_global_action_envelope(action));
                        }
                    } else if let Some(android_code) = map_sdl_keycode_to_android(kc, keymod) {
                        let meta = map_sdl_mod_to_android_meta(keymod);
                        let _ = outbound_tx.try_send(make_key_envelope(
                            pb::key_event::Action::Down,
                            android_code,
                            meta,
                        ));
                    }
                }

                Event::KeyUp {
                    keycode: Some(kc),
                    keymod,
                    ..
                } => {
                    if map_shortcut_to_global_action(kc, keymod).is_none() {
                        if let Some(android_code) = map_sdl_keycode_to_android(kc, keymod) {
                            let meta = map_sdl_mod_to_android_meta(keymod);
                            let _ = outbound_tx.try_send(make_key_envelope(
                                pb::key_event::Action::Up,
                                android_code,
                                meta,
                            ));
                        }
                    }
                }

                Event::TextInput { text, .. } => {
                    let mods = sdl_context.keyboard().mod_state();
                    if !text.is_empty()
                        && !mods.intersects(
                            Mod::LCTRLMOD | Mod::RCTRLMOD | Mod::LALTMOD | Mod::RALTMOD | Mod::LGUIMOD | Mod::RGUIMOD,
                        )
                    {
                        debug!(%text, "sending UTF-8 TextInput");
                        let _ = outbound_tx.try_send(make_text_envelope(text));
                    }
                }

                Event::MouseButtonDown {
                    mouse_btn, x, y, ..
                } => {
                    last_mouse_logical = (x, y);
                    match mouse_btn {
                        MouseButton::Left => {
                            if let Some((nx, ny)) = normalize_coords(x, y, logical_dst) {
                                left_down = true;
                                last_move_sent = Instant::now();
                                let _ = outbound_tx.try_send(make_touch_envelope(
                                    pb::touch_event::Action::Down,
                                    0,
                                    nx,
                                    ny,
                                    1.0,
                                ));
                            }
                        }
                        MouseButton::Right => {
                            if let Some(action) = input_cfg.right_click_action {
                                debug!(?action, "right-click -> GlobalAction");
                                let _ = outbound_tx.try_send(make_global_action_envelope(action));
                            }
                        }
                        MouseButton::Middle => {
                            if let Some(action) = input_cfg.middle_click_action {
                                debug!(?action, "middle-click -> GlobalAction");
                                let _ = outbound_tx.try_send(make_global_action_envelope(action));
                            }
                        }
                        _ => {}
                    }
                }

                Event::MouseMotion { x, y, .. } => {
                    last_mouse_logical = (x, y);
                    if left_down && last_move_sent.elapsed() >= move_min_interval {
                        if let Some((nx, ny)) = clamp_coords_for_drag(x, y, logical_dst) {
                            last_move_sent = Instant::now();
                            let _ = outbound_tx.try_send(make_touch_envelope(
                                pb::touch_event::Action::Move,
                                0,
                                nx,
                                ny,
                                1.0,
                            ));
                        }
                    }
                }

                Event::MouseButtonUp {
                    mouse_btn: MouseButton::Left,
                    x,
                    y,
                    ..
                } => {
                    last_mouse_logical = (x, y);
                    if left_down {
                        left_down = false;
                        if let Some((nx, ny)) = clamp_coords_for_drag(x, y, logical_dst) {
                            let _ = outbound_tx.try_send(make_touch_envelope(
                                pb::touch_event::Action::Up,
                                0,
                                nx,
                                ny,
                                0.0,
                            ));
                        }
                    }
                }

                Event::MouseWheel { y, .. } if !left_down && y != 0 => {
                    let mods = sdl_context.keyboard().mod_state();
                    if mods.intersects(Mod::LCTRLMOD | Mod::RCTRLMOD) {
                        pending_pinch_y = pending_pinch_y.saturating_add(y).clamp(-3, 3);
                    } else {
                        pending_wheel_y = pending_wheel_y.saturating_add(y).clamp(-3, 3);
                    }
                }

                Event::Window {
                    win_event: WindowEvent::Resized(w, h),
                    ..
                } => {
                    let drawable = canvas.output_size().unwrap_or((w as u32, h as u32));
                    debug!(
                        logical_w = w,
                        logical_h = h,
                        drawable_w = drawable.0,
                        drawable_h = drawable.1,
                        "SDL2 window resized"
                    );
                }
                _ => {}
            }
        }

        // Flush accumulated mouse-wheel notches at most once per wheel_min_interval so rapid
        // scrolling never interrupts an in-flight Android Accessibility gesture.
        if !left_down && pending_wheel_y != 0 && last_wheel_sent.elapsed() >= wheel_min_interval {
            let wheel_y = pending_wheel_y;
            pending_wheel_y = 0;
            let (mx, my) = last_mouse_logical;
            if let Some((nx, ny)) = normalize_coords(mx, my, logical_dst) {
                last_wheel_sent = Instant::now();
                for env in build_scroll_swipe_envelopes(nx, ny, wheel_y) {
                    let _ = outbound_tx.try_send(env);
                }
            }
        }

        // Flush accumulated Ctrl+MouseWheel pinch-to-zoom notches with pacing matching Android's 180ms gesture.
        if !left_down && pending_pinch_y != 0 && last_pinch_sent.elapsed() >= pinch_min_interval {
            let pinch_y = pending_pinch_y;
            pending_pinch_y = 0;
            let (mx, my) = last_mouse_logical;
            if let Some((nx, ny)) = normalize_coords(mx, my, logical_dst) {
                last_pinch_sent = Instant::now();
                for env in build_pinch_zoom_envelopes(nx, ny, pinch_y) {
                    let _ = outbound_tx.try_send(env);
                }
            }
        }

        // 3. Drain incoming audio chunks on the main thread for SDL2 AudioQueue playback.
        while let Ok(audio_ev) = audio_rx.try_recv() {
            audio_player.handle_event(audio_ev);
        }

        // 4. Drain decoded frames and keep only the newest frame for lowest latency.
        let mut latest_frame: Option<DecodedFrame> = None;
        while let Ok(frame) = frame_rx.try_recv() {
            latest_frame = Some(frame);
        }
        let had_new_frame = latest_frame.is_some();

        if let Some(frame) = latest_frame {
            if frame.width > 0 && frame.height > 0 {
                video_w = frame.width;
                video_h = frame.height;
                if texture_dims != (video_w, video_h) {
                    info!(video_w, video_h, "recreating SDL2 IYUV texture for new dimensions");
                    texture = texture_creator
                        .create_texture_streaming(PixelFormatEnum::IYUV, video_w, video_h)
                        .map_err(|e| e.to_string())?;
                    texture_dims = (video_w, video_h);
                }

                if let Err(err) = texture.update_yuv(
                    None,
                    &frame.y_plane,
                    frame.y_stride,
                    &frame.u_plane,
                    frame.u_stride,
                    &frame.v_plane,
                    frame.v_stride,
                ) {
                    warn!(%err, "failed to update SDL2 YUV texture");
                } else {
                    has_frame = true;
                }
            }
        }

        // 4. Render fitted frame (or black letterbox background while awaiting first keyframe).
        canvas.set_draw_color(Color::RGB(0, 0, 0));
        canvas.clear();

        if has_frame {
            let (win_w, win_h) = canvas.output_size().map_err(|e| e.to_string())?;
            let (dx, dy, dw, dh) = compute_video_rect(win_w, win_h, video_w, video_h);
            let dst = Rect::new(dx, dy, dw, dh);
            canvas.copy(&texture, None, Some(dst))?;
        }

        canvas.present();

        // Avoid busy-spinning when no new frame arrived or VSync does not block (e.g., minimized).
        if !has_frame {
            std::thread::sleep(Duration::from_millis(8));
        } else if !had_new_frame {
            std::thread::sleep(Duration::from_millis(2));
        }
    }

    video_subsystem.text_input().stop();
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pillarbox_portrait_video_in_landscape_window() {
        // 1080x1920 (9:16) inside 1920x1080 window -> height = 1080, width = 608, x = 656
        let (x, y, w, h) = compute_video_rect(1920, 1080, 1080, 1920);
        assert_eq!(h, 1080);
        assert_eq!(w, 608);
        assert_eq!(x, 656);
        assert_eq!(y, 0);
    }

    #[test]
    fn letterbox_landscape_video_in_portrait_window() {
        // 1920x1080 (16:9) inside 800x1200 window -> width = 800, height = 450, y = 375
        let (x, y, w, h) = compute_video_rect(800, 1200, 1920, 1080);
        assert_eq!(w, 800);
        assert_eq!(h, 450);
        assert_eq!(x, 0);
        assert_eq!(y, 375);
    }

    #[test]
    fn normalize_coords_inside_and_outside_rect() {
        let dst = (100, 50, 400, 800);
        assert_eq!(normalize_coords(99, 50, dst), None);
        assert_eq!(normalize_coords(501, 50, dst), None);
        assert_eq!(normalize_coords(100, 49, dst), None);
        assert_eq!(normalize_coords(100, 851, dst), None);

        assert_eq!(normalize_coords(100, 50, dst), Some((0.0, 0.0)));
        assert_eq!(normalize_coords(300, 450, dst), Some((0.5, 0.5)));
        assert_eq!(normalize_coords(500, 850, dst), Some((1.0, 1.0)));
    }
}
