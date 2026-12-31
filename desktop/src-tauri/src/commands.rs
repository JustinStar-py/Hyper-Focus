use crate::benchmark::start_cycle_benchmark;
use crate::state::AppState;
use hyperfocus_core::{
    report_to_csv, report_to_json, sanitize_diagnostic_text, BenchmarkConfig, BenchmarkReport,
    DiagnosticEntry, ExportFormat, OverlayExperimentResult, ProcessDiagnostics,
    MAX_BENCHMARK_CYCLES,
};
use hyperfocus_win32::{pick_save_report_path, run_focus_overlay_experiment};
use serde::Serialize;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use tauri::{AppHandle, Emitter, Manager, State};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportReportResult {
    pub saved: bool,
    pub format: ExportFormat,
    pub file_name: Option<String>,
    pub bytes_written: Option<usize>,
}

#[tauri::command]
pub fn get_diagnostics(state: State<'_, AppState>) -> ProcessDiagnostics {
    state.collect_diagnostics()
}

#[tauri::command]
pub fn run_memory_probe(state: State<'_, AppState>) -> ProcessDiagnostics {
    let diag = state.collect_diagnostics();
    state.log(
        "INFO",
        "memory",
        format!(
            "نمونه‌برداری حافظه ثبت شد (Host Private WS: {:?} B، WebView2: {:?} پردازش).",
            diag.host_memory.private_working_set_bytes, diag.webview2_process_count
        ),
    );
    diag
}

#[tauri::command]
pub fn set_foreground_monitoring(
    app: AppHandle,
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<bool, String> {
    if enabled {
        let app_clone = app.clone();
        let cb = Arc::new(move |info| {
            let st = app_clone.state::<AppState>();
            if let Ok(mut cur) = st.current_foreground.lock() {
                *cur = Some(info);
            }
            if let Ok(cur) = st.current_foreground.lock() {
                if let Some(latest) = cur.as_ref() {
                    let _ = app_clone.emit("hf:foreground-changed", latest);
                }
            }
        });
        state.foreground_monitor.start(state.started_at, cb)?;
        state.log(
            "INFO",
            "foreground",
            "شناسایی رویدادمحور برنامه فعال روشن شد (بدون خواندن عنوان پنجره یا محتوا).",
        );
        Ok(true)
    } else {
        state.foreground_monitor.stop();
        if let Ok(mut cur) = state.current_foreground.lock() {
            *cur = None;
        }
        state.log("INFO", "foreground", "شناسایی برنامه فعال خاموش شد.");
        Ok(false)
    }
}

#[tauri::command]
pub async fn trigger_focus_overlay(app: AppHandle) -> Result<OverlayExperimentResult, String> {
    let state = app.state::<AppState>();
    state.log(
        "INFO",
        "overlay",
        "آزمایش صفحه تمرکز بومی Win32 به درخواست کاربر اجرا شد.",
    );

    let result = tauri::async_runtime::spawn_blocking(run_focus_overlay_experiment)
        .await
        .map_err(|e| format!("خطای اجرای نخ صفحه تمرکز: {e}"))??;

    let st = app.state::<AppState>();
    if let Ok(mut slot) = st.last_overlay_result.lock() {
        *slot = Some(result.clone());
    }
    st.log(
        "INFO",
        "overlay",
        format!(
            "صفحه تمرکز بسته شد (مانیتورها: {}، ساخت: {:.1}ms، نخستین ترسیم: {:?}ms).",
            result.monitor_count,
            result.creation_ms,
            result.first_paint_ms.map(|v| (v * 10.0).round() / 10.0)
        ),
    );
    Ok(result)
}

#[tauri::command]
pub fn start_benchmark(
    app: AppHandle,
    cycles: Option<u32>,
) -> Result<BenchmarkReport, String> {
    let requested_cycles = cycles.unwrap_or(MAX_BENCHMARK_CYCLES);
    let config = BenchmarkConfig {
        cycles: requested_cycles,
        ..Default::default()
    };
    config.validate()?;
    start_cycle_benchmark(app, config)
}

#[tauri::command]
pub fn cancel_benchmark(state: State<'_, AppState>) -> BenchmarkReport {
    state.benchmark_cancel.store(true, Ordering::SeqCst);
    state.log("WARN", "benchmark", "درخواست لغو آزمایش چرخه‌ای ثبت شد.");
    state.snapshot_benchmark()
}

#[tauri::command]
pub fn get_benchmark_report(state: State<'_, AppState>) -> BenchmarkReport {
    state.snapshot_benchmark()
}

#[tauri::command]
pub async fn export_report(
    app: AppHandle,
    format: ExportFormat,
) -> Result<ExportReportResult, String> {
    let report = app.state::<AppState>().snapshot_benchmark();
    let payload = match format {
        ExportFormat::Csv => report_to_csv(&report),
        ExportFormat::Json => {
            report_to_json(&report).map_err(|e| format!("تبدیل گزارش به JSON ناموفق بود: {e}"))?
        }
    };

    let default_name = match format {
        ExportFormat::Csv => "hyperfocus-poc-benchmark.csv",
        ExportFormat::Json => "hyperfocus-poc-benchmark.json",
    };

    let selected = tauri::async_runtime::spawn_blocking(move || {
        pick_save_report_path(format, default_name)
    })
    .await
    .map_err(|e| format!("باز کردن دیالوگ ذخیره ناموفق بود: {e}"))??;

    let Some(path) = selected else {
        return Ok(ExportReportResult {
            saved: false,
            format,
            file_name: None,
            bytes_written: None,
        });
    };

    let bytes_len = payload.len();
    std::fs::write(&path, payload.as_bytes())
        .map_err(|e| sanitize_diagnostic_text(&format!("ذخیره فایل گزارش ناموفق بود: {e}")))?;

    let safe_file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .map(|s| s.to_string());

    app.state::<AppState>().log(
        "INFO",
        "export",
        format!(
            "گزارش آزمایشی با فرمت {:?} ذخیره شد ({bytes_len} بایت).",
            format
        ),
    );

    Ok(ExportReportResult {
        saved: true,
        format,
        file_name: safe_file_name,
        bytes_written: Some(bytes_len),
    })
}

#[tauri::command]
pub fn get_diagnostic_logs(state: State<'_, AppState>) -> Vec<DiagnosticEntry> {
    state.snapshot_logs()
}

#[tauri::command]
pub fn build_clipboard_summary(state: State<'_, AppState>) -> String {
    state.build_clipboard_summary()
}
