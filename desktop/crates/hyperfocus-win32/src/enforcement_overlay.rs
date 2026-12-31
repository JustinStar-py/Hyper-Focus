#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EnforcementOverlayConfig {
    /// When `true` and `app_block_name` is `None`, NO close button is shown and both `Esc` and
    /// `Alt+F4` (`WM_CLOSE`) are ignored until `release_epoch_ms` is reached or `hide()` is called.
    pub strict: bool,
    /// If set, displays an app-specific block cover (e.g. `discord.exe`) with a "بازگشت به دسکتاپ"
    /// button after the blocked app has been minimized.
    pub app_block_name: Option<String>,
    pub title_fa: String,
    pub subtitle_fa: String,
    pub release_epoch_ms: Option<i64>,
}

#[cfg(windows)]
mod imp {
    use super::EnforcementOverlayConfig;
    use crate::clock::wall_time_ms;
    use hyperfocus_core::{format_tehran_clock_fa, to_persian_digits};
    use std::cell::RefCell;
    use std::mem::size_of;
    use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
    use std::sync::{Arc, Mutex, Once};
    use std::thread::JoinHandle;
    use windows::core::{w, BOOL, PCWSTR};
    use windows::Win32::Foundation::{COLORREF, HINSTANCE, HWND, LPARAM, LRESULT, RECT, WPARAM};
    use windows::Win32::Graphics::Gdi::{
        BeginPaint, CreateFontW, CreatePen, CreateSolidBrush, DeleteObject, DrawTextW, EndPaint,
        EnumDisplayMonitors, FillRect, GetMonitorInfoW, InvalidateRect, RoundRect, SelectObject,
        SetBkMode, SetTextColor, UpdateWindow, CLEARTYPE_QUALITY, CLIP_DEFAULT_PRECIS,
        DEFAULT_CHARSET, DEFAULT_PITCH, DT_CENTER, DT_RTLREADING, DT_SINGLELINE, DT_VCENTER,
        DT_WORDBREAK, FF_SWISS, FW_BOLD, FW_NORMAL, HDC, HFONT, HMONITOR, MONITORINFO,
        OUT_DEFAULT_PRECIS, PAINTSTRUCT, PS_SOLID, TRANSPARENT,
    };
    use windows::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows::Win32::System::Threading::GetCurrentThreadId;
    use windows::Win32::UI::HiDpi::GetDpiForWindow;
    use windows::Win32::UI::Input::KeyboardAndMouse::{SetFocus, VK_ESCAPE};
    use windows::Win32::UI::WindowsAndMessaging::{
        BringWindowToTop, CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW,
        GetClientRect, GetMessageW, KillTimer, LoadCursorW, PostQuitMessage, PostThreadMessageW,
        RegisterClassExW, SendMessageW, SetForegroundWindow, SetTimer, SetWindowPos, ShowWindow,
        TranslateMessage, BN_CLICKED, BS_PUSHBUTTON, CS_HREDRAW, CS_VREDRAW, HMENU, HWND_TOPMOST,
        IDC_ARROW, MSG, SWP_SHOWWINDOW, SW_SHOW, WINDOW_STYLE, WM_ACTIVATEAPP, WM_APP, WM_CLOSE,
        WM_COMMAND, WM_DESTROY, WM_ENDSESSION, WM_KEYDOWN, WM_PAINT, WM_QUERYENDSESSION,
        WM_SETFONT, WM_TIMER, WNDCLASSEXW, WS_CHILD, WS_EX_LAYOUTRTL, WS_EX_TOOLWINDOW,
        WS_EX_TOPMOST, WS_POPUP, WS_TABSTOP, WS_VISIBLE,
    };

    const OVERLAY_CLASS_NAME: PCWSTR = w!("HyperFocusStrictEnforcementOverlayV2");
    const ACTION_BUTTON_ID: usize = 4101;
    const TICK_TIMER_ID: usize = 10;
    const WM_HF_UPDATE: u32 = WM_APP + 1;
    const WM_HF_REASSERT: u32 = WM_APP + 2;
    const WM_HF_HIDE: u32 = WM_APP + 3;

    static CLASS_REGISTERED: Once = Once::new();

