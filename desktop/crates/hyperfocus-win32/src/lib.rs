pub mod app_catalog;
pub mod autostart;
pub mod clock;
pub mod enforcement_hook;
pub mod enforcement_overlay;
pub mod file_dialog;
pub mod foreground;
pub mod overlay;
pub mod process_metrics;
pub mod single_instance;
pub mod system_events;

pub use app_catalog::discover_desktop_apps;
pub use autostart::{is_autostart_enabled, set_autostart_enabled};
pub use clock::{current_clock_reading, monotonic_elapsed_ms, wall_time_ms};
pub use enforcement_hook::{
    current_foreground_window, minimize_all_visible_windows_for_exes, minimize_window_by_raw,
    EnforcementHook, ForegroundWindowEvent,
};
pub use enforcement_overlay::{EnforcementOverlayConfig, EnforcementOverlayController};
pub use file_dialog::{
    pick_open_json_path, pick_open_json_path_in_process, pick_save_report_path,
    pick_save_report_path_in_process,
};
pub use foreground::{ForegroundCallback, ForegroundMonitor};
pub use overlay::run_focus_overlay_experiment;
pub use process_metrics::{
    platform_label, sample_host_and_owned_webview2, CpuUsageSampler, HostMetricsSample,
    WebView2MetricsSample,
};
pub use single_instance::SingleInstanceLock;
pub use system_events::{SystemEventCallback, SystemEventListener, SystemWakeEvent};
