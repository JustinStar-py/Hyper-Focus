use crate::lifecycle::open_or_focus_dashboard;
use crate::state::AppState;
use hyperfocus_win32::run_focus_overlay_experiment;
use std::sync::atomic::Ordering;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{App, Emitter, Manager};

pub const MENU_OPEN: &str = "open_dashboard";
pub const MENU_STATUS: &str = "show_status";
pub const MENU_OVERLAY: &str = "test_overlay";
pub const MENU_CANCEL_BENCHMARK: &str = "cancel_benchmark";
pub const MENU_EXIT: &str = "exit_app";

pub fn setup_tray(app: &App) -> tauri::Result<()> {
    let open_item = MenuItem::with_id(app, MENU_OPEN, "باز کردن هایپرفوکوس", true, None::<&str>)?;
    let status_item = MenuItem::with_id(app, MENU_STATUS, "نمایش وضعیت", true, None::<&str>)?;
    let overlay_item =
        MenuItem::with_id(app, MENU_OVERLAY, "آزمایش صفحه تمرکز", true, None::<&str>)?;
    let cancel_bench_item = MenuItem::with_id(
        app,
        MENU_CANCEL_BENCHMARK,
        "لغو آزمایش چرخه‌ای",
        true,
        None::<&str>,
    )?;
    let exit_item = MenuItem::with_id(app, MENU_EXIT, "خروج کامل", true, None::<&str>)?;

    let menu = Menu::with_items(
        app,
        &[
            &open_item,
            &status_item,
            &overlay_item,
            &cancel_bench_item,
            &exit_item,
        ],
    )?;

    let mut builder = TrayIconBuilder::with_id("hyperfocus-tray")
        .tooltip("هایپرفوکوس — نسخه آزمایشی ۰.۰.۲")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                let handle = tray.app_handle();
                if let Err(err) = open_or_focus_dashboard(handle, None) {
                    handle.state::<AppState>().log("ERROR", "tray", err);
                }
            }
        })
        .on_menu_event(|app, event| match event.id().as_ref() {
            MENU_OPEN => {
                if let Err(err) = open_or_focus_dashboard(app, None) {
                    app.state::<AppState>().log("ERROR", "tray", err);
                }
            }
            MENU_STATUS => {
                if let Err(err) = open_or_focus_dashboard(app, Some("status")) {
                    app.state::<AppState>().log("ERROR", "tray", err);
                }
            }
            MENU_OVERLAY => {
                // Works completely independently of WebView2 even when 0 windows are open.
                let app_handle = app.clone();
                std::thread::Builder::new()
                    .name("hf-tray-overlay".to_string())
                    .spawn(move || {
                        let st = app_handle.state::<AppState>();
                        st.log(
                            "INFO",
                            "overlay",
                            "آزمایش صفحه تمرکز بومی از منوی سینی سیستم اجرا شد.",
                        );
                        match run_focus_overlay_experiment() {
                            Ok(res) => {
                                st.log(
                                    "INFO",
                                    "overlay",
                                    format!(
                                        "صفحه تمرکز روی {} مانیتور بسته شد (ساخت: {:.1}ms، نخستین ترسیم: {:?}ms، دلیل: {:?}).",
                                        res.monitor_count,
                                        res.creation_ms,
                                        res.first_paint_ms.map(|v| (v * 10.0).round() / 10.0),
                                        res.dismiss_reason
                                    ),
                                );
                                if let Ok(mut slot) = st.last_overlay_result.lock() {
                                    *slot = Some(res.clone());
                                }
                                let _ = app_handle.emit("hf:overlay-finished", &res);
                            }
                            Err(err) => {
                                st.log("ERROR", "overlay", err);
                            }
                        }
                    })
                    .ok();
            }
            MENU_CANCEL_BENCHMARK => {
                let st = app.state::<AppState>();
                if st.benchmark_running.load(Ordering::SeqCst) {
                    st.benchmark_cancel.store(true, Ordering::SeqCst);
                    st.log(
                        "WARN",
                        "benchmark",
                        "درخواست لغو آزمایش چرخه‌ای از منوی سینی سیستم ثبت شد.",
                    );
                }
            }
            MENU_EXIT => {
                let st = app.state::<AppState>();
                st.prepare_shutdown();
                app.exit(0);
            }
            _ => {}
        });

    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }

    let _tray = builder.build(app)?;
    Ok(())
}