    struct ActiveOverlayState {
        config: EnforcementOverlayConfig,
        windows: Vec<(HWND, RECT)>,
        button_fonts: Vec<HFONT>,
        primary_hwnd: Option<HWND>,
    }

    thread_local! {
        static LIVE_OVERLAY: RefCell<Option<ActiveOverlayState>> = const { RefCell::new(None) };
    }

    fn rgb(r: u8, g: u8, b: u8) -> COLORREF {
        COLORREF((r as u32) | ((g as u32) << 8) | ((b as u32) << 16))
    }

    fn scale_dpi(px: i32, dpi: u32) -> i32 {
        (((px as i64 * dpi as i64) + 48) / 96_i64) as i32
    }

    fn to_wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    fn create_persian_font(height_px: i32, bold: bool) -> HFONT {
        // SAFETY: Standard GDI font handle; caller deletes via DeleteObject.
        unsafe {
            CreateFontW(
                -height_px,
                0,
                0,
                0,
                if bold {
                    FW_BOLD.0 as i32
                } else {
                    FW_NORMAL.0 as i32
                },
                0,
                0,
                0,
                DEFAULT_CHARSET,
                OUT_DEFAULT_PRECIS,
                CLIP_DEFAULT_PRECIS,
                CLEARTYPE_QUALITY,
                (DEFAULT_PITCH.0 | FF_SWISS.0) as u32,
                w!("Segoe UI"),
            )
        }
    }

    fn format_countdown_fa(remaining_ms: i64) -> String {
        let total_sec = (remaining_ms.max(0) + 999) / 1000;
        let h = total_sec / 3600;
        let m = (total_sec % 3600) / 60;
        let s = total_sec % 60;
        if h > 0 {
            to_persian_digits(&format!("{h:02}:{m:02}:{s:02}"))
        } else {
            to_persian_digits(&format!("{m:02}:{s:02}"))
        }
    }

    fn allows_user_dismiss(cfg: &EnforcementOverlayConfig) -> bool {
        // Strict full-device focus / strict timer has ZERO user dismiss button/hotkey!
        // App-block cover and non-strict focus allow returning to desktop (blocked app stays minimized).
        cfg.app_block_name.is_some() || !cfg.strict
    }

    fn destroy_all_windows() {
        let taken = LIVE_OVERLAY.with(|cell| cell.borrow_mut().take());
        if let Some(st) = taken {
            for (hwnd, _) in st.windows {
                // SAFETY: Every HWND was created on this overlay thread.
                unsafe {
                    let _ = KillTimer(Some(hwnd), TICK_TIMER_ID);
                    let _ = DestroyWindow(hwnd);
                }
            }
            for font in st.button_fonts {
                // SAFETY: Fonts created by CreateFontW and windows using them are now destroyed.
                let _ = unsafe { DeleteObject(font.into()) };
            }
        }
        // SAFETY: Exits this overlay thread's GetMessageW loop cleanly.
        unsafe {
            PostQuitMessage(0);
        }
    }

    fn bring_overlays_to_top() {
        let (windows, primary) = LIVE_OVERLAY.with(|cell| {
            cell.borrow()
                .as_ref()
                .map(|s| (s.windows.clone(), s.primary_hwnd))
                .unwrap_or_default()
        });
        for (hwnd, rect) in windows {
            let w = (rect.right - rect.left).max(320);
            let h = (rect.bottom - rect.top).max(240);
            // SAFETY: Re-asserts HWND_TOPMOST and exact monitor bounds on our own overlay windows.
            unsafe {
                let _ = ShowWindow(hwnd, SW_SHOW);
                let _ = SetWindowPos(
                    hwnd,
                    Some(HWND_TOPMOST),
                    rect.left,
                    rect.top,
                    w,
                    h,
                    SWP_SHOWWINDOW,
                );
                let _ = BringWindowToTop(hwnd);
            }
        }
        if let Some(p) = primary {
            // SAFETY: Focuses our own primary overlay window.
            unsafe {
                let _ = SetForegroundWindow(p);
                let _ = SetFocus(Some(p));
            }
        }
    }

