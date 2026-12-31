mod benchmark;
mod bridge;
mod commands;
mod enforcer;
mod lifecycle;
mod scheduler;
mod state;
mod tray;

use crate::lifecycle::open_or_focus_dashboard;
use crate::state::AppState;
use crate::tray::setup_tray;
use hyperfocus_core::ExportFormat;
use hyperfocus_win32::{
    pick_open_json_path_in_process, pick_save_report_path_in_process, SingleInstanceLock,
};
use std::sync::atomic::Ordering;
use std::time::Duration;
use tauri::{Manager, RunEvent};

/// Handles short-lived out-of-process file dialog helpers (`--internal-save-dialog` and
/// `--internal-open-dialog`) before acquiring the single-instance lock or initializing Tauri.
fn maybe_run_internal_dialog(args: &[String]) -> bool {
    match args.get(1).map(String::as_str) {
        Some("--internal-save-dialog") => {
            let format = match args.get(2).map(String::as_str) {
                Some("csv") => ExportFormat::Csv,
                Some("json") => ExportFormat::Json,
                _ => std::process::exit(2),
            };
            let default_name = args
                .get(3)
                .map(String::as_str)
                .unwrap_or("hyperfocus-poc-benchmark.json");

            match pick_save_report_path_in_process(format, default_name) {
                Ok(Some(path)) => {
                    use std::io::Write;
                    println!("{}", path.to_string_lossy());
                    let _ = std::io::stdout().flush();
                    true
                }
                Ok(None) => true,
                Err(_) => std::process::exit(1),
            }
        }
        Some("--internal-open-dialog") => match pick_open_json_path_in_process() {
            Ok(Some(path)) => {
                use std::io::Write;
                println!("{}", path.to_string_lossy());
                let _ = std::io::stdout().flush();
                true
            }
            Ok(None) => true,
            Err(_) => std::process::exit(1),
        },
        _ => false,
    }
}

pub fn run() {
    let args: Vec<String> = std::env::args().collect();
    if maybe_run_internal_dialog(&args) {
        return;
    }

    let launched_in_background = args.iter().any(|a| a == "--background");

    let instance_lock = match SingleInstanceLock::acquire() {
        Ok(Some(lock)) => Some(lock),
        Ok(None) => {
            return;
        }
        Err(_) => None,
    };

    let app_state = AppState::new(launched_in_background, instance_lock);

    let app = tauri::Builder::default()
        .manage(app_state)
        .invoke_handler(tauri::generate_handler![
            commands::get_policy_state,
            commands::list_desktop_apps,
            commands::reconcile_policy,
            commands::save_plan,
            commands::delete_plan,
            commands::update_settings,
            commands::cancel_pending_change,
            commands::start_one_shot_timer,
            commands::set_ui_preferences,
            commands::set_autostart,
            commands::set_browser_bridge,
            commands::export_policy_bundle,
            commands::import_policy_bundle,
            commands::get_diagnostics,
            commands::run_memory_probe,
            commands::set_foreground_monitoring,
            commands::trigger_focus_overlay,
            commands::start_benchmark,
            commands::cancel_benchmark,
            commands::get_benchmark_report,
            commands::export_report,
            commands::get_diagnostic_logs,
            commands::build_clipboard_summary,
        ])
        .setup(move |app| {
            setup_tray(app)?;

            let st = app.state::<AppState>();

            // Start read-only localhost browser extension bridge if enabled in preferences.
            let bridge_enabled = st
                .ui_prefs
                .lock()
                .map(|u| u.browser_bridge_enabled)
                .unwrap_or(true);
            if bridge_enabled {
                if let Err(err) = st.bridge.start() {
                    st.log("WARN", "bridge", err);
                }
            }

            // Start event-driven Win32 enforcement hook + WM_TIMECHANGE/WM_POWERBROADCAST listener.
            st.enforcer.start_listeners(app.handle().clone());

            // Engage enforcement immediately on startup before opening any WebView window if a
            // strict plan or one-shot timer is already active across restart.
            let startup_ov = st.reconcile_policy("startup");
            st.enforcer
                .sync_with_snapshot(app.handle(), &startup_ov.snapshot);
            crate::tray::sync_tray_tooltip(app.handle(), &startup_ov);

            // Start the event-driven next-boundary scheduler (0% CPU when idle).
            st.scheduler.start(app.handle().clone());

            if launched_in_background {
                let handle = app.handle().clone();
                std::thread::Builder::new()
                    .name("hf-startup-idle-cpu".to_string())
                    .spawn(move || {
                        std::thread::sleep(Duration::from_secs(5));
                        let st = handle.state::<AppState>();
                        if let Some(cpu) =
                            st.sample_tray_idle_cpu_window(Duration::from_secs(10), true)
                        {
                            st.log(
                                "INFO",
                                "cpu",
                                format!("مصرف CPU بیکار اولیه در حالت Tray ثبت شد: {cpu:.2}%."),
                            );
                        }
                    })
                    .ok();
            } else if let Err(err) = open_or_focus_dashboard(app.handle(), None) {
                app.state::<AppState>().log("ERROR", "lifecycle", err);
            }
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("error while building Hyper Focus Desktop");

    app.run(|app_handle, event| {
        if let RunEvent::ExitRequested { api, .. } = event {
            let state = app_handle.state::<AppState>();
            if !state.explicit_exit.load(Ordering::SeqCst) {
                // Keep Rust host, policy scheduler, and tray alive when the dashboard window closes.
                api.prevent_exit();
            } else {
                state.prepare_shutdown();
            }
        }
    });
}
