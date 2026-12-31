use hyperfocus_core::{
    evaluate_targets, format_diagnostics_summary, BenchmarkReport, BenchmarkState, DiagnosticEntry,
    DiagnosticRingBuffer, ForegroundAppInfo, MemoryMeasurement, OverlayExperimentResult,
    ProcessDiagnostics, TargetInputs, APP_VERSION,
};
use hyperfocus_win32::{
    platform_label, sample_host_and_owned_webview2, CpuUsageSampler, ForegroundMonitor,
    HostMetricsSample, SingleInstanceLock, WebView2MetricsSample,
};
use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub struct AppState {
    pub started_at: Instant,
    pub launched_in_background: bool,
    pub explicit_exit: AtomicBool,
    pub dashboard_opening: AtomicBool,
    pub dashboard_open: AtomicBool,
    pub benchmark_running: AtomicBool,
    pub dashboard_open_count: AtomicU64,
    pub dashboard_close_count: AtomicU64,
    pub benchmark_cancel: AtomicBool,
    pub initial_tray_memory: Mutex<Option<MemoryMeasurement>>,
    pub last_closed_host_memory: Mutex<Option<MemoryMeasurement>>,
    pub last_dashboard_creation_ms: Mutex<Option<f64>>,
    pub last_overlay_result: Mutex<Option<OverlayExperimentResult>>,
    pub webview2_last_shutdown_ms: Mutex<Option<u64>>,
    pub tracked_wv2_pids: Mutex<HashSet<u32>>,
    pub cpu_sampler: Mutex<CpuUsageSampler>,
    pub idle_tray_cpu_percent: Mutex<Option<f64>>,
    pub foreground_monitor: ForegroundMonitor,
    pub current_foreground: Mutex<Option<ForegroundAppInfo>>,
    pub benchmark_report: Mutex<BenchmarkReport>,
    pub logs: Mutex<DiagnosticRingBuffer>,
    pub _instance_lock: Option<SingleInstanceLock>,
}

impl AppState {
    pub fn new(launched_in_background: bool, instance_lock: Option<SingleInstanceLock>) -> Self {
        let mut cpu_sampler = CpuUsageSampler::default();
        // Prime initial CPU baseline so the next sample can compute a real delta.
        let _ = cpu_sampler.sample();

        let (initial_host, _) = sample_host_and_owned_webview2(&[]);
        let initial_tray_memory = if launched_in_background {
            Some(initial_host.memory)
        } else {
            None
        };

        let mut logs = DiagnosticRingBuffer::new();
        logs.push(
            0,
            "INFO",
            "lifecycle",
            if launched_in_background {
                "راه‌اندازی در حالت پس‌زمینه (--background) بدون ساخت WebView2 انجام شد."
            } else {
                "راه‌اندازی برنامه در حالت عادی انجام شد."
            },
        );

        Self {
            started_at: Instant::now(),
            launched_in_background,
            explicit_exit: AtomicBool::new(false),
            dashboard_opening: AtomicBool::new(false),
            dashboard_open: AtomicBool::new(false),
            benchmark_running: AtomicBool::new(false),
            dashboard_open_count: AtomicU64::new(0),
            dashboard_close_count: AtomicU64::new(0),
            benchmark_cancel: AtomicBool::new(false),
            initial_tray_memory: Mutex::new(initial_tray_memory),
            last_closed_host_memory: Mutex::new(None),
            last_dashboard_creation_ms: Mutex::new(None),
            last_overlay_result: Mutex::new(None),
            webview2_last_shutdown_ms: Mutex::new(None),
            tracked_wv2_pids: Mutex::new(HashSet::new()),
            cpu_sampler: Mutex::new(cpu_sampler),
            idle_tray_cpu_percent: Mutex::new(None),
            foreground_monitor: ForegroundMonitor::new(),
            current_foreground: Mutex::new(None),
            benchmark_report: Mutex::new(BenchmarkReport::idle()),
            logs: Mutex::new(logs),
            _instance_lock: instance_lock,
        }
    }

    pub fn uptime_ms(&self) -> u64 {
        self.started_at.elapsed().as_millis() as u64
    }

    pub fn log(&self, level: &str, category: &str, message: impl Into<String>) {
        if let Ok(mut ring) = self.logs.lock() {
            ring.push(self.uptime_ms(), level, category, message);
        }
    }

    pub fn snapshot_logs(&self) -> Vec<DiagnosticEntry> {
        self.logs.lock().map(|r| r.snapshot()).unwrap_or_default()
    }

    pub fn snapshot_benchmark(&self) -> BenchmarkReport {
        self.benchmark_report
            .lock()
            .map(|r| r.clone())
            .unwrap_or_else(|_| BenchmarkReport::idle())
    }

    /// Samples host and owned WebView2 processes while tracking previously seen WebView2 PIDs
    /// so reparented or late-exiting child `msedgewebview2.exe` processes cannot cause false `0`s.
    pub fn sample_metrics_tracking_wv2(&self) -> (HostMetricsSample, WebView2MetricsSample) {
        let tracked: Vec<u32> = self
            .tracked_wv2_pids
            .lock()
            .map(|set| set.iter().copied().collect())
            .unwrap_or_default();

        let (host, wv2) = sample_host_and_owned_webview2(&tracked);

        if let Ok(mut set) = self.tracked_wv2_pids.lock() {
            if wv2.process_count == Some(0) {
                set.clear();
            } else {
                for &pid in &wv2.pids {
                    set.insert(pid);
                }
            }
        }

        (host, wv2)
    }