    fn repaint_all_windows() {
        let windows = LIVE_OVERLAY.with(|cell| {
            cell.borrow()
                .as_ref()
                .map(|s| s.windows.clone())
                .unwrap_or_default()
        });
        for (hwnd, _) in windows {
            // SAFETY: Invalidates our own overlay window to trigger WM_PAINT.
            unsafe {
                let _ = InvalidateRect(Some(hwnd), None, false);
            }
        }
    }

    unsafe fn paint_strict_overlay(hwnd: HWND) {
        let mut ps = PAINTSTRUCT::default();
        let hdc = BeginPaint(hwnd, &mut ps);
        if hdc.is_invalid() {
            return;
        }

        let cfg = LIVE_OVERLAY.with(|cell| cell.borrow().as_ref().map(|s| s.config.clone()));
        let Some(cfg) = cfg else {
            let _ = EndPaint(hwnd, &ps);
            return;
        };

        let mut rc = RECT::default();
        let _ = GetClientRect(hwnd, &mut rc);
        let width = rc.right - rc.left;
        let height = rc.bottom - rc.top;

        let dpi = {
            let d = GetDpiForWindow(hwnd);
            if d == 0 {
                96
            } else {
                d
            }
        };

        // Deep midnight navy (#070B14)
        let bg_brush = CreateSolidBrush(rgb(0x07, 0x0B, 0x14));
        FillRect(hdc, &rc, bg_brush);
        let _ = DeleteObject(bg_brush.into());

        let has_btn = allows_user_dismiss(&cfg);
        let card_w = scale_dpi(580, dpi)
            .min(width - scale_dpi(48, dpi))
            .max(scale_dpi(320, dpi));
        let card_h = scale_dpi(if has_btn { 360 } else { 320 }, dpi)
            .min(height - scale_dpi(48, dpi))
            .max(scale_dpi(260, dpi));
        let card_left = (width - card_w) / 2;
        let card_top = (height - card_h) / 2;
        let card_right = card_left + card_w;
        let card_bottom = card_top + card_h;

        let border_color = if cfg.strict && cfg.app_block_name.is_none() {
            rgb(0xFF, 0x7B, 0x89) // crisp danger/strict crimson accent border
        } else if cfg.app_block_name.is_some() {
            rgb(0xFF, 0xC8, 0x5C) // amber app-block border
        } else {
            rgb(0x3B, 0x52, 0x7E)
        };

        let card_brush = CreateSolidBrush(rgb(0x10, 0x18, 0x29));
        let card_pen = CreatePen(PS_SOLID, scale_dpi(2, dpi).max(1), border_color);
        let old_b = SelectObject(hdc, card_brush.into());
        let old_p = SelectObject(hdc, card_pen.into());
        let radius = scale_dpi(18, dpi);
        let _ = RoundRect(
            hdc,
            card_left,
            card_top,
            card_right,
            card_bottom,
            radius,
            radius,
        );
        SelectObject(hdc, old_b);
        SelectObject(hdc, old_p);
        let _ = DeleteObject(card_brush.into());
        let _ = DeleteObject(card_pen.into());

        // Pixel lock / moon emblem badge
        let badge_sz = scale_dpi(48, dpi);
        let badge_left = (width - badge_sz) / 2;
        let badge_top = card_top + scale_dpi(26, dpi);
        let badge_fill = if cfg.strict && cfg.app_block_name.is_none() {
            rgb(0x35, 0x16, 0x20)
        } else {
            rgb(0x19, 0x30, 0x56)
        };
        let badge_brush = CreateSolidBrush(badge_fill);
        let badge_pen = CreatePen(PS_SOLID, 1, border_color);
        let old_b2 = SelectObject(hdc, badge_brush.into());
        let old_p2 = SelectObject(hdc, badge_pen.into());
        let _ = RoundRect(
            hdc,
            badge_left,
            badge_top,
            badge_left + badge_sz,
            badge_top + badge_sz,
            scale_dpi(12, dpi),
            scale_dpi(12, dpi),
        );
        SelectObject(hdc, old_b2);
        SelectObject(hdc, old_p2);
        let _ = DeleteObject(badge_brush.into());
        let _ = DeleteObject(badge_pen.into());

        // Pixel padlock icon inside badge
        let cell = (badge_sz / 8).max(2);
        let gx = badge_left + cell;
        let gy = badge_top + cell;
        let icon_brush = CreateSolidBrush(if cfg.strict && cfg.app_block_name.is_none() {
            rgb(0xFF, 0x7B, 0x89)
        } else {
            rgb(0x86, 0xBF, 0xFF)
        });
        let lock_cells: [(i32, i32); 18] = [
            (2, 0),
            (3, 0),
            (1, 1),
            (4, 1),
            (1, 2),
            (4, 2),
            (1, 3),
            (2, 3),
            (3, 3),
            (4, 3),
            (1, 4),
            (2, 4),
            (3, 4),
            (4, 4),
            (1, 5),
            (2, 5),
            (3, 5),
            (4, 5),
        ];
        for (cx, cy) in lock_cells {
            let r = RECT {
                left: gx + cx * cell,
                top: gy + cy * cell,
                right: gx + (cx + 1) * cell,
                bottom: gy + (cy + 1) * cell,
            };
            FillRect(hdc, &r, icon_brush);
        }
        let _ = DeleteObject(icon_brush.into());

        let _ = SetBkMode(hdc, TRANSPARENT);

        // Title
        let title_font = create_persian_font(scale_dpi(24, dpi), true);
        let old_f1 = SelectObject(hdc, title_font.into());
        SetTextColor(hdc, rgb(0xF0, 0xF4, 0xFF));
        let mut title_rc = RECT {
            left: card_left + scale_dpi(24, dpi),
            top: badge_top + badge_sz + scale_dpi(16, dpi),
            right: card_right - scale_dpi(24, dpi),
            bottom: badge_top + badge_sz + scale_dpi(54, dpi),
        };
        let mut title = to_wide(&cfg.title_fa);
        let title_len = title.len() - 1;
        DrawTextW(
            hdc,
            &mut title[..title_len],
            &mut title_rc,
            DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_RTLREADING,
        );
        SelectObject(hdc, old_f1);
        let _ = DeleteObject(title_font.into());

        // Live countdown (large tabular digits)
        let countdown_font = create_persian_font(scale_dpi(38, dpi), true);
        let old_f2 = SelectObject(hdc, countdown_font.into());
        SetTextColor(
            hdc,
            if cfg.strict && cfg.app_block_name.is_none() {
                rgb(0xFF, 0xC8, 0x5C)
            } else {
                rgb(0x86, 0xBF, 0xFF)
            },
        );
        let mut cd_rc = RECT {
            left: card_left + scale_dpi(24, dpi),
            top: title_rc.bottom + scale_dpi(10, dpi),
            right: card_right - scale_dpi(24, dpi),
            bottom: title_rc.bottom + scale_dpi(62, dpi),
        };
        let now = wall_time_ms();
        let cd_text = match cfg.release_epoch_ms {
            Some(rel) => format_countdown_fa(rel.saturating_sub(now)),
            None => "قفل فعال".to_string(),
        };
        let mut cd_wide = to_wide(&cd_text);
        let cd_len = cd_wide.len() - 1;
        DrawTextW(
            hdc,
            &mut cd_wide[..cd_len],
            &mut cd_rc,
            DT_CENTER | DT_VCENTER | DT_SINGLELINE,
        );
        SelectObject(hdc, old_f2);
        let _ = DeleteObject(countdown_font.into());

        // Subtitle + release clock
        let body_font = create_persian_font(scale_dpi(15, dpi), false);
        let old_f3 = SelectObject(hdc, body_font.into());
        SetTextColor(hdc, rgb(0x9F, 0xB0, 0xD0));
        let mut sub_rc = RECT {
            left: card_left + scale_dpi(28, dpi),
            top: cd_rc.bottom + scale_dpi(10, dpi),
            right: card_right - scale_dpi(28, dpi),
            bottom: cd_rc.bottom + scale_dpi(78, dpi),
        };
        let full_sub = match cfg.release_epoch_ms {
            Some(rel) => format!(
                "{}\nپایان جلسه: ساعت {} (به وقت ایران)",
                cfg.subtitle_fa,
                format_tehran_clock_fa(rel)
            ),
            None => cfg.subtitle_fa.clone(),
        };
        let mut sub_wide = to_wide(&full_sub);
        let sub_len = sub_wide.len() - 1;
        DrawTextW(
            hdc,
            &mut sub_wide[..sub_len],
            &mut sub_rc,
            DT_CENTER | DT_WORDBREAK | DT_RTLREADING,
        );
        SelectObject(hdc, old_f3);
        let _ = DeleteObject(body_font.into());

        let _ = EndPaint(hwnd, &ps);
    }

