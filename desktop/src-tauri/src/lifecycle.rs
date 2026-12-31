use crate::state::AppState;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};
use tauri::window::Color;
use tauri::{AppHandle, Emitter, Manager, WebviewUrl, WebviewWindowBuilder, WindowEvent};

pub const MAIN_WINDOW_LABEL: &str = "main";

/// Opens the dashboard WebView window on demand, or focuses the existing one
/// without ever creating duplicate windows.
pub fn open_or_focus_dashboard(
    app: &AppHandle,
    focus_section: Option<&str>,
) -> Result<f64, String> {
    let state = app.state::<AppState>();

    if let Some(existing) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        let _ = existing.unminimize();
        let _ = existing.show();
        let _ = existing.set_focus();
        if let Some(section) = focus_section {
            let _ = existing.emit("hf:focus-section", section);
        }
        return Ok(0.0);
    }

    if state
        .dashboard_opening
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Ok(0.0);
    }

    struct OpeningGuard<'a>(&'a AppState);
    impl Drop for OpeningGuard<'_> {
        fn drop(&mut self) {
            self.0.dashboard_opening.store(false, Ordering::SeqCst);
        }
    }
    let _guard = OpeningGuard(&state);

    if state.enforcer.is_strict_full_lock_active()
        && !state.benchmark_running.load(Ordering::SeqCst)
    {
        return Err("در زمان قفل تمام‌صفحه سخت‌گیر، باز کردن داشبورد غیرفعال است.".to_string());
    }

    let start = Instant::now();
    let window =
        WebviewWindowBuilder::new(app, MAIN_WINDOW_LABEL, WebviewUrl::App("index.html".into()))
            .title("هایپرفوکوس — نسخه ۰.۲.۰")
            .inner_size(1160.0, 790.0)
            .min_inner_size(880.0, 620.0)
            .center()
            .resizable(true)
            .background_color(Color(7, 11, 20, 255))
            .build()
            .map_err(|e| format!("ساخت پنجره داشبورد ناموفق بود: {e}"))?;

    let creation_ms = start.elapsed().as_secs_f64() * 1000.0;
    state.dashboard_open.store(true, Ordering::SeqCst);
    state.dashboard_open_count.fetch_add(1, Ordering::SeqCst);
    if let Ok(mut last) = state.last_dashboard_creation_ms.lock() {
        *last = Some(creation_ms);
    }
    state.log(
        "INFO",
        "webview",
        format!("پنجره داشبورد ساخته شد ({creation_ms:.1} ms)."),
    );

    let app_for_event = app.clone();
    window.on_window_event(move |event| {
        if let WindowEvent::Destroyed = event {
            let st = app_for_event.state::<AppState>();
            st.dashboard_open.store(false, Ordering::SeqCst);
            st.dashboard_close_count.fetch_add(1, Ordering::SeqCst);

            // Avoid spawning redundant teardown observer threads while the 50-cycle benchmark
            // runner is already observing teardown deterministically.
            if st.benchmark_running.load(Ordering::SeqCst) {
                return;
            }

            st.log(
                "INFO",
                "webview",
                "پنجره داشبورد بسته و WebView تخریب شد؛ موتور Rust فعال ماند.",
            );

            // Observe WebView2 process exit for up to 15 seconds (bounded, non-continuous)
            // and capture a clean post-close Tray-only idle CPU sample if dashboard stays closed.
            let observer_app = app_for_event.clone();
            std::thread::Builder::new()
                .name("hf-wv2-teardown".to_string())
                .spawn(move || {
                    let close_started = Instant::now();
                    let max_wait = Duration::from_secs(15);
                    let mut exited = false;

                    while close_started.elapsed() < max_wait {
                        let st_inner = observer_app.state::<AppState>();
                        if st_inner.dashboard_open.load(Ordering::SeqCst)
                            || st_inner.explicit_exit.load(Ordering::SeqCst)
                            || st_inner.benchmark_running.load(Ordering::SeqCst)
                        {
                            return;
                        }
                        let (host, wv2) = st_inner.sample_metrics_tracking_wv2();
                        if wv2.process_count == Some(0) {
                            let elapsed = close_started.elapsed().as_millis() as u64;
                            if let Ok(mut slot) = st_inner.webview2_last_shutdown_ms.lock() {
                                *slot = Some(elapsed);
                            }
                            if let Ok(mut mem) = st_inner.last_closed_host_memory.lock() {
                                *mem = Some(host.memory);
                            }
                            st_inner.log(
                                "INFO",
                                "webview",
                                format!("پردازش‌های WebView2 طی {elapsed} ms خارج شدند."),
                            );
                            exited = true;
                            break;
                        }
                        std::thread::sleep(Duration::from_millis(200));
                    }

                    let st_inner = observer_app.state::<AppState>();
                    if !exited {
                        if !st_inner.dashboard_open.load(Ordering::SeqCst) {
                            let (host, wv2) = st_inner.sample_metrics_tracking_wv2();
                            if let Ok(mut mem) = st_inner.last_closed_host_memory.lock() {
                                *mem = Some(host.memory);
                            }
                            st_inner.log(
                                "WARN",
                                "webview",
                                format!(
                                    "پس از ۱۵ ثانیه هنوز {:?} پردازش WebView2 باقی مانده است.",
                                    wv2.process_count
                                ),
                            );
                        }
                        return;
                    }

                    // Brief quiet-window idle CPU sample strictly while dashboard stays closed.
                    if let Some(idle_cpu) =
                        st_inner.sample_tray_idle_cpu_window(Duration::from_secs(5), true)
                    {
                        let (settled_host, _) = st_inner.sample_metrics_tracking_wv2();
                        if let Ok(mut mem) = st_inner.last_closed_host_memory.lock() {
                            *mem = Some(settled_host.memory);
                        }
                        st_inner.log(
                            "INFO",
                            "cpu",
                            format!("مصرف CPU بیکار در حالت Tray ثبت شد: {idle_cpu:.2}%."),
                        );
                    }
                })
                .ok();
        }
    });

    if let Some(section) = focus_section {
        let _ = window.emit("hf:focus-section", section);
    }

    Ok(creation_ms)
}

/// Gracefully closes the dashboard window so Tauri destroys its WebView2 controller.
pub fn close_dashboard_if_open(app: &AppHandle) -> Result<bool, String> {
    if let Some(win) = app.get_webview_window(MAIN_WINDOW_LABEL) {
        win.close()
            .map_err(|e| format!("بستن پنجره داشبورد ناموفق بود: {e}"))?;
        Ok(true)
    } else {
        Ok(false)
    }
}
