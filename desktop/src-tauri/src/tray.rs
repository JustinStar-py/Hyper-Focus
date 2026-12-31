use crate::lifecycle::open_or_focus_dashboard;
use crate::state::{AppState, DesktopPolicyOverview};
use hyperfocus_core::to_persian_digits;
use hyperfocus_win32::run_focus_overlay_experiment;
use std::sync::atomic::Ordering;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{App, AppHandle, Emitter, Manager};

pub const TRAY_ID: &str = "hyperfocus-tray";
pub const MENU_OPEN: &str = "open_dashboard";
pub const MENU_PLANS: &str = "open_plans";
pub const MENU_TIMER: &str = "open_timer";
pub const MENU_QUICK_15: &str = "quick_timer_15";
pub const MENU_QUICK_45: &str = "quick_timer_45";
pub const MENU_QUICK_60: &str = "quick_timer_60";
pub const MENU_STATUS: &str = "show_status";
pub const MENU_OVERLAY: &str = "test_overlay";
pub const MENU_CANCEL_BENCHMARK: &str = "cancel_benchmark";
pub const MENU_EXIT: &str = "exit_app";

pub fn sync_tray_tooltip(app: &AppHandle, overview: &DesktopPolicyOverview) {
    let Some(tray) = app.tray_by_id(TRAY_ID) else {
        return;
    };
    let s = &overview.snapshot;
    let tooltip = if s.timer_active {
        let mins = (s.timer_remaining_ms + 59_999) / 60_000;
        format!(
            "هایپرفوکوس — قفل تایمر سخت‌گیر ({} دقیقه باقی‌مانده)",
            to_persian_digits(&mins.to_string())
        )
    } else if s.strict_phone_lock_active {
        "هایپرفوکوس — قفل تمام‌صفحه سخت‌گیر فعال".to_string()
    } else if !s.active_plans.is_empty() {
        format!(
            "هایپرفوکوس — {} طرح فعال",
            to_persian_digits(&s.active_plans.len().to_string())
        )
    } else if s.guard_active || s.lock_hours_guard_active {
        "هایپرفوکوس — در دوره گارد".to_string()
    } else if s.settings.master_enabled {
        "هایپرفوکوس — محافظت آماده (نسخه ۱.۰.۰)".to_string()
    } else {
        "هایپرفوکوس — غیرفعال (نسخه ۱.۰.۰)".to_string()
    };
    let _ = tray.set_tooltip(Some(&tooltip));
}

fn trigger_quick_strict_timer(app: &AppHandle, minutes: u32) {
    let st = app.state::<AppState>();
    match st.start_one_shot_timer(minutes) {
        Ok(mut res) => {
            st.enforcer.sync_with_snapshot(app, &res.state.snapshot);
            res.state.enforcement = st.current_enforcement_status();
            sync_tray_tooltip(app, &res.state);
        }
        Err(err) => {
            st.log("WARN", "timer", err);
        }
    }
}

pub fn setup_tray(app: &App) -> tauri::Result<()> {
    let open_item = MenuItem::with_id(app, MENU_OPEN, "باز کردن هایپرفوکوس", true, None::<&str>)?;
    let plans_item = MenuItem::with_id(app, MENU_PLANS, "طرح‌های تمرکز", true, None::<&str>)?;
    let timer_item = MenuItem::with_id(app, MENU_TIMER, "تایمر تمرکز", true, None::<&str>)?;
    let sep1 = PredefinedMenuItem::separator(app)?;
    let q15_item = MenuItem::with_id(
        app,
        MENU_QUICK_15,
        "تمرکز فوری سخت‌گیر (۱۵ دقیقه)",
        true,
        None::<&str>,
    )?;
    let q45_item = MenuItem::with_id(
        app,
        MENU_QUICK_45,
        "تمرکز فوری سخت‌گیر (۴۵ دقیقه)",
        true,
        None::<&str>,
    )?;
    let q60_item = MenuItem::with_id(
        app,
        MENU_QUICK_60,
        "تمرکز فوری سخت‌گیر (۶۰ دقیقه)",
        true,
        None::<&str>,
    )?;
    let sep2 = PredefinedMenuItem::separator(app)?;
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
            &plans_item,
            &timer_item,
            &sep1,
            &q15_item,
            &q45_item,
            &q60_item,
            &sep2,
            &status_item,
            &overlay_item,
            &cancel_bench_item,
            &exit_item,
        ],
    )?;

    let mut builder = TrayIconBuilder::with_id(TRAY_ID)
        .tooltip("هایپرفوکوس — نسخه ۱.۰.۰")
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
            MENU_PLANS => {
                if let Err(err) = open_or_focus_dashboard(app, Some("plans")) {
                    app.state::<AppState>().log("ERROR", "tray", err);
                }
            }
            MENU_TIMER => {
                if let Err(err) = open_or_focus_dashboard(app, Some("timer")) {
                    app.state::<AppState>().log("ERROR", "tray", err);
                }
            }
            MENU_QUICK_15 => trigger_quick_strict_timer(app, 15),
            MENU_QUICK_45 => trigger_quick_strict_timer(app, 45),
            MENU_QUICK_60 => trigger_quick_strict_timer(app, 60),
            MENU_STATUS => {
                if let Err(err) = open_or_focus_dashboard(app, Some("overview")) {
                    app.state::<AppState>().log("ERROR", "tray", err);
                }
            }
            MENU_OVERLAY => {
                if app
                    .state::<AppState>()
                    .enforcer
                    .is_strict_full_lock_active()
                {
                    return;
                }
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
                if st.enforcer.is_tray_exit_locked() {
                    st.log(
                        "WARN",
                        "enforcement",
                        "تلاش برای خروج کامل در زمان تمرکز سخت‌گیر مسدود شد.",
                    );
                    if let Some(tray) = app.tray_by_id(TRAY_ID) {
                        let _ = tray.set_tooltip(Some(
                            "هایپرفوکوس — خروج در زمان تمرکز سخت‌گیر قفل است",
                        ));
                    }
                    return;
                }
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