    unsafe extern "system" fn strict_overlay_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_PAINT => {
                paint_strict_overlay(hwnd);
                LRESULT(0)
            }
            WM_QUERYENDSESSION => {
                // Always allow Windows shutdown / restart / sign-out cleanly.
                LRESULT(1)
            }
            WM_ENDSESSION => {
                if wparam.0 != 0 {
                    destroy_all_windows();
                }
                LRESULT(0)
            }
            WM_CLOSE => {
                // STRICT MODE: ignore Alt+F4 completely during active strict full-screen focus!
                let can_close = LIVE_OVERLAY.with(|cell| {
                    cell.borrow()
                        .as_ref()
                        .map(|s| allows_user_dismiss(&s.config))
                        .unwrap_or(true)
                });
                if can_close {
                    destroy_all_windows();
                }
                LRESULT(0)
            }
            WM_KEYDOWN => {
                if wparam.0 as u16 == VK_ESCAPE.0 {
                    let can_close = LIVE_OVERLAY.with(|cell| {
                        cell.borrow()
                            .as_ref()
                            .map(|s| allows_user_dismiss(&s.config))
                            .unwrap_or(false)
                    });
                    if can_close {
                        destroy_all_windows();
                    }
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_COMMAND => {
                let control_id = wparam.0 & 0xFFFF;
                let notify_code = ((wparam.0 >> 16) & 0xFFFF) as u32;
                if control_id == ACTION_BUTTON_ID && notify_code == BN_CLICKED {
                    let can_close = LIVE_OVERLAY.with(|cell| {
                        cell.borrow()
                            .as_ref()
                            .map(|s| allows_user_dismiss(&s.config))
                            .unwrap_or(false)
                    });
                    if can_close {
                        destroy_all_windows();
                    }
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_ACTIVATEAPP => {
                // If another window steals focus during strict full-device focus, snap right back!
                if wparam.0 == 0 {
                    let strict_full = LIVE_OVERLAY.with(|cell| {
                        cell.borrow()
                            .as_ref()
                            .map(|s| s.config.strict && s.config.app_block_name.is_none())
                            .unwrap_or(false)
                    });
                    if strict_full {
                        bring_overlays_to_top();
                    }
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_TIMER => {
                if wparam.0 == TICK_TIMER_ID {
                    let (expired, strict_full) = LIVE_OVERLAY.with(|cell| {
                        if let Some(s) = cell.borrow().as_ref() {
                            let exp = s
                                .config
                                .release_epoch_ms
                                .is_some_and(|rel| wall_time_ms() >= rel);
                            let sf = s.config.strict && s.config.app_block_name.is_none();
                            (exp, sf)
                        } else {
                            (true, false)
                        }
                    });
                    if expired {
                        destroy_all_windows();
                    } else {
                        if strict_full {
                            bring_overlays_to_top();
                        }
                        repaint_all_windows();
                    }
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_DESTROY => LRESULT(0),
            _ => DefWindowProcW(hwnd, msg, wparam, lparam),
        }
    }

    unsafe extern "system" fn enum_monitors_proc(
        hmonitor: HMONITOR,
        _hdc: HDC,
        _rect: *mut RECT,
        lparam: LPARAM,
    ) -> BOOL {
        let monitors = &mut *(lparam.0 as *mut Vec<RECT>);
        let mut info = MONITORINFO {
            cbSize: size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        if GetMonitorInfoW(hmonitor, &mut info).as_bool() {
            monitors.push(info.rcMonitor);
        }
        BOOL(1)
    }

    pub struct EnforcementOverlayController {
        visible: Arc<AtomicBool>,
        thread_id: Arc<AtomicU32>,
        desired_config: Arc<Mutex<Option<EnforcementOverlayConfig>>>,
        join_handle: Mutex<Option<JoinHandle<()>>>,
    }

    impl EnforcementOverlayController {
        pub fn new() -> Self {
            Self {
                visible: Arc::new(AtomicBool::new(false)),
                thread_id: Arc::new(AtomicU32::new(0)),
                desired_config: Arc::new(Mutex::new(None)),
                join_handle: Mutex::new(None),
            }
        }

        pub fn is_visible(&self) -> bool {
            self.visible.load(Ordering::SeqCst)
        }

        pub fn show_or_update(&self, config: EnforcementOverlayConfig) {
            let needs_recreate = {
                let mut guard = match self.desired_config.lock() {
                    Ok(g) => g,
                    Err(_) => return,
                };
                let prev_btn = guard.as_ref().map(allows_user_dismiss);
                let next_btn = allows_user_dismiss(&config);
                *guard = Some(config);
                prev_btn.is_some() && prev_btn != Some(next_btn)
            };

            if needs_recreate && self.is_visible() {
                self.hide();
            }

            let tid = self.thread_id.load(Ordering::SeqCst);
            if self.is_visible() && tid != 0 {
                // Already visible: update in-place without recreating windows.
                // SAFETY: Posts custom WM_HF_UPDATE to our active overlay thread.
                let _ = unsafe { PostThreadMessageW(tid, WM_HF_UPDATE, WPARAM(0), LPARAM(0)) };
                return;
            }

            let mut slot = match self.join_handle.lock() {
                Ok(g) => g,
                Err(_) => return,
            };
            if let Some(old) = slot.take() {
                let _ = old.join();
            }

            let vis_flag = Arc::clone(&self.visible);
            let tid_slot = Arc::clone(&self.thread_id);
            let cfg_arc = Arc::clone(&self.desired_config);
            vis_flag.store(true, Ordering::SeqCst);

            let handle = std::thread::Builder::new()
                .name("hf-strict-overlay".to_string())
                .spawn(move || {
                    struct VisibleReset(Arc<AtomicBool>, Arc<AtomicU32>);
                    impl Drop for VisibleReset {
                        fn drop(&mut self) {
                            self.0.store(false, Ordering::SeqCst);
                            self.1.store(0, Ordering::SeqCst);
                        }
                    }
                    let _reset = VisibleReset(vis_flag, Arc::clone(&tid_slot));

                    let initial_cfg = match cfg_arc.lock().ok().and_then(|g| g.clone()) {
                        Some(c) => c,
                        None => return,
                    };

                    // SAFETY: Current thread ID and module handle.
                    let tid = unsafe { GetCurrentThreadId() };
                    tid_slot.store(tid, Ordering::SeqCst);
                    let hmod = match unsafe { GetModuleHandleW(PCWSTR::null()) } {
                        Ok(h) => h,
                        Err(_) => return,
                    };
                    let hinstance: HINSTANCE = hmod.into();

                    CLASS_REGISTERED.call_once(|| {
                        // SAFETY: Registering top-level strict overlay window class once.
                        unsafe {
                            let cursor = LoadCursorW(None, IDC_ARROW).unwrap_or_default();
                            let wc = WNDCLASSEXW {
                                cbSize: size_of::<WNDCLASSEXW>() as u32,
                                style: CS_HREDRAW | CS_VREDRAW,
                                lpfnWndProc: Some(strict_overlay_wnd_proc),
                                hInstance: hinstance,
                                hCursor: cursor,
                                lpszClassName: OVERLAY_CLASS_NAME,
                                ..Default::default()
                            };
                            let _ = RegisterClassExW(&wc);
                        }
                    });

                    let mut monitors: Vec<RECT> = Vec::new();
                    // SAFETY: Synchronous EnumDisplayMonitors populates `monitors`.
                    let _ = unsafe {
                        EnumDisplayMonitors(
                            None,
                            None,
                            Some(enum_monitors_proc),
                            LPARAM(&mut monitors as *mut Vec<RECT> as isize),
                        )
                    };
                    if monitors.is_empty() {
                        monitors.push(RECT {
                            left: 0,
                            top: 0,
                            right: 1280,
                            bottom: 720,
                        });
                    }

                    let show_btn = allows_user_dismiss(&initial_cfg);
                    let btn_label = if initial_cfg.app_block_name.is_some() {
                        w!("بازگشت به دسکتاپ")
                    } else {
                        w!("بستن موقت")
                    };

                    let mut created_windows = Vec::with_capacity(monitors.len());
                    let mut button_fonts = Vec::new();

                    LIVE_OVERLAY.with(|cell| {
                        *cell.borrow_mut() = Some(ActiveOverlayState {
                            config: initial_cfg.clone(),
                            windows: Vec::new(),
                            button_fonts: Vec::new(),
                            primary_hwnd: None,
                        });
                    });

                    for (idx, rect) in monitors.iter().enumerate() {
                        let w = (rect.right - rect.left).max(320);
                        let h = (rect.bottom - rect.top).max(240);
                        // SAFETY: Creating topmost popup overlay window covering this monitor.
                        let hwnd = match unsafe {
                            CreateWindowExW(
                                WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_LAYOUTRTL,
                                OVERLAY_CLASS_NAME,
                                w!("هایپرفوکوس — حالت تمرکز"),
                                WS_POPUP | WS_VISIBLE,
                                rect.left,
                                rect.top,
                                w,
                                h,
                                None,
                                None,
                                Some(hinstance),
                                None,
                            )
                        } {
                            Ok(h) => h,
                            Err(_) => continue,
                        };

                        if show_btn {
                            let dpi = {
                                // SAFETY: `hwnd` is valid.
                                let d = unsafe { GetDpiForWindow(hwnd) };
                                if d == 0 {
                                    96
                                } else {
                                    d
                                }
                            };
                            let card_h = scale_dpi(360, dpi)
                                .min(h - scale_dpi(48, dpi))
                                .max(scale_dpi(260, dpi));
                            let card_top = (h - card_h) / 2;
                            let btn_w = scale_dpi(210, dpi);
                            let btn_h = scale_dpi(40, dpi);
                            let btn_x = (w - btn_w) / 2;
                            let btn_y = card_top + card_h - scale_dpi(58, dpi);

                            // SAFETY: Child button owned by `hwnd` (only created when dismiss allowed).
                            if let Ok(btn) = unsafe {
                                CreateWindowExW(
                                    WS_EX_LAYOUTRTL,
                                    w!("BUTTON"),
                                    btn_label,
                                    WS_CHILD
                                        | WS_VISIBLE
                                        | WS_TABSTOP
                                        | WINDOW_STYLE(BS_PUSHBUTTON as u32),
                                    btn_x,
                                    btn_y,
                                    btn_w,
                                    btn_h,
                                    Some(hwnd),
                                    Some(HMENU(ACTION_BUTTON_ID as *mut _)),
                                    Some(hinstance),
                                    None,
                                )
                            } {
                                let font = create_persian_font(scale_dpi(14, dpi), true);
                                button_fonts.push(font);
                                // SAFETY: Sets Persian font on child button.
                                unsafe {
                                    let _ = SendMessageW(
                                        btn,
                                        WM_SETFONT,
                                        Some(WPARAM(font.0 as usize)),
                                        Some(LPARAM(1)),
                                    );
                                }
                            }
                        }

                        // SAFETY: Show and paint overlay window.
                        let tick_ms = if initial_cfg.strict && initial_cfg.app_block_name.is_none()
                        {
                            500
                        } else {
                            1_000
                        };
                        unsafe {
                            let _ = ShowWindow(hwnd, SW_SHOW);
                            let _ = UpdateWindow(hwnd);
                            if idx == 0 {
                                let _ = SetForegroundWindow(hwnd);
                                let _ = SetFocus(Some(hwnd));
                                SetTimer(Some(hwnd), TICK_TIMER_ID, tick_ms, None);
                            }
                        }
                        created_windows.push((hwnd, *rect));
                    }

                    LIVE_OVERLAY.with(|cell| {
                        if let Some(st) = cell.borrow_mut().as_mut() {
                            st.primary_hwnd = created_windows.first().map(|(h, _)| *h);
                            st.windows = created_windows;
                            st.button_fonts = button_fonts;
                        }
                    });

                    let mut msg = MSG::default();
                    // SAFETY: Standard Win32 message loop for this overlay thread.
                    while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
                        if msg.message == WM_KEYDOWN && msg.wParam.0 as u16 == VK_ESCAPE.0 {
                            let can_close = LIVE_OVERLAY.with(|cell| {
                                cell.borrow()
                                    .as_ref()
                                    .map(|s| allows_user_dismiss(&s.config))
                                    .unwrap_or(false)
                            });
                            if can_close {
                                destroy_all_windows();
                            }
                            continue;
                        }
                        if msg.hwnd.0.is_null() {
                            match msg.message {
                                WM_HF_UPDATE => {
                                    if let Some(latest) =
                                        cfg_arc.lock().ok().and_then(|g| g.clone())
                                    {
                                        LIVE_OVERLAY.with(|cell| {
                                            if let Some(st) = cell.borrow_mut().as_mut() {
                                                st.config = latest;
                                            }
                                        });
                                        repaint_all_windows();
                                        bring_overlays_to_top();
                                    }
                                    continue;
                                }
                                WM_HF_REASSERT => {
                                    bring_overlays_to_top();
                                    continue;
                                }
                                WM_HF_HIDE => {
                                    destroy_all_windows();
                                    continue;
                                }
                                _ => {}
                            }
                        }
                        unsafe {
                            let _ = TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                    }

                    // Ensure cleanup if loop exited via WM_QUIT externally.
                    let leftover = LIVE_OVERLAY.with(|cell| cell.borrow_mut().take());
                    if let Some(st) = leftover {
                        for (hwnd, _) in st.windows {
                            unsafe {
                                let _ = KillTimer(Some(hwnd), TICK_TIMER_ID);
                                let _ = DestroyWindow(hwnd);
                            }
                        }
                        for font in st.button_fonts {
                            let _ = unsafe { DeleteObject(font.into()) };
                        }
                    }
                })
                .ok();

            *slot = handle;
        }

        pub fn reassert_topmost(&self) {
            let tid = self.thread_id.load(Ordering::SeqCst);
            if self.is_visible() && tid != 0 {
                // SAFETY: Signals the active overlay thread to re-assert HWND_TOPMOST.
                let _ = unsafe { PostThreadMessageW(tid, WM_HF_REASSERT, WPARAM(0), LPARAM(0)) };
            }
        }

        pub fn hide(&self) {
            if let Ok(mut guard) = self.desired_config.lock() {
                *guard = None;
            }
            let tid = self.thread_id.load(Ordering::SeqCst);
            if tid != 0 {
                // SAFETY: Signals overlay thread to destroy all windows and exit cleanly.
                let _ = unsafe { PostThreadMessageW(tid, WM_HF_HIDE, WPARAM(0), LPARAM(0)) };
            }
            if let Ok(mut slot) = self.join_handle.lock() {
                if let Some(handle) = slot.take() {
                    let _ = handle.join();
                }
            }
        }
    }

    impl Default for EnforcementOverlayController {
        fn default() -> Self {
            Self::new()
        }
    }

    impl Drop for EnforcementOverlayController {
        fn drop(&mut self) {
            self.hide();
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::EnforcementOverlayConfig;
    use std::sync::atomic::{AtomicBool, Ordering};

    pub struct EnforcementOverlayController {
        visible: AtomicBool,
    }

    impl EnforcementOverlayController {
        pub fn new() -> Self {
            Self {
                visible: AtomicBool::new(false),
            }
        }

        pub fn is_visible(&self) -> bool {
            self.visible.load(Ordering::SeqCst)
        }

        pub fn show_or_update(&self, _config: EnforcementOverlayConfig) {
            self.visible.store(true, Ordering::SeqCst);
        }

        pub fn reassert_topmost(&self) {}

        pub fn hide(&self) {
            self.visible.store(false, Ordering::SeqCst);
        }
    }

    impl Default for EnforcementOverlayController {
        fn default() -> Self {
            Self::new()
        }
    }
}

pub use imp::EnforcementOverlayController;
