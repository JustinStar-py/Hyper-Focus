pub mod file_dialog;
pub mod foreground;
pub mod overlay;
pub mod process_metrics;
pub mod single_instance;

pub use file_dialog::{pick_save_report_path, pick_save_report_path_in_process};
pub use foreground::ForegroundMonitor;
pub use overlay::run_focus_overlay_experiment;
pub use process_metrics::{
    sample_host_and_owned_webview2, CpuUsageSampler, HostMetricsSample, WebView2MetricsSample,
};
pub use single_instance::SingleInstanceLock;

pub fn platform_label() -> &'static str {
    #[cfg(all(windows, target_arch = "x86_64"))]
    {
        "windows-x64"
    }
    #[cfg(all(windows, target_arch = "aarch64"))]
    {
        "windows-arm64"
    }
    #[cfg(not(windows))]
    {
        "non-windows"
    }
}