    /// Measures host CPU strictly during a quiet tray-only window (`dashboard_open == false`).
    /// Aborts immediately and returns `None` if the dashboard reopens, benchmark starts, or app exits.
    pub fn sample_tray_idle_cpu_window(
        &self,
        window: Duration,
        abort_on_benchmark: bool,
    ) -> Option<f64> {
        if self.dashboard_open.load(Ordering::SeqCst)
            || self.explicit_exit.load(Ordering::SeqCst)
            || (abort_on_benchmark && self.benchmark_running.load(Ordering::SeqCst))
        {
            return None;
        }

        let mut sampler = CpuUsageSampler::default();
        let _ = sampler.sample();

        let start = Instant::now();
        while start.elapsed() < window {
            if self.dashboard_open.load(Ordering::SeqCst)
                || self.explicit_exit.load(Ordering::SeqCst)
                || (!abort_on_benchmark && self.benchmark_cancel.load(Ordering::SeqCst))
                || (abort_on_benchmark && self.benchmark_running.load(Ordering::SeqCst))
            {
                return None;
            }
            std::thread::sleep(Duration::from_millis(100));
        }

        let measured = sampler.sample();
        if let Some(val) = measured {
            if let Ok(mut slot) = self.idle_tray_cpu_percent.lock() {
                *slot = Some(val);
            }
        }
        measured
    }

    pub fn collect_diagnostics(&self) -> ProcessDiagnostics {
        let (host, wv2) = self.sample_metrics_tracking_wv2();
        let live_cpu = self.cpu_sampler.lock().ok().and_then(|mut s| s.sample());
        let idle_tray_cpu = self.idle_tray_cpu_percent.lock().ok().and_then(|g| *g);

        let initial_tray_memory = self.initial_tray_memory.lock().ok().and_then(|g| *g);
        let last_closed_host_memory = self.last_closed_host_memory.lock().ok().and_then(|g| *g);
        let last_dashboard_creation_ms =
            self.last_dashboard_creation_ms.lock().ok().and_then(|g| *g);
        let last_overlay = self.last_overlay_result.lock().ok().and_then(|g| g.clone());
        let webview2_last_shutdown_ms = self.webview2_last_shutdown_ms.lock().ok().and_then(|g| *g);
        let current_foreground = self.current_foreground.lock().ok().and_then(|g| g.clone());
        let bench = self.snapshot_benchmark();

        let after_close_ws = bench
            .milestones
            .after_first_close_private_ws_bytes
            .or_else(|| last_closed_host_memory.and_then(|m| m.private_working_set_bytes));

        let shutdown_ms = bench
            .milestones
            .max_webview2_shutdown_ms
            .or(webview2_last_shutdown_ms);

        let effective_idle_cpu = idle_tray_cpu.or(bench.milestones.post_settle_idle_cpu_percent);

        let target_evaluations = evaluate_targets(&TargetInputs {
            initial_tray_private_ws_bytes: initial_tray_memory
                .and_then(|m| m.private_working_set_bytes),
            after_close_private_ws_bytes: after_close_ws,
            webview2_shutdown_ms: shutdown_ms,
            idle_tray_cpu_percent: effective_idle_cpu,
            growth_10_to_50_bytes: bench.milestones.growth_10_to_50_bytes,
            handle_delta_initial_to_end: bench.milestones.handle_delta_initial_to_end,
            handle_delta_10_to_50: bench.milestones.handle_delta_10_to_50,
            benchmark_completed_50: bench.state == BenchmarkState::Completed
                && bench.completed_cycles >= 50,
            overlay_first_paint_ms: last_overlay.as_ref().and_then(|o| o.first_paint_ms),
            installer_size_mb: None,
            launched_in_background: self.launched_in_background,
            benchmark_errors: Some(bench.milestones.error_count),
        });

        ProcessDiagnostics {
            app_version: APP_VERSION.to_string(),
            platform: platform_label().to_string(),
            is_preview_mock: false,
            launched_in_background: self.launched_in_background,
            uptime_ms: self.uptime_ms(),
            pid: host.pid,
            host_memory: host.memory,
            initial_tray_memory,
            last_closed_host_memory,
            cpu_usage_percent: live_cpu,
            idle_tray_cpu_percent: effective_idle_cpu,
            handle_count: host.handle_count,
            gdi_object_count: host.gdi_object_count,
            user_object_count: host.user_object_count,
            thread_count: host.thread_count,
            dashboard_open: self.dashboard_open.load(Ordering::SeqCst),
            dashboard_open_count: self.dashboard_open_count.load(Ordering::SeqCst),
            dashboard_close_count: self.dashboard_close_count.load(Ordering::SeqCst),
            last_dashboard_creation_ms,
            last_overlay_creation_ms: last_overlay.as_ref().map(|o| o.creation_ms),
            last_overlay_first_paint_ms: last_overlay.as_ref().and_then(|o| o.first_paint_ms),
            last_overlay_monitor_count: last_overlay.as_ref().map(|o| o.monitor_count),
            webview2_process_count: wv2.process_count,
            webview2_memory: wv2.memory,
            webview2_last_shutdown_ms: shutdown_ms,
            foreground_monitoring_enabled: self.foreground_monitor.is_running(),
            current_foreground,
            target_evaluations,
        }
    }

    pub fn build_clipboard_summary(&self) -> String {
        let diag = self.collect_diagnostics();
        let report = self.snapshot_benchmark();
        let logs = self.snapshot_logs();
        format_diagnostics_summary(&diag, &report, &logs)
    }

    pub fn prepare_shutdown(&self) {
        self.explicit_exit.store(true, Ordering::SeqCst);
        self.benchmark_cancel.store(true, Ordering::SeqCst);
        self.foreground_monitor.stop();
        self.log(
            "INFO",
            "lifecycle",
            "درخواست خروج کامل دریافت و منابع آزاد شدند.",
        );
    }
}
