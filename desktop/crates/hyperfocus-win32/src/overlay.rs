#[cfg(windows)]
mod imp {
    use hyperfocus_core::{OverlayDismissReason, OverlayExperimentResult};
    use std::cell::RefCell;
    use std::mem::size_of;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Once;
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
    use windows::Win32::System::Performance::{QueryPerformanceCounter, QueryPerformanceFrequency};
    use windows::Win32::UI::HiDpi::GetDpiForWindow;
    use windows::Win32::UI::Input::KeyboardAndMouse::{SetFocus, VK_ESCAPE};
    use windows::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetClientRect,
        GetMessageW, KillTimer, LoadCursorW, PostQuitMessage, RegisterClassExW,
        SetForegroundWindow, SetTimer, ShowWindow, TranslateMessage, BN_CLICKED, BS_PUSHBUTTON,
        CS_HREDRAW, CS_VREDRAW, IDC_ARROW, MSG, SW_SHOW, WM_CLOSE, WM_COMMAND, WM_DESTROY,
        WM_KEYDOWN, WM_PAINT, WM_TIMER, WNDCLASSEXW, WS_CHILD, WS_EX_LAYOUTRTL, WS_EX_TOOLWINDOW,
        WS_EX_TOPMOST, WS_POPUP, WS_TABSTOP, WS_VISIBLE,
    };

    const OVERLAY_CLASS_NAME: PCWSTR = w!("HyperFocusNativeOverlayPocV1");
    const CLOSE_BUTTON_ID: usize = 4001;
    const AUTO_CLOSE_TIMER_ID: usize = 1;
    const COUNTDOWN_TIMER_ID: usize = 2;
    const AUTO_CLOSE_MS: u32 = 5_000;

    static OVERLAY_ACTIVE: AtomicBool = AtomicBool::new(false);
    static CLASS_REGISTERED: Once = Once::new();

    struct OverlaySession {
        start_qpc: i64,
        qpc_freq: i64,
        first_paint_ms: Option<f64>,
        dismiss_reason: Option<OverlayDismissReason>,
        seconds_remaining: u32,
        windows: Vec<HWND>,
        primary_hwnd: Option<HWND>,
    }

    thread_local! {
        static SESSION: RefCell<Option<OverlaySession>> = const { RefCell::new(None) };
    }

    fn qpc_now() -> i64 {
        let mut count = 0i64;
        // SAFETY: Valid pointer to stack i64.
        let _ = unsafe { QueryPerformanceCounter(&mut count) };
        count
    }

    fn qpc_frequency() -> i64 {
        let mut freq = 1i64;
        // SAFETY: Valid pointer to stack i64.
        let _ = unsafe { QueryPerformanceFrequency(&mut freq) };
        freq.max(1)
    }

    fn elapsed_ms(start_qpc: i64, freq: i64) -> f64 {
        let now = qpc_now();
        ((now - start_qpc).max(0) as f64 * 1000.0) / (freq as f64)
    }

    fn rgb(r: u8, g: u8, b: u8) -> COLORREF {
        COLORREF((r as u32) | ((g as u32) << 8) | ((b as u32) << 16))
    }

    fn scale_dpi(px: i32, dpi: u32) -> i32 {
        (((px as i64 * dpi as i64) + 48) / 96_i64) as i32
    }

    fn create_persian_font(height_px: i32, bold: bool) -> HFONT {
        // SAFETY: Creating a standard GDI logical font; caller deletes via DeleteObject.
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

    fn to_wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    fn to_persian_digits(n: u32) -> String {
        n.to_string()
            .chars()
            .map(|c| match c {
                '0' => '۰',
                '1' => '۱',
                '2' => '۲',
                '3' => '۳',
                '4' => '۴',
                '5' => '۵',
                '6' => '۶',
                '7' => '۷',
                '8' => '۸',
                '9' => '۹',
                other => other,
            })
            .collect()
    }

    fn dismiss_all(reason: OverlayDismissReason) {
        let windows_to_close = SESSION.with(|cell| {
            let mut opt = cell.borrow_mut();
            if let Some(session) = opt.as_mut() {
                if session.dismiss_reason.is_some() && session.windows.is_empty() {
                    return Vec::new();
                }
                if session.dismiss_reason.is_none() {
                    session.dismiss_reason = Some(reason);
                }
                let list = session.windows.clone();
                session.windows.clear();
                list
            } else {
                Vec::new()
            }
        });

        for hwnd in windows_to_close {
            // SAFETY: Each HWND was created on this same thread by this overlay session.
            unsafe {
                let _ = KillTimer(Some(hwnd), AUTO_CLOSE_TIMER_ID);
                let _ = KillTimer(Some(hwnd), COUNTDOWN_TIMER_ID);
                let _ = DestroyWindow(hwnd);
            }
        }
        // SAFETY: Exits the overlay thread's GetMessageW loop cleanly.
        unsafe {
            PostQuitMessage(0);
        }
    }

    unsafe fn paint_overlay(hwnd: HWND) {
        let mut ps = PAINTSTRUCT::default();
        let hdc = BeginPaint(hwnd, &mut ps);
        if hdc.is_invalid() {
            return;
        }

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

        // Hyper Focus nocturnal midnight background (#070B14)
        let bg_brush = CreateSolidBrush(rgb(0x07, 0x0B, 0x14));
        FillRect(hdc, &rc, bg_brush);
        let _ = DeleteObject(bg_brush.into());

        // Centered surface panel (#101829) with crisp border (#263654)
        let card_w = scale_dpi(540, dpi)
            .min(width - scale_dpi(48, dpi))
            .max(scale_dpi(300, dpi));
        let card_h = scale_dpi(320, dpi)
            .min(height - scale_dpi(48, dpi))
            .max(scale_dpi(240, dpi));
        let card_left = (width - card_w) / 2;
        let card_top = (height - card_h) / 2;
        let card_right = card_left + card_w;
        let card_bottom = card_top + card_h;

        let card_brush = CreateSolidBrush(rgb(0x10, 0x18, 0x29));
        let card_pen = CreatePen(PS_SOLID, scale_dpi(2, dpi).max(1), rgb(0x26, 0x36, 0x54));
        let old_brush = SelectObject(hdc, card_brush.into());
        let old_pen = SelectObject(hdc, card_pen.into());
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
        SelectObject(hdc, old_brush);
        SelectObject(hdc, old_pen);
        let _ = DeleteObject(card_brush.into());
        let _ = DeleteObject(card_pen.into());

        // Minimal pixel-art moon emblem (crisp geometric pixel blocks in #86BFFF inside #193056 badge)
        let badge_sz = scale_dpi(48, dpi);
        let badge_left = (width - badge_sz) / 2;
        let badge_top = card_top + scale_dpi(26, dpi);
        let badge_brush = CreateSolidBrush(rgb(0x19, 0x30, 0x56));
        let badge_pen = CreatePen(PS_SOLID, 1, rgb(0x3B, 0x52, 0x7E));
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

        // Pixel crescent cells inside badge (6x6 grid)
        let cell = (badge_sz / 8).max(2);
        let gx = badge_left + cell;
        let gy = badge_top + cell;
        let moon_brush = CreateSolidBrush(rgb(0x86, 0xBF, 0xFF));
        let crescent_cells: [(i32, i32); 12] = [
            (2, 0),
            (3, 0),
            (1, 1),
            (2, 1),
            (1, 2),
            (2, 2),
            (1, 3),
            (2, 3),
            (1, 4),
            (2, 4),
            (2, 5),
            (3, 5),
        ];
        for (cx, cy) in crescent_cells {
            let r = RECT {
                left: gx + cx * cell,
                top: gy + cy * cell,
                right: gx + (cx + 1) * cell,
                bottom: gy + (cy + 1) * cell,
            };
            FillRect(hdc, &r, moon_brush);
        }
        let _ = DeleteObject(moon_brush.into());

        let _ = SetBkMode(hdc, TRANSPARENT);

        // Title (#F0F4FF)
        let title_font = create_persian_font(scale_dpi(24, dpi), true);
        let old_font = SelectObject(hdc, title_font.into());
        SetTextColor(hdc, rgb(0xF0, 0xF4, 0xFF));
        let mut title_rc = RECT {
            left: card_left + scale_dpi(24, dpi),
            top: badge_top + badge_sz + scale_dpi(16, dpi),
            right: card_right - scale_dpi(24, dpi),
            bottom: badge_top + badge_sz + scale_dpi(54, dpi),
        };
        let mut title = to_wide("آزمایش صفحه تمرکز بومی هایپرفوکوس");
        let title_len = title.len() - 1;
        DrawTextW(
            hdc,
            &mut title[..title_len],
            &mut title_rc,
            DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_RTLREADING,
        );
        SelectObject(hdc, old_font);
        let _ = DeleteObject(title_font.into());

        // Subtitle (#9FB0D0)
        let body_font = create_persian_font(scale_dpi(15, dpi), false);
        let old_font2 = SelectObject(hdc, body_font.into());
        SetTextColor(hdc, rgb(0x9F, 0xB0, 0xD0));
        let mut sub_rc = RECT {
            left: card_left + scale_dpi(32, dpi),
            top: title_rc.bottom + scale_dpi(8, dpi),
            right: card_right - scale_dpi(32, dpi),
            bottom: title_rc.bottom + scale_dpi(60, dpi),
        };
        let mut sub = to_wide(
            "این صفحه با پنجره بومی Win32 و بدون WebView2 ساخته شده است.\nبرای بازگشت فوری کلید Esc یا دکمه بستن را بزنید.",
        );
        let sub_len = sub.len() - 1;
        DrawTextW(
            hdc,
            &mut sub[..sub_len],
            &mut sub_rc,
            DT_CENTER | DT_WORDBREAK | DT_RTLREADING,
        );

        // Live countdown (#46DFA9 emerald)
        let secs = SESSION.with(|cell| {
            cell.borrow()
                .as_ref()
                .map(|s| s.seconds_remaining)
                .unwrap_or(5)
        });
        SetTextColor(hdc, rgb(0x46, 0xDF, 0xA9));
        let mut cd_rc = RECT {
            left: card_left + scale_dpi(32, dpi),
            top: sub_rc.bottom + scale_dpi(10, dpi),
            right: card_right - scale_dpi(32, dpi),
            bottom: sub_rc.bottom + scale_dpi(40, dpi),
        };
        let cd_str = format!("خروج خودکار تا {} ثانیه دیگر", to_persian_digits(secs));
        let mut cd_wide = to_wide(&cd_str);
        let cd_len = cd_wide.len() - 1;
        DrawTextW(
            hdc,
            &mut cd_wide[..cd_len],
            &mut cd_rc,
            DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_RTLREADING,
        );

        SelectObject(hdc, old_font2);
        let _ = DeleteObject(body_font.into());

        let _ = EndPaint(hwnd, &ps);

        // Record first-paint latency on primary overlay window.
        SESSION.with(|cell| {
            if let Some(session) = cell.borrow_mut().as_mut() {
                if session.first_paint_ms.is_none() {
                    session.first_paint_ms = Some(elapsed_ms(session.start_qpc, session.qpc_freq));
                }
            }
        });
    }

    unsafe extern "system" fn overlay_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_PAINT => {
                paint_overlay(hwnd);
                LRESULT(0)
            }
            WM_KEYDOWN => {
                if wparam.0 as u16 == VK_ESCAPE.0 {
                    dismiss_all(OverlayDismissReason::EscapeKey);
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_COMMAND => {
                let control_id = wparam.0 & 0xFFFF;
                let notify_code = ((wparam.0 >> 16) & 0xFFFF) as u32;
                if control_id == CLOSE_BUTTON_ID && notify_code == BN_CLICKED {
                    dismiss_all(OverlayDismissReason::CloseButton);
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_TIMER => {
                if wparam.0 == AUTO_CLOSE_TIMER_ID {
                    dismiss_all(OverlayDismissReason::AutoTimeout5s);
                    return LRESULT(0);
                }
                if wparam.0 == COUNTDOWN_TIMER_ID {
                    let targets = SESSION.with(|cell| {
                        let mut opt = cell.borrow_mut();
                        if let Some(session) = opt.as_mut() {
                            session.seconds_remaining = session.seconds_remaining.saturating_sub(1);
                            session.windows.clone()
                        } else {
                            Vec::new()
                        }
                    });
                    for w in targets {
                        let _ = InvalidateRect(Some(w), None, false);
                    }
                    return LRESULT(0);
                }
                DefWindowProcW(hwnd, msg, wparam, lparam)
            }
            WM_CLOSE => {
                // Handle Alt+F4 or external system close across all monitor overlays cleanly.
                dismiss_all(OverlayDismissReason::SystemClose);
                LRESULT(0)
            }
            WM_DESTROY => {
                // Defensive cleanup in case a window is destroyed externally without WM_CLOSE.
                let needs_cleanup = SESSION.with(|cell| {
                    cell.borrow()
                        .as_ref()
                        .map(|s| s.dismiss_reason.is_none() || !s.windows.is_empty())
                        .unwrap_or(false)
                });
                if needs_cleanup {
                    dismiss_all(OverlayDismissReason::SystemClose);
                }
                LRESULT(0)
            }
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

    /// Manually triggered voluntary focus overlay experiment using native Win32 windows
    /// (completely independent of WebView2). Covers all monitors, respects DPI, shows
    /// Persian RTL UI with a visible close button, supports Escape, and auto-closes after 5s.
    pub fn run_focus_overlay_experiment() -> Result<OverlayExperimentResult, String> {
        if OVERLAY_ACTIVE
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return Err("صفحه آزمایشی تمرکز هم‌اکنون در حال نمایش است.".to_string());
        }

        let join = std::thread::Builder::new()
            .name("hf-win32-overlay".to_string())
            .spawn(|| -> Result<OverlayExperimentResult, String> {
                let _reset_guard = ResetActiveFlag;
                let freq = qpc_frequency();
                let start_qpc = qpc_now();

                // SAFETY: Current process module handle does not need freeing.
                let hinstance: HINSTANCE = unsafe { GetModuleHandleW(PCWSTR::null()) }
                    .map_err(|e| format!("GetModuleHandleW failed: {e}"))?
                    .into();

                CLASS_REGISTERED.call_once(|| {
                    // SAFETY: Registering a dedicated top-level window class once per process.
                    unsafe {
                        let cursor = LoadCursorW(None, IDC_ARROW).unwrap_or_default();
                        let wc = WNDCLASSEXW {
                            cbSize: size_of::<WNDCLASSEXW>() as u32,
                            style: CS_HREDRAW | CS_VREDRAW,
                            lpfnWndProc: Some(overlay_wnd_proc),
                            hInstance: hinstance,
                            hCursor: cursor,
                            lpszClassName: OVERLAY_CLASS_NAME,
                            ..Default::default()
                        };
                        let _ = RegisterClassExW(&wc);
                    }
                });

                let mut monitor_rects: Vec<RECT> = Vec::new();
                // SAFETY: `monitor_rects` lives for the entire synchronous EnumDisplayMonitors call.
                let _ = unsafe {
                    EnumDisplayMonitors(
                        None,
                        None,
                        Some(enum_monitors_proc),
                        LPARAM(&mut monitor_rects as *mut Vec<RECT> as isize),
                    )
                };
                if monitor_rects.is_empty() {
                    monitor_rects.push(RECT {
                        left: 0,
                        top: 0,
                        right: 1280,
                        bottom: 720,
                    });
                }

                let monitor_count = monitor_rects.len() as u32;

                SESSION.with(|cell| {
                    *cell.borrow_mut() = Some(OverlaySession {
                        start_qpc,
                        qpc_freq: freq,
                        first_paint_ms: None,
                        dismiss_reason: None,
                        seconds_remaining: 5,
                        windows: Vec::with_capacity(monitor_rects.len()),
                        primary_hwnd: None,
                    });
                });

                let mut created_windows = Vec::with_capacity(monitor_rects.len());
                let mut button_fonts: Vec<HFONT> = Vec::new();

                for (idx, rect) in monitor_rects.iter().enumerate() {
                    let w = (rect.right - rect.left).max(320);
                    let h = (rect.bottom - rect.top).max(240);

                    // SAFETY: Creating a top-level topmost popup window on this thread.
                    let hwnd = unsafe {
                        CreateWindowExW(
                            WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_LAYOUTRTL,
                            OVERLAY_CLASS_NAME,
                            w!("هایپرفوکوس — آزمایش صفحه تمرکز"),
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
                    }
                    .map_err(|e| format!("ایجاد پنجره Win32 ناموفق بود: {e}"))?;

                    let dpi = {
                        // SAFETY: `hwnd` is a valid window handle.
                        let d = unsafe { GetDpiForWindow(hwnd) };
                        if d == 0 {
                            96
                        } else {
                            d
                        }
                    };

                    let card_h = scale_dpi(320, dpi)
                        .min(h - scale_dpi(48, dpi))
                        .max(scale_dpi(240, dpi));
                    let card_top = (h - card_h) / 2;
                    let btn_w = scale_dpi(210, dpi);
                    let btn_h = scale_dpi(40, dpi);
                    let btn_x = (w - btn_w) / 2;
                    let btn_y = card_top + card_h - scale_dpi(60, dpi);

                    // Standard accessible Win32 BUTTON control (supports keyboard focus, Enter/Space, Narrator/NVDA).
                    // SAFETY: Creating a child button owned by `hwnd`.
                    let btn_hwnd = unsafe {
                        CreateWindowExW(
                            WS_EX_LAYOUTRTL,
                            w!("BUTTON"),
                            w!("بستن صفحه تمرکز (Esc)"),
                            WS_CHILD
                                | WS_VISIBLE
                                | WS_TABSTOP
                                | windows::Win32::UI::WindowsAndMessaging::WINDOW_STYLE(
                                    BS_PUSHBUTTON as u32,
                                ),
                            btn_x,
                            btn_y,
                            btn_w,
                            btn_h,
                            Some(hwnd),
                            Some(windows::Win32::UI::WindowsAndMessaging::HMENU(
                                CLOSE_BUTTON_ID as *mut _,
                            )),
                            Some(hinstance),
                            None,
                        )
                    };
                    if let Ok(btn) = btn_hwnd {
                        let font = create_persian_font(scale_dpi(14, dpi), true);
                        button_fonts.push(font);
                        // SAFETY: WM_SETFONT sets the button's display font; `font` stays alive until after DestroyWindow.
                        unsafe {
                            let _ = windows::Win32::UI::WindowsAndMessaging::SendMessageW(
                                btn,
                                windows::Win32::UI::WindowsAndMessaging::WM_SETFONT,
                                Some(WPARAM(font.0 as usize)),
                                Some(LPARAM(1)),
                            );
                        }
                    }

                    // SAFETY: Displaying and painting the window created on this thread.
                    unsafe {
                        let _ = ShowWindow(hwnd, SW_SHOW);
                        let _ = UpdateWindow(hwnd);
                    }

                    if idx == 0 {
                        // SAFETY: Focusing the primary monitor overlay so Escape works immediately.
                        unsafe {
                            let _ = SetForegroundWindow(hwnd);
                            let _ = SetFocus(Some(hwnd));
                            SetTimer(Some(hwnd), AUTO_CLOSE_TIMER_ID, AUTO_CLOSE_MS, None);
                            SetTimer(Some(hwnd), COUNTDOWN_TIMER_ID, 1_000, None);
                        }
                    }

                    created_windows.push(hwnd);
                }

                let creation_ms = elapsed_ms(start_qpc, freq);

                SESSION.with(|cell| {
                    if let Some(session) = cell.borrow_mut().as_mut() {
                        session.primary_hwnd = created_windows.first().copied();
                        session.windows = created_windows;
                    }
                });

                // Run standard message loop until Escape, Close Button, or 5-second auto-dismiss.
                let mut msg = MSG::default();
                // SAFETY: Message loop belongs exclusively to this short-lived overlay thread.
                while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
                    if msg.message == WM_KEYDOWN && msg.wParam.0 as u16 == VK_ESCAPE.0 {
                        dismiss_all(OverlayDismissReason::EscapeKey);
                        continue;
                    }
                    unsafe {
                        let _ = TranslateMessage(&msg);
                        DispatchMessageW(&msg);
                    }
                }

                // Clean up button fonts after windows have been destroyed.
                for font in button_fonts {
                    // SAFETY: Each `font` was created via CreateFontW and windows using it are destroyed.
                    let _ = unsafe { DeleteObject(font.into()) };
                }

                let duration_ms = elapsed_ms(start_qpc, freq);
                let (first_paint_ms, dismiss_reason) = SESSION.with(|cell| {
                    let taken = cell.borrow_mut().take();
                    match taken {
                        Some(s) => (
                            s.first_paint_ms,
                            s.dismiss_reason
                                .unwrap_or(OverlayDismissReason::AutoTimeout5s),
                        ),
                        None => (None, OverlayDismissReason::Error),
                    }
                });

                Ok(OverlayExperimentResult {
                    monitor_count,
                    creation_ms,
                    first_paint_ms,
                    dismiss_reason,
                    duration_ms,
                })
            })
            .map_err(|e| {
                OVERLAY_ACTIVE.store(false, Ordering::SeqCst);
                format!("اجرای نخ صفحه تمرکز ناموفق بود: {e}")
            })?;

        join.join()
            .unwrap_or_else(|_| Err("نخ صفحه آزمایشی تمرکز با خطا متوقف شد.".to_string()))
    }

    struct ResetActiveFlag;
    impl Drop for ResetActiveFlag {
        fn drop(&mut self) {
            OVERLAY_ACTIVE.store(false, Ordering::SeqCst);
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use hyperfocus_core::{OverlayDismissReason, OverlayExperimentResult};

    pub fn run_focus_overlay_experiment() -> Result<OverlayExperimentResult, String> {
        Ok(OverlayExperimentResult {
            monitor_count: 1,
            creation_ms: 0.0,
            first_paint_ms: None,
            dismiss_reason: OverlayDismissReason::Cancelled,
            duration_ms: 0.0,
        })
    }
}

pub use imp::run_focus_overlay_experiment;
