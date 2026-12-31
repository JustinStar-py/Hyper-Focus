use crate::benchmark::start_cycle_benchmark;
use crate::state::{AppState, DesktopPolicyOverview, PolicyMutationResult};
use crate::tray::sync_tray_tooltip;
use hyperfocus_core::{
    report_to_csv, report_to_json, sanitize_diagnostic_text, BenchmarkConfig, BenchmarkReport,
    DesktopAppCandidate, DiagnosticEntry, ExportFormat, MemoryMeasurement, OverlayExperimentResult,
    Plan, ProcessDiagnostics, ProtectionSettings, MAX_BENCHMARK_CYCLES,
};
use hyperfocus_win32::{
    discover_desktop_apps, pick_open_json_path, pick_save_report_path, run_focus_overlay_experiment,
};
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

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PolicySyncResult {
    pub completed: bool,
    pub file_name: Option<String>,
    pub imported_count: usize,
    pub message_fa: String,
    pub state: DesktopPolicyOverview,
}

// ---------------- Policy Engine & Storage Commands (v1.0.0) ----------------

#[tauri::command]
pub fn get_policy_state(state: State<'_, AppState>) -> DesktopPolicyOverview {
    state.collect_policy_overview()
}

#[tauri::command]
pub fn list_desktop_apps() -> Vec<DesktopAppCandidate> {
    discover_desktop_apps()
}

#[tauri::command]
pub fn reconcile_policy(app: AppHandle, state: State<'_, AppState>) -> DesktopPolicyOverview {
    let mut overview = state.reconcile_policy("manual");
    state.enforcer.sync_with_snapshot(&app, &overview.snapshot);
    overview.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &overview);
    overview
}

#[tauri::command]
pub fn save_plan(
    app: AppHandle,
    state: State<'_, AppState>,
    plan: Plan,
    original: Option<Plan>,
) -> Result<PolicyMutationResult, String> {
    let mut res = state.save_plan(plan, original)?;
    state.enforcer.sync_with_snapshot(&app, &res.state.snapshot);
    res.state.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &res.state);
    Ok(res)
}

#[tauri::command]
pub fn delete_plan(
    app: AppHandle,
    state: State<'_, AppState>,
    plan: Plan,
) -> Result<PolicyMutationResult, String> {
    let mut res = state.delete_plan(plan)?;
    state.enforcer.sync_with_snapshot(&app, &res.state.snapshot);
    res.state.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &res.state);
    Ok(res)
}

#[tauri::command]
pub fn update_settings(
    app: AppHandle,
    state: State<'_, AppState>,
    next: ProtectionSettings,
    previous: ProtectionSettings,
) -> Result<PolicyMutationResult, String> {
    let mut res = state.update_settings(next, previous)?;
    state.enforcer.sync_with_snapshot(&app, &res.state.snapshot);
    res.state.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &res.state);
    Ok(res)
}

#[tauri::command]
pub fn cancel_pending_change(
    app: AppHandle,
    state: State<'_, AppState>,
    id: String,
) -> Result<PolicyMutationResult, String> {
    let mut res = state.cancel_pending_change(&id)?;
    state.enforcer.sync_with_snapshot(&app, &res.state.snapshot);
    res.state.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &res.state);
    Ok(res)
}

#[tauri::command]
pub fn start_one_shot_timer(
    app: AppHandle,
    state: State<'_, AppState>,
    minutes: u32,
) -> Result<PolicyMutationResult, String> {
    let mut res = state.start_one_shot_timer(minutes)?;
    state.enforcer.sync_with_snapshot(&app, &res.state.snapshot);
    res.state.enforcement = state.current_enforcement_status();
    sync_tray_tooltip(&app, &res.state);
    Ok(res)
}

#[tauri::command]
pub fn set_ui_preferences(
    state: State<'_, AppState>,
    theme_mode: String,
    reduced_motion: bool,
) -> Result<DesktopPolicyOverview, String> {
    state.set_ui_preferences(theme_mode, reduced_motion)
}

