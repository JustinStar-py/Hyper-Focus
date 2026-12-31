mod benchmark;
mod commands;
mod lifecycle;
mod state;
mod tray;

use crate::lifecycle::open_or_focus_dashboard;
use crate::state::AppState;
use crate::tray::setup_tray;
use hyperfocus_win32::SingleInstanceLock;
use std::sync::atomic::Ordering;
use tauri::{Manager, RunEvent};

pub fn run() {
    let args: Vec<String> = std::env::args().collect();
    let launched_in_background = args.iter().any(|a| a == "--background");

    let instance_lock = match SingleInstanceLock::acquire() {
        Ok(Some(lock)) => Some(lock),
        Ok(None) => {
            // Another instance is already running; exit cleanly without spawning duplicate tray/process.
            return;
        }
        Err(_) => None,
    };

    let app_state = AppState::new(launched_in_background, instance_lock);

    let app = tauri::Builder::default()
        .manage(app_state)
        .invoke_handler(tauri::generate_handler![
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

            // When launched with --background, start directly in tray-only mode
            // without creating any WebView2 window.
            if !launched_in_background {
                if let Err(err) = open_or_focus_dashboard(app.handle(), None) {
                    app.state::<AppState>().log("ERROR", "lifecycle", err);
                }
            }
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("error while building Hyper Focus Desktop PoC");

    app.run(|app_handle, event| {
        if let RunEvent::ExitRequested { api, .. } = event {
            let state = app_handle.state::<AppState>();
            if !state.explicit_exit.load(Ordering::SeqCst) {
                // Keep Rust host and tray alive when the dashboard window is destroyed.
                api.prevent_exit();
            } else {
                state.prepare_shutdown();
            }
        }
    });
}
