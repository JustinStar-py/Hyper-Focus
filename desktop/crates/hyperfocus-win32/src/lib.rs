mod app_catalog;
mod autostart;
mod clock;
mod enforcement_hook;
mod enforcement_overlay;
mod file_dialog;
mod foreground;
mod overlay;
mod process_metrics;
mod single_instance;
mod system_events;

pub use app_catalog::discover_desktop_apps;
pub use autostart::{is_autostart_enabled, set_autostart_enabled};
pub use clock::{current_clock_reading, monotonic_elapsed_ms, wall_time_ms};
pub use enforcement_hook::{
    current_foreground_window, minimize_all_visible_windows_for_exes, minimize_window_by_raw,
    EnforcementHook, EnforcementHookCallback, ForegroundWindowEvent,
};
pub use enforcement_overlay::{EnforcementOverlayConfig, EnforcementOverlayController};
pub use file_dialog::{
    pick_open_json_path, pick_open_json_path_in_process, pick_save_report_path,
    pick_save_report_path_in_process,
};
pub use foreground::{ForegroundCallback, ForegroundMonitor};
pub use overlay::run_focus_overlay_experiment;
pub use process_metrics::{
    sample_host_and_owned_webview2, CpuUsageSampler, HostMetricsSample, WebView2MetricsSample,
};
pub use single_instance::SingleInstanceLock;
pub use system_events::{SystemEventCallback, SystemEventListener, SystemWakeEvent};

pub fn platform_label() -> &'static str {
    #[cfg(all(target_os = "windows", target_arch = "x86_64"))]
    {
        "windows-x64"
    }
    #[cfg(all(target_os = "windows", target_arch = "aarch64"))]
    {
        "windows-arm64"
    }
    #[cfg(not(target_os = "windows"))]
    {
        "non-windows-stub"
    }
}