#[tauri::command]
pub fn set_autostart(
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<DesktopPolicyOverview, String> {
    state.set_autostart(enabled)
}

#[tauri::command]
pub fn set_browser_bridge(
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<DesktopPolicyOverview, String> {
    state.set_browser_bridge(enabled)
}

#[tauri::command]
pub async fn export_policy_bundle(app: AppHandle) -> Result<PolicySyncResult, String> {
    let bytes = app.state::<AppState>().export_policy_bundle_bytes()?;
    let selected = tauri::async_runtime::spawn_blocking(|| {
        pick_save_report_path(ExportFormat::Json, "hyperfocus-policy-bundle.json")
    })
    .await
    .map_err(|e| format!("باز کردن دیالوگ ذخیره بسته طرح‌ها ناموفق بود: {e}"))??;

    let st = app.state::<AppState>();
    let Some(path) = selected else {
        return Ok(PolicySyncResult {
            completed: false,
            file_name: None,
            imported_count: 0,
            message_fa: "خروجی گرفتن از بسته طرح‌ها لغو شد.".to_string(),
            state: st.collect_policy_overview(),
        });
    };

    std::fs::write(&path, &bytes)
        .map_err(|e| sanitize_diagnostic_text(&format!("نوشتن فایل بسته طرح‌ها ناموفق بود: {e}")))?;
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .map(str::to_string);
    st.log(
        "INFO",
        "sync",
        format!(
            "بسته CRC32 طرح‌ها ذخیره شد ({} بایت).",
            bytes.len()
        ),
    );
    st.persist_diagnostics();
    Ok(PolicySyncResult {
        completed: true,
        file_name,
        imported_count: 0,
        message_fa: "بسته تأییدشده طرح‌ها (سازگار با اندروید و ویندوز) با موفقیت ذخیره شد."
            .to_string(),
        state: st.collect_policy_overview(),
    })
}

#[tauri::command]
pub async fn import_policy_bundle(app: AppHandle) -> Result<PolicySyncResult, String> {
    let selected = tauri::async_runtime::spawn_blocking(pick_open_json_path)
        .await
        .map_err(|e| format!("باز کردن دیالوگ انتخاب فایل ناموفق بود: {e}"))??;

    let st = app.state::<AppState>();
    let Some(path) = selected else {
        return Ok(PolicySyncResult {
            completed: false,
            file_name: None,
            imported_count: 0,
            message_fa: "وارد کردن بسته طرح‌ها لغو شد.".to_string(),
            state: st.collect_policy_overview(),
        });
    };

    let bytes = std::fs::read(&path)
        .map_err(|e| sanitize_diagnostic_text(&format!("خواندن فایل بسته طرح‌ها ناموفق بود: {e}")))?;
    let (count, mut overview) = st.import_policy_bundle_bytes(&bytes)?;
    st.enforcer.sync_with_snapshot(&app, &overview.snapshot);
    overview.enforcement = st.current_enforcement_status();
    sync_tray_tooltip(&app, &overview);

    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .map(str::to_string);
    Ok(PolicySyncResult {
        completed: true,
        file_name,
        imported_count: count,
        message_fa: format!("{count} طرح از بسته تأییدشده CRC32 با موفقیت وارد شد."),
        state: overview,
    })
}

// ---------------- Diagnostics, Overlay & Benchmark Commands ----------------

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
            "نمونه‌برداری حافظه ثبت شد (Private WS: {:?} B، Private Bytes: {:?} B، Handles: {:?}، GDI: {:?}، USER: {:?}، WebView2: {:?}).",
            diag.host_memory.private_working_set_bytes,
            diag.host_memory.private_bytes,
            diag.handle_count,
            diag.gdi_object_count,
            diag.user_object_count,
            diag.webview2_process_count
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
            let _ = app_clone.emit("hf:foreground-changed", &info);
            let st = app_clone.state::<AppState>();
            if let Ok(mut cur) = st.current_foreground.lock() {
                *cur = Some(info);
            };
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
            "صفحه تمرکز بسته شد (مانیتورها: {}، ساخت: {:.1}ms، نخستین ترسیم: {:?}ms، دلیل: {:?}).",
            result.monitor_count,
            result.creation_ms,
            result.first_paint_ms.map(|v| (v * 10.0).round() / 10.0),
            result.dismiss_reason
        ),
    );
    Ok(result)
}

#[tauri::command]
pub fn start_benchmark(app: AppHandle, cycles: Option<u32>) -> Result<BenchmarkReport, String> {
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
    let (before_host, _) = app.state::<AppState>().sample_metrics_tracking_wv2();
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

    // Runs in an isolated short-lived helper process so Explorer/OneDrive shell extensions
    // never load into the long-lived tray host process.
    let selected =
        tauri::async_runtime::spawn_blocking(move || pick_save_report_path(format, default_name))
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

    let (after_host, _) = app.state::<AppState>().sample_metrics_tracking_wv2();
    let before_priv_mb = before_host
        .memory
        .private_bytes
        .map(MemoryMeasurement::bytes_to_mb)
        .unwrap_or(0.0);
    let after_priv_mb = after_host
        .memory
        .private_bytes
        .map(MemoryMeasurement::bytes_to_mb)
        .unwrap_or(0.0);

    let safe_file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .map(str::to_string);

    app.state::<AppState>().log(
        "INFO",
        "export",
        format!(
            "گزارش {:?} با دیالوگ ایزوله ذخیره شد ({bytes_len} بایت · PrivateBytes: {before_priv_mb:.2}→{after_priv_mb:.2} MB · Handles: {:?}→{:?}).",
            format, before_host.handle_count, after_host.handle_count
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
