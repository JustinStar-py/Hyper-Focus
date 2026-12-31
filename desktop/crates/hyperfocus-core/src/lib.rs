#![forbid(unsafe_code)]

use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

pub const APP_VERSION: &str = "0.0.1";
pub const MAX_BENCHMARK_CYCLES: u32 = 50;
pub const MAX_DIAGNOSTIC_LOG_ENTRIES: usize = 50;

pub const TARGET_TRAY_INITIAL_RAM_MB: f64 = 18.0;
pub const TARGET_AFTER_CLOSE_RAM_MB: f64 = 25.0;
pub const TARGET_WEBVIEW2_SHUTDOWN_MS: f64 = 10_000.0;
pub const TARGET_IDLE_CPU_PERCENT: f64 = 0.1;
pub const TARGET_GROWTH_10_TO_50_MB: f64 = 5.0;
pub const TARGET_OVERLAY_FIRST_PAINT_MS: f64 = 150.0;
pub const TARGET_INSTALLER_SIZE_MB: f64 = 20.0;

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MemoryMeasurement {
    pub private_working_set_bytes: Option<u64>,
    pub private_bytes: Option<u64>,
    pub working_set_bytes: Option<u64>,
}

impl MemoryMeasurement {
    pub fn bytes_to_mb(bytes: u64) -> f64 {
        bytes as f64 / (1024.0 * 1024.0)
    }

    pub fn add_assign(&mut self, other: &Self) {
        self.private_working_set_bytes = match (
            self.private_working_set_bytes,
            other.private_working_set_bytes,
        ) {
            (Some(a), Some(b)) => Some(a.saturating_add(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        };
        self.private_bytes = match (self.private_bytes, other.private_bytes) {
            (Some(a), Some(b)) => Some(a.saturating_add(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        };
        self.working_set_bytes = match (self.working_set_bytes, other.working_set_bytes) {
            (Some(a), Some(b)) => Some(a.saturating_add(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        };
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ForegroundAppKind {
    Win32,
    PackagedMsix,
    Inaccessible,
    Unknown,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ForegroundAppInfo {
    /// Minimal sanitized executable name or package identifier (no window title, no user path).
    pub executable_name: String,
    pub app_kind: ForegroundAppKind,
    pub observed_at_uptime_ms: u64,
    pub note: Option<String>,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum OverlayDismissReason {
    AutoTimeout5s,
    EscapeKey,
    CloseButton,
    Cancelled,
    Error,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OverlayExperimentResult {
    pub monitor_count: u32,
    pub creation_ms: f64,
    pub first_paint_ms: Option<f64>,
    pub dismiss_reason: OverlayDismissReason,
    pub duration_ms: f64,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum TargetStatus {
    Pass,
    Fail,
    Unavailable,
    Untested,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TargetEvaluation {
    pub id: String,
    pub label_fa: String,
    pub target_description_fa: String,
    pub measured_value: Option<f64>,
    pub unit: String,
    pub status: TargetStatus,
    pub note_fa: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ProcessDiagnostics {
    pub app_version: String,
    pub platform: String,
    pub is_preview_mock: bool,
    pub launched_in_background: bool,
    pub uptime_ms: u64,
    pub pid: u32,
    pub host_memory: MemoryMeasurement,
    pub initial_tray_memory: Option<MemoryMeasurement>,
    pub last_closed_host_memory: Option<MemoryMeasurement>,
    pub cpu_usage_percent: Option<f64>,
    pub handle_count: Option<u32>,
    pub thread_count: Option<u32>,
    pub dashboard_open: bool,
    pub dashboard_open_count: u64,
    pub dashboard_close_count: u64,
    pub last_dashboard_creation_ms: Option<f64>,
    pub last_overlay_creation_ms: Option<f64>,
    pub last_overlay_first_paint_ms: Option<f64>,
    pub last_overlay_monitor_count: Option<u32>,
    pub webview2_process_count: Option<u32>,
    pub webview2_memory: MemoryMeasurement,
    pub webview2_last_shutdown_ms: Option<u64>,
    pub foreground_monitoring_enabled: bool,
    pub current_foreground: Option<ForegroundAppInfo>,
    pub target_evaluations: Vec<TargetEvaluation>,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum BenchmarkState {
    Idle,
    Running,
    Completed,
    Cancelled,
    Failed,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum ExportFormat {
    Csv,
    Json,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkConfig {
    pub cycles: u32,
    pub settle_timeout_ms: u64,
    pub open_hold_ms: u64,
}

impl Default for BenchmarkConfig {
    fn default() -> Self {
        Self {
            cycles: MAX_BENCHMARK_CYCLES,
            settle_timeout_ms: 10_000,
            open_hold_ms: 600,
        }
    }
}

impl BenchmarkConfig {
    pub fn validate(&self) -> Result<(), String> {
        if self.cycles == 0 || self.cycles > MAX_BENCHMARK_CYCLES {
            return Err(format!(
                "تعداد چرخه‌ها باید بین ۱ و {MAX_BENCHMARK_CYCLES} باشد."
            ));
        }
        if !(1_000..=30_000).contains(&self.settle_timeout_ms) {
            return Err("زمان انتظار بسته شدن WebView2 خارج از بازه مجاز است.".to_string());
        }
        if !(200..=5_000).contains(&self.open_hold_ms) {
            return Err("زمان مکث باز بودن پنجره خارج از بازه مجاز است.".to_string());
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkCycleSample {
    pub cycle: u32,
    pub dashboard_creation_ms: Option<f64>,
    pub open_host_private_ws_bytes: Option<u64>,
    pub open_webview2_process_count: Option<u32>,
    pub open_webview2_private_ws_bytes: Option<u64>,
    pub closed_host_private_ws_bytes: Option<u64>,
    pub closed_host_private_bytes: Option<u64>,
    pub closed_handle_count: Option<u32>,
    pub closed_webview2_process_count: Option<u32>,
    pub webview2_shutdown_ms: Option<u64>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkMilestones {
    pub initial_host_private_ws_bytes: Option<u64>,
    pub initial_host_private_bytes: Option<u64>,
    pub initial_handle_count: Option<u32>,
    pub after_first_close_private_ws_bytes: Option<u64>,
    pub after_cycle_10_private_ws_bytes: Option<u64>,
    pub after_cycle_25_private_ws_bytes: Option<u64>,
    pub after_cycle_50_private_ws_bytes: Option<u64>,
    pub growth_10_to_50_bytes: Option<i64>,
    pub handle_delta_initial_to_end: Option<i64>,
    pub max_webview2_shutdown_ms: Option<u64>,
    pub error_count: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkReport {
    pub schema_version: u32,
    pub app_version: String,
    pub is_preview_mock: bool,
    pub state: BenchmarkState,
    pub planned_cycles: u32,
    pub completed_cycles: u32,
    pub started_at_uptime_ms: u64,
    pub finished_at_uptime_ms: Option<u64>,
    pub milestones: BenchmarkMilestones,
    pub samples: Vec<BenchmarkCycleSample>,
    pub target_evaluations: Vec<TargetEvaluation>,
    pub notes: Vec<String>,
}

impl BenchmarkReport {
    pub fn idle() -> Self {
        Self {
            schema_version: 1,
            app_version: APP_VERSION.to_string(),
            is_preview_mock: false,
            state: BenchmarkState::Idle,
            planned_cycles: MAX_BENCHMARK_CYCLES,
            completed_cycles: 0,
            started_at_uptime_ms: 0,
            finished_at_uptime_ms: None,
            milestones: BenchmarkMilestones::default(),
            samples: Vec::new(),
            target_evaluations: Vec::new(),
            notes: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticEntry {
    pub uptime_ms: u64,
    pub level: String,
    pub category: String,
    pub message: String,
}

#[derive(Debug, Clone, Default)]
pub struct DiagnosticRingBuffer {
    entries: VecDeque<DiagnosticEntry>,
}

impl DiagnosticRingBuffer {
    pub fn new() -> Self {
        Self {
            entries: VecDeque::with_capacity(MAX_DIAGNOSTIC_LOG_ENTRIES),
        }
    }

    pub fn push(
        &mut self,
        uptime_ms: u64,
        level: &str,
        category: &str,
        message: impl Into<String>,
    ) {
        if self.entries.len() >= MAX_DIAGNOSTIC_LOG_ENTRIES {
            self.entries.pop_front();
        }
        self.entries.push_back(DiagnosticEntry {
            uptime_ms,
            level: level.to_string(),
            category: category.to_string(),
            message: sanitize_diagnostic_text(&message.into()),
        });
    }

    pub fn snapshot(&self) -> Vec<DiagnosticEntry> {
        self.entries.iter().cloned().collect()
    }
}

/// Strips directory segments so no Windows username or full user path is stored or exported.
pub fn sanitize_executable_name(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return "نامشخص".to_string();
    }
    let basename = trimmed.rsplit(['\\', '/']).next().unwrap_or(trimmed).trim();
    if basename.is_empty() {
        return "نامشخص".to_string();
    }
    basename.chars().take(128).collect()
}

/// Redacts common Windows user-profile path patterns in diagnostic messages.
pub fn sanitize_diagnostic_text(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let chars: Vec<char> = input.chars().collect();
    let lower: Vec<char> = input.to_lowercase().chars().collect();
    let pattern: Vec<char> = ":\\users\\".chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if i + 1 + pattern.len() <= lower.len()
            && chars[i].is_ascii_alphabetic()
            && lower[i + 1..i + 1 + pattern.len()] == pattern[..]
        {
            out.push_str("%USERPROFILE%");
            i += 1 + pattern.len();
            while i < chars.len()
                && chars[i] != '\\'
                && chars[i] != '/'
                && !chars[i].is_whitespace()
            {
                i += 1;
            }
        } else {
            out.push(chars[i]);
            i += 1;
        }
    }
    out
}

pub fn compute_milestones(
    initial_host_memory: MemoryMeasurement,
    initial_handle_count: Option<u32>,
    samples: &[BenchmarkCycleSample],
) -> BenchmarkMilestones {
    let sample_at = |cycle: u32| samples.iter().find(|s| s.cycle == cycle);

    let after_first = sample_at(1).and_then(|s| s.closed_host_private_ws_bytes);
    let after_10 = sample_at(10).and_then(|s| s.closed_host_private_ws_bytes);
    let after_25 = sample_at(25).and_then(|s| s.closed_host_private_ws_bytes);
    let after_50 = sample_at(50).and_then(|s| s.closed_host_private_ws_bytes);

    let growth_10_to_50_bytes = match (after_10, after_50) {
        (Some(m10), Some(m50)) => Some(m50 as i64 - m10 as i64),
        _ => None,
    };

    let last_handle = samples.last().and_then(|s| s.closed_handle_count);
    let handle_delta_initial_to_end = match (initial_handle_count, last_handle) {
        (Some(start), Some(end)) => Some(end as i64 - start as i64),
        _ => None,
    };

    let max_webview2_shutdown_ms = samples.iter().filter_map(|s| s.webview2_shutdown_ms).max();

    let error_count = samples.iter().filter(|s| s.error.is_some()).count() as u32;

    BenchmarkMilestones {
        initial_host_private_ws_bytes: initial_host_memory.private_working_set_bytes,
        initial_host_private_bytes: initial_host_memory.private_bytes,
        initial_handle_count,
        after_first_close_private_ws_bytes: after_first,
        after_cycle_10_private_ws_bytes: after_10,
        after_cycle_25_private_ws_bytes: after_25,
        after_cycle_50_private_ws_bytes: after_50,
        growth_10_to_50_bytes,
        handle_delta_initial_to_end,
        max_webview2_shutdown_ms,
        error_count,
    }
}

#[derive(Default)]
pub struct TargetInputs {
    pub initial_tray_private_ws_bytes: Option<u64>,
    pub after_close_private_ws_bytes: Option<u64>,
    pub webview2_shutdown_ms: Option<u64>,
    pub idle_cpu_percent: Option<f64>,
    pub growth_10_to_50_bytes: Option<i64>,
    pub handle_delta_initial_to_end: Option<i64>,
    pub benchmark_completed_50: bool,
    pub overlay_first_paint_ms: Option<f64>,
    pub installer_size_mb: Option<f64>,
    pub launched_in_background: bool,
    pub benchmark_errors: Option<u32>,
}

pub fn evaluate_targets(inputs: &TargetInputs) -> Vec<TargetEvaluation> {
    let mut out = Vec::with_capacity(8);

    // 1. Tray-only initial RAM < 18 MB
    out.push(if !inputs.launched_in_background {
        TargetEvaluation {
            id: "tray_initial_ram".to_string(),
            label_fa: "حافظه اولیه در حالت Tray".to_string(),
            target_description_fa: "کمتر از ۱۸ مگابایت (شروع با --background)".to_string(),
            measured_value: None,
            unit: "MB".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some(
                "برای سنجش دقیق، برنامه باید با آرگومان --background اجرا شود.".to_string(),
            ),
        }
    } else if let Some(bytes) = inputs.initial_tray_private_ws_bytes {
        let mb = round2(MemoryMeasurement::bytes_to_mb(bytes));
        TargetEvaluation {
            id: "tray_initial_ram".to_string(),
            label_fa: "حافظه اولیه در حالت Tray".to_string(),
            target_description_fa: "کمتر از ۱۸ مگابایت".to_string(),
            measured_value: Some(mb),
            unit: "MB".to_string(),
            status: if mb < TARGET_TRAY_INITIAL_RAM_MB {
                TargetStatus::Pass
            } else {
                TargetStatus::Fail
            },
            note_fa: None,
        }
    } else {
        TargetEvaluation {
            id: "tray_initial_ram".to_string(),
            label_fa: "حافظه اولیه در حالت Tray".to_string(),
            target_description_fa: "کمتر از ۱۸ مگابایت".to_string(),
            measured_value: None,
            unit: "MB".to_string(),
            status: TargetStatus::Unavailable,
            note_fa: Some("Private Working Set در این سیستم در دسترس نیست.".to_string()),
        }
    });

    // 2. RAM after dashboard close < 25 MB
    out.push(match inputs.after_close_private_ws_bytes {
        Some(bytes) => {
            let mb = round2(MemoryMeasurement::bytes_to_mb(bytes));
            TargetEvaluation {
                id: "after_close_ram".to_string(),
                label_fa: "حافظه پس از بستن داشبورد".to_string(),
                target_description_fa: "کمتر از ۲۵ مگابایت".to_string(),
                measured_value: Some(mb),
                unit: "MB".to_string(),
                status: if mb < TARGET_AFTER_CLOSE_RAM_MB {
                    TargetStatus::Pass
                } else {
                    TargetStatus::Fail
                },
                note_fa: None,
            }
        }
        None => TargetEvaluation {
            id: "after_close_ram".to_string(),
            label_fa: "حافظه پس از بستن داشبورد".to_string(),
            target_description_fa: "کمتر از ۲۵ مگابایت".to_string(),
            measured_value: None,
            unit: "MB".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("پس از حداقل یک بار بستن داشبورد ثبت می‌شود.".to_string()),
        },
    });

    // 3. WebView2 process shutdown within 10 seconds
    out.push(match inputs.webview2_shutdown_ms {
        Some(ms) => TargetEvaluation {
            id: "webview2_shutdown".to_string(),
            label_fa: "زمان خروج پردازش‌های WebView2".to_string(),
            target_description_fa: "کمتر از ۱۰ ثانیه".to_string(),
            measured_value: Some(ms as f64),
            unit: "ms".to_string(),
            status: if (ms as f64) <= TARGET_WEBVIEW2_SHUTDOWN_MS {
                TargetStatus::Pass
            } else {
                TargetStatus::Fail
            },
            note_fa: None,
        },
        None => TargetEvaluation {
            id: "webview2_shutdown".to_string(),
            label_fa: "زمان خروج پردازش‌های WebView2".to_string(),
            target_description_fa: "کمتر از ۱۰ ثانیه".to_string(),
            measured_value: None,
            unit: "ms".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("پس از بستن پنجره یا اجرای آزمایش ۵۰ مرحله‌ای سنجیده می‌شود.".to_string()),
        },
    });

    // 4. Idle CPU < 0.1%
    out.push(match inputs.idle_cpu_percent {
        Some(cpu) => {
            let v = round2(cpu);
            TargetEvaluation {
                id: "idle_cpu".to_string(),
                label_fa: "مصرف پردازنده در حالت بیکار".to_string(),
                target_description_fa: "کمتر از ۰.۱ درصد".to_string(),
                measured_value: Some(v),
                unit: "%".to_string(),
                status: if v < TARGET_IDLE_CPU_PERCENT {
                    TargetStatus::Pass
                } else {
                    TargetStatus::Fail
                },
                note_fa: Some(
                    "اندازه‌گیری لحظه‌ای؛ برای ارزیابی واقعی باید در حالت Tray بررسی شود."
                        .to_string(),
                ),
            }
        }
        None => TargetEvaluation {
            id: "idle_cpu".to_string(),
            label_fa: "مصرف پردازنده در حالت بیکار".to_string(),
            target_description_fa: "کمتر از ۰.۱ درصد".to_string(),
            measured_value: None,
            unit: "%".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("نمونه دوم پردازنده هنوز ثبت نشده است.".to_string()),
        },
    });

    // 5. Memory growth < 5 MB between cycles 10 and 50
    out.push(match inputs.growth_10_to_50_bytes {
        Some(delta) => {
            let mb = round2(delta as f64 / (1024.0 * 1024.0));
            TargetEvaluation {
                id: "growth_10_to_50".to_string(),
                label_fa: "رشد حافظه بین چرخه ۱۰ تا ۵۰".to_string(),
                target_description_fa: "کمتر از ۵ مگابایت".to_string(),
                measured_value: Some(mb),
                unit: "MB".to_string(),
                status: if mb < TARGET_GROWTH_10_TO_50_MB {
                    TargetStatus::Pass
                } else {
                    TargetStatus::Fail
                },
                note_fa: None,
            }
        }
        None => TargetEvaluation {
            id: "growth_10_to_50".to_string(),
            label_fa: "رشد حافظه بین چرخه ۱۰ تا ۵۰".to_string(),
            target_description_fa: "کمتر از ۵ مگابایت".to_string(),
            measured_value: None,
            unit: "MB".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("نیازمند تکمیل آزمایش ۵۰ مرحله‌ای است.".to_string()),
        },
    });

    // 6. No continuous resource leaks (handle delta + zero benchmark errors across 50 cycles)
    out.push(if !inputs.benchmark_completed_50 {
        TargetEvaluation {
            id: "resource_leaks".to_string(),
            label_fa: "عدم نشت پیوسته منابع (Handle)".to_string(),
            target_description_fa: "رشد Handle کمتر از ۵۰ و بدون خطا در ۵۰ چرخه".to_string(),
            measured_value: None,
            unit: "handles".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("نیازمند تکمیل آزمایش ۵۰ مرحله‌ای است.".to_string()),
        }
    } else if let Some(delta) = inputs.handle_delta_initial_to_end {
        let errs = inputs.benchmark_errors.unwrap_or(0);
        let ok = delta < 50 && errs == 0;
        TargetEvaluation {
            id: "resource_leaks".to_string(),
            label_fa: "عدم نشت پیوسته منابع (Handle)".to_string(),
            target_description_fa: "رشد Handle کمتر از ۵۰ و بدون خطا در ۵۰ چرخه".to_string(),
            measured_value: Some(delta as f64),
            unit: "handles".to_string(),
            status: if ok {
                TargetStatus::Pass
            } else {
                TargetStatus::Fail
            },
            note_fa: if errs > 0 {
                Some(format!("تعداد خطا در آزمایش: {errs}"))
            } else {
                None
            },
        }
    } else {
        TargetEvaluation {
            id: "resource_leaks".to_string(),
            label_fa: "عدم نشت پیوسته منابع (Handle)".to_string(),
            target_description_fa: "رشد Handle کمتر از ۵۰ و بدون خطا در ۵۰ چرخه".to_string(),
            measured_value: None,
            unit: "handles".to_string(),
            status: TargetStatus::Unavailable,
            note_fa: Some("شمارنده Handle در این سیستم در دسترس نیست.".to_string()),
        }
    });

    // 7. Overlay first-paint latency < 150 ms
    out.push(match inputs.overlay_first_paint_ms {
        Some(ms) => {
            let v = round2(ms);
            TargetEvaluation {
                id: "overlay_first_paint".to_string(),
                label_fa: "تأخیر نخستین ترسیم صفحه تمرکز بومی".to_string(),
                target_description_fa: "کمتر از ۱۵۰ میلی‌ثانیه".to_string(),
                measured_value: Some(v),
                unit: "ms".to_string(),
                status: if v < TARGET_OVERLAY_FIRST_PAINT_MS {
                    TargetStatus::Pass
                } else {
                    TargetStatus::Fail
                },
                note_fa: None,
            }
        }
        None => TargetEvaluation {
            id: "overlay_first_paint".to_string(),
            label_fa: "تأخیر نخستین ترسیم صفحه تمرکز بومی".to_string(),
            target_description_fa: "کمتر از ۱۵۰ میلی‌ثانیه".to_string(),
            measured_value: None,
            unit: "ms".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("با اجرای «آزمایش صفحه تمرکز» سنجیده می‌شود.".to_string()),
        },
    });

    // 8. Installer size < 20 MB (verified at CI packaging, never fabricated at runtime)
    out.push(match inputs.installer_size_mb {
        Some(mb) => {
            let v = round2(mb);
            TargetEvaluation {
                id: "installer_size".to_string(),
                label_fa: "حجم فایل نصاب (بدون رانتایم WebView2)".to_string(),
                target_description_fa: "کمتر از ۲۰ مگابایت".to_string(),
                measured_value: Some(v),
                unit: "MB".to_string(),
                status: if v < TARGET_INSTALLER_SIZE_MB {
                    TargetStatus::Pass
                } else {
                    TargetStatus::Fail
                },
                note_fa: None,
            }
        }
        None => TargetEvaluation {
            id: "installer_size".to_string(),
            label_fa: "حجم فایل نصاب (بدون رانتایم WebView2)".to_string(),
            target_description_fa: "کمتر از ۲۰ مگابایت".to_string(),
            measured_value: None,
            unit: "MB".to_string(),
            status: TargetStatus::Untested,
            note_fa: Some("در خروجی GitHub Actions و فایل SHA256SUMS بررسی می‌شود.".to_string()),
        },
    });

    out
}

pub fn report_to_json(report: &BenchmarkReport) -> Result<String, serde_json::Error> {
    serde_json::to_string_pretty(report)
}

pub fn report_to_csv(report: &BenchmarkReport) -> String {
    let mut out = String::new();
    out.push_str("# Hyper Focus Desktop PoC Benchmark Report\n");
    out.push_str(&format!("# app_version={}\n", report.app_version));
    out.push_str(&format!("# state={:?}\n", report.state));
    out.push_str(&format!(
        "# completed_cycles={}/{}\n",
        report.completed_cycles, report.planned_cycles
    ));
    out.push_str(&format!(
        "# initial_host_private_ws_bytes={}\n",
        fmt_opt_u64(report.milestones.initial_host_private_ws_bytes)
    ));
    out.push_str(&format!(
        "# after_first_close_private_ws_bytes={}\n",
        fmt_opt_u64(report.milestones.after_first_close_private_ws_bytes)
    ));
    out.push_str(&format!(
        "# after_cycle_10_private_ws_bytes={}\n",
        fmt_opt_u64(report.milestones.after_cycle_10_private_ws_bytes)
    ));
    out.push_str(&format!(
        "# after_cycle_25_private_ws_bytes={}\n",
        fmt_opt_u64(report.milestones.after_cycle_25_private_ws_bytes)
    ));
    out.push_str(&format!(
        "# after_cycle_50_private_ws_bytes={}\n",
        fmt_opt_u64(report.milestones.after_cycle_50_private_ws_bytes)
    ));
    out.push_str(&format!(
        "# growth_10_to_50_bytes={}\n",
        fmt_opt_i64(report.milestones.growth_10_to_50_bytes)
    ));
    out.push_str(&format!(
        "# handle_delta_initial_to_end={}\n",
        fmt_opt_i64(report.milestones.handle_delta_initial_to_end)
    ));
    out.push_str(&format!(
        "# max_webview2_shutdown_ms={}\n",
        fmt_opt_u64(report.milestones.max_webview2_shutdown_ms)
    ));
    out.push_str(
        "cycle,dashboard_creation_ms,open_host_private_ws_bytes,open_webview2_process_count,open_webview2_private_ws_bytes,closed_host_private_ws_bytes,closed_host_private_bytes,closed_handle_count,closed_webview2_process_count,webview2_shutdown_ms,error\n",
    );
    for s in &report.samples {
        out.push_str(&format!(
            "{},{},{},{},{},{},{},{},{},{},{}\n",
            s.cycle,
            fmt_opt_f64(s.dashboard_creation_ms),
            fmt_opt_u64(s.open_host_private_ws_bytes),
            fmt_opt_u32(s.open_webview2_process_count),
            fmt_opt_u64(s.open_webview2_private_ws_bytes),
            fmt_opt_u64(s.closed_host_private_ws_bytes),
            fmt_opt_u64(s.closed_host_private_bytes),
            fmt_opt_u32(s.closed_handle_count),
            fmt_opt_u32(s.closed_webview2_process_count),
            fmt_opt_u64(s.webview2_shutdown_ms),
            csv_escape(s.error.as_deref().unwrap_or("")),
        ));
    }
    out
}

pub fn format_diagnostics_summary(
    diag: &ProcessDiagnostics,
    report: &BenchmarkReport,
    logs: &[DiagnosticEntry],
) -> String {
    let mut out = String::new();
    out.push_str(&format!(
        "Hyper Focus Desktop PoC v{} ({})\n",
        diag.app_version, diag.platform
    ));
    out.push_str(&format!(
        "PID: {} | Uptime: {} ms | BackgroundLaunch: {}\n",
        diag.pid, diag.uptime_ms, diag.launched_in_background
    ));
    out.push_str(&format!(
        "Host Private WS: {} | Host Private Bytes: {} | CPU: {} | Handles: {} | Threads: {}\n",
        fmt_bytes_mb(diag.host_memory.private_working_set_bytes),
        fmt_bytes_mb(diag.host_memory.private_bytes),
        diag.cpu_usage_percent
            .map(|c| format!("{c:.2}%"))
            .unwrap_or_else(|| "N/A".to_string()),
        fmt_opt_u32(diag.handle_count),
        fmt_opt_u32(diag.thread_count),
    ));
    out.push_str(&format!(
        "Owned WebView2 Count: {} | WebView2 Private WS: {} | Last Shutdown: {} ms\n",
        fmt_opt_u32(diag.webview2_process_count),
        fmt_bytes_mb(diag.webview2_memory.private_working_set_bytes),
        fmt_opt_u64(diag.webview2_last_shutdown_ms),
    ));
    out.push_str(&format!(
        "Dashboard Open/Close: {}/{} | Last Creation: {} ms\n",
        diag.dashboard_open_count,
        diag.dashboard_close_count,
        fmt_opt_f64(diag.last_dashboard_creation_ms),
    ));
    out.push_str(&format!(
        "Overlay Creation: {} ms | First Paint: {} ms | Monitors: {}\n",
        fmt_opt_f64(diag.last_overlay_creation_ms),
        fmt_opt_f64(diag.last_overlay_first_paint_ms),
        fmt_opt_u32(diag.last_overlay_monitor_count),
    ));
    out.push_str(&format!(
        "Benchmark: {:?} ({}/{}) | Errors: {}\n",
        report.state, report.completed_cycles, report.planned_cycles, report.milestones.error_count
    ));
    if !logs.is_empty() {
        out.push_str("\nRecent Diagnostic Events:\n");
        for entry in logs.iter().rev().take(15).rev() {
            out.push_str(&format!(
                "[{}ms][{}][{}] {}\n",
                entry.uptime_ms, entry.level, entry.category, entry.message
            ));
        }
    }
    out
}

fn round2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}

fn fmt_opt_u64(v: Option<u64>) -> String {
    v.map(|n| n.to_string()).unwrap_or_default()
}

fn fmt_opt_i64(v: Option<i64>) -> String {
    v.map(|n| n.to_string()).unwrap_or_default()
}

fn fmt_opt_u32(v: Option<u32>) -> String {
    v.map(|n| n.to_string()).unwrap_or_default()
}

fn fmt_opt_f64(v: Option<f64>) -> String {
    v.map(|n| format!("{n:.2}")).unwrap_or_default()
}

fn fmt_bytes_mb(v: Option<u64>) -> String {
    v.map(|b| format!("{:.2} MB", MemoryMeasurement::bytes_to_mb(b)))
        .unwrap_or_else(|| "N/A".to_string())
}

fn csv_escape(value: &str) -> String {
    if value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r') {
        format!("\"{}\"", value.replace('"', "\"\""))
    } else {
        value.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_executable_strips_user_paths() {
        assert_eq!(
            sanitize_executable_name(r"C:\Users\Ali\AppData\Local\Programs\Code\Code.exe"),
            "Code.exe"
        );
        assert_eq!(sanitize_executable_name("/usr/bin/firefox"), "firefox");
        assert_eq!(sanitize_executable_name("   "), "نامشخص");
    }

    #[test]
    fn sanitize_diagnostic_redacts_windows_username() {
        let raw = r"Failed reading C:\Users\SecretName\AppData\Local\file.json";
        let clean = sanitize_diagnostic_text(raw);
        assert!(!clean.contains("SecretName"));
        assert!(clean.contains("%USERPROFILE%"));
    }

    #[test]
    fn benchmark_config_validation_bounds() {
        assert!(BenchmarkConfig::default().validate().is_ok());
        assert!(BenchmarkConfig {
            cycles: 0,
            ..Default::default()
        }
        .validate()
        .is_err());
        assert!(BenchmarkConfig {
            cycles: 51,
            ..Default::default()
        }
        .validate()
        .is_err());
    }

    #[test]
    fn milestones_and_csv_export_compute_accurately() {
        let mb = 1024 * 1024_u64;
        let mut samples = Vec::new();
        for c in 1..=50 {
            samples.push(BenchmarkCycleSample {
                cycle: c,
                dashboard_creation_ms: Some(320.5),
                open_host_private_ws_bytes: Some(24 * mb),
                open_webview2_process_count: Some(6),
                open_webview2_private_ws_bytes: Some(180 * mb),
                closed_host_private_ws_bytes: Some((15 * mb) + (c as u64 * 40_000)),
                closed_host_private_bytes: Some(18 * mb),
                closed_handle_count: Some(300 + (c / 10)),
                closed_webview2_process_count: Some(0),
                webview2_shutdown_ms: Some(1_200),
                error: None,
            });
        }
        let initial = MemoryMeasurement {
            private_working_set_bytes: Some(12 * mb),
            private_bytes: Some(14 * mb),
            working_set_bytes: Some(20 * mb),
        };
        let m = compute_milestones(initial, Some(295), &samples);
        assert_eq!(m.initial_host_private_ws_bytes, Some(12 * mb));
        assert!(m.after_first_close_private_ws_bytes.is_some());
        assert!(m.after_cycle_10_private_ws_bytes.is_some());
        assert!(m.after_cycle_25_private_ws_bytes.is_some());
        assert!(m.after_cycle_50_private_ws_bytes.is_some());
        assert_eq!(m.growth_10_to_50_bytes, Some(40 * 40_000));
        assert_eq!(m.handle_delta_initial_to_end, Some(10));
        assert_eq!(m.max_webview2_shutdown_ms, Some(1_200));
        assert_eq!(m.error_count, 0);

        let report = BenchmarkReport {
            schema_version: 1,
            app_version: APP_VERSION.to_string(),
            is_preview_mock: false,
            state: BenchmarkState::Completed,
            planned_cycles: 50,
            completed_cycles: 50,
            started_at_uptime_ms: 1000,
            finished_at_uptime_ms: Some(50000),
            milestones: m,
            samples,
            target_evaluations: evaluate_targets(&TargetInputs {
                initial_tray_private_ws_bytes: Some(12 * mb),
                after_close_private_ws_bytes: Some(17 * mb),
                webview2_shutdown_ms: Some(1_200),
                idle_cpu_percent: Some(0.03),
                growth_10_to_50_bytes: Some(40 * 40_000),
                handle_delta_initial_to_end: Some(10),
                benchmark_completed_50: true,
                overlay_first_paint_ms: Some(18.4),
                installer_size_mb: None,
                launched_in_background: true,
                benchmark_errors: Some(0),
                ..Default::default()
            }),
            notes: vec![],
        };

        let csv = report_to_csv(&report);
        assert!(csv.contains("cycle,dashboard_creation_ms"));
        assert!(csv.contains("50,320.50"));
        assert!(report_to_json(&report).is_ok());

        let installer_eval = report
            .target_evaluations
            .iter()
            .find(|t| t.id == "installer_size")
            .unwrap();
        assert_eq!(installer_eval.status, TargetStatus::Untested);
    }

    #[test]
    fn ring_buffer_is_bounded_at_50_entries() {
        let mut ring = DiagnosticRingBuffer::new();
        for i in 0..80_u64 {
            ring.push(i, "INFO", "test", format!("msg {i}"));
        }
        let snap = ring.snapshot();
        assert_eq!(snap.len(), MAX_DIAGNOSTIC_LOG_ENTRIES);
        assert_eq!(snap.first().unwrap().uptime_ms, 30);
        assert_eq!(snap.last().unwrap().uptime_ms, 79);
    }
}
