use crate::bridge::BrowserBridgeServer;
use crate::enforcer::EnforcementEngine;
use crate::scheduler::BoundaryScheduler;
use hyperfocus_core::{
    evaluate_targets, format_diagnostics_summary, BenchmarkReport, BenchmarkState, ChangeOutcome,
    DiagnosticEntry, DiagnosticRingBuffer, EnforcementStatus, FocusAnalytics,
    FocusAnalyticsSummary, ForegroundAppInfo, MemoryMeasurement, OverlayExperimentResult, Plan,
    PolicyCoordinator, PolicyEnvelope, ProcessDiagnostics, ProtectionSettings, ProtectionSnapshot,
    TargetInputs, APP_VERSION,
};
use hyperfocus_storage::{PersistedRuntime, PolicyStorage, UiPreferences};
use hyperfocus_win32::{
    current_clock_reading, platform_label, sample_host_and_owned_webview2, set_autostart_enabled,
    wall_time_ms, CpuUsageSampler, ForegroundMonitor, HostMetricsSample, SingleInstanceLock,
    WebView2MetricsSample,
};
use serde::Serialize;
use std::collections::{BTreeMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopPolicyOverview {
    pub app_version: String,
    pub is_preview_mock: bool,
    pub plans: Vec<Plan>,
    pub settings: ProtectionSettings,
    pub snapshot: ProtectionSnapshot,
    pub plan_edit_lock_reasons: BTreeMap<String, String>,
    pub timer_duration_ms: i64,
    pub clock_offset_ms: i64,
    pub load_problem: Option<String>,
    pub fail_open_problem: Option<String>,
    pub storage_dir_label: String,
    pub ui: UiPreferences,
    pub enforcement: EnforcementStatus,
    pub analytics: FocusAnalyticsSummary,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PolicyMutationResult {
    pub outcome: ChangeOutcome,
    pub message_fa: String,
    pub state: DesktopPolicyOverview,
}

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
    pub id_counter: AtomicU64,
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
    pub storage: PolicyStorage,
    pub policy: Mutex<PolicyCoordinator>,
    pub ui_prefs: Mutex<UiPreferences>,
    pub analytics: Mutex<FocusAnalytics>,
    pub scheduler: Arc<BoundaryScheduler>,
    pub enforcer: Arc<EnforcementEngine>,
    pub bridge: Arc<BrowserBridgeServer>,
    pub _instance_lock: Option<SingleInstanceLock>,
}

impl AppState {
    pub fn new(launched_in_background: bool, instance_lock: Option<SingleInstanceLock>) -> Self {
        let mut cpu_sampler = CpuUsageSampler::default();
        let _ = cpu_sampler.sample();

        let (initial_host, _) = sample_host_and_owned_webview2(&[]);
        let initial_tray_memory = if launched_in_background {
            Some(initial_host.memory)
        } else {
            None
        };

        let storage = PolicyStorage::open_default();
        let repo_state = storage.load_policy();
        let persisted_rt = storage.load_runtime();
        let analytics = storage.load_analytics();
        let ui_prefs = persisted_rt.ui.clone().normalized();
        let mut coordinator =
            PolicyCoordinator::new(repo_state.clone(), persisted_rt.to_clock_and_timer());

        let mut logs = DiagnosticRingBuffer::new();
        for old_entry in storage.load_diagnostics() {
            logs.push(
                old_entry.uptime_ms,
                &old_entry.level,
                &old_entry.category,
                old_entry.message,
            );
        }

        logs.push(
            0,
            "INFO",
            "lifecycle",
            if launched_in_background {
                "راه‌اندازی نسخه ۱.۰.۰ در حالت پس‌زمینه (--background) بدون ساخت WebView2 انجام شد."
            } else {
                "راه‌اندازی نسخه ۱.۰.۰ در حالت عادی انجام شد."
            },
        );

        if let Some(problem) = &repo_state.load_problem {
            logs.push(0, "WARN", "storage", problem.clone());
        }

        // Perform initial reconciliation on startup (recovers timer / applies due pending requests).
        let startup_rec = coordinator.reconcile(current_clock_reading());
        if startup_rec.policy_dirty {
            let _ = storage.save_policy(
                &coordinator.repo.plans,
                &coordinator.repo.settings,
                &coordinator.repo.pending,
                false,
            );
        }
        if startup_rec.runtime_dirty {
            let _ = storage.save_runtime(&PersistedRuntime {
                clock_state: coordinator.runtime.clock_state,
                timer: coordinator.runtime.timer,
                ui: ui_prefs.clone(),
            });
        }
        if let Some(detail) = startup_rec.newly_suspect_detail {
            logs.push(
                0,
                "WARN",
                "clock",
                format!("ناهماهنگی ساعت شناسایی شد: {detail}"),
            );
        }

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
            id_counter: AtomicU64::new(1),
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
            storage,
            policy: Mutex::new(coordinator),
            ui_prefs: Mutex::new(ui_prefs),
            analytics: Mutex::new(analytics),
            scheduler: BoundaryScheduler::new(),
            enforcer: EnforcementEngine::new(),
            bridge: BrowserBridgeServer::new(),
            _instance_lock: instance_lock,
        }
    }

    pub fn uptime_ms(&self) -> u64 {
        self.started_at.elapsed().as_millis() as u64
    }

    pub fn next_id(&self, prefix: &str) -> String {
        let seq = self.id_counter.fetch_add(1, Ordering::Relaxed);
        let wall = current_clock_reading().wall_ms.max(0);
        format!("{prefix}-{wall}-{seq}")
    }

    pub fn log(&self, level: &str, category: &str, message: impl Into<String>) {
        if let Ok(mut ring) = self.logs.lock() {
            ring.push(self.uptime_ms(), level, category, message);
        }
    }

    pub fn persist_diagnostics(&self) {
        let entries = self.snapshot_logs();
        let _ = self.storage.save_diagnostics(&entries);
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

    pub fn current_enforcement_status(&self) -> EnforcementStatus {
        self.enforcer
            .status_with_bridge(self.bridge.is_running(), self.bridge.is_extension_connected())
    }

    pub fn record_completed_focus_session(&self, duration_minutes: u32) {
        let now = wall_time_ms();
        let snapshot = if let Ok(mut guard) = self.analytics.lock() {
            guard.record_completed_session(now, duration_minutes);
            Some(guard.clone())
        } else {
            None
        };
        if let Some(a) = snapshot {
            let _ = self.storage.save_analytics(&a);
        }
    }

    pub fn record_blocked_attempt_analytics(&self) {
        let now = wall_time_ms();
        let snapshot = if let Ok(mut guard) = self.analytics.lock() {
            guard.record_blocked_attempt(now);
            Some(guard.clone())
        } else {
            None
        };
        if let Some(a) = snapshot {
            let _ = self.storage.save_analytics(&a);
        }
    }

    fn build_policy_overview(
        &self,
        coord: &PolicyCoordinator,
        snapshot: ProtectionSnapshot,
    ) -> DesktopPolicyOverview {
        let mut lock_reasons = BTreeMap::new();
        for plan in &coord.repo.plans {
            if let Some(reason) = snapshot.plan_edit_lock_reason(&plan.id, Some(&plan.name)) {
                lock_reasons.insert(plan.id.clone(), reason.describe());
            }
        }
        let ui = self.ui_prefs.lock().map(|u| u.clone()).unwrap_or_default();
        let clock_offset_ms = coord
            .runtime
            .clock_state
            .effective_offset(current_clock_reading().elapsed_ms, -1);
        let analytics = self
            .analytics
            .lock()
            .map(|a| a.summarize(wall_time_ms()))
            .unwrap_or_default();

        DesktopPolicyOverview {
            app_version: APP_VERSION.to_string(),
            is_preview_mock: false,
            plans: coord.repo.plans.clone(),
            settings: coord.repo.settings.clone(),
            snapshot,
            plan_edit_lock_reasons: lock_reasons,
            timer_duration_ms: coord.runtime.timer.map(|t| t.duration).unwrap_or(0),
            clock_offset_ms,
            load_problem: coord.repo.load_problem.clone(),
            fail_open_problem: coord.fail_open_problem(),
            storage_dir_label: self.storage.sanitized_dir_label(),
            ui,
            enforcement: self.current_enforcement_status(),
            analytics,
        }
    }

    fn persist_runtime_from(&self, coord: &PolicyCoordinator) {
        let ui = self.ui_prefs.lock().map(|u| u.clone()).unwrap_or_default();
        let _ = self.storage.save_runtime(&PersistedRuntime {
            clock_state: coord.runtime.clock_state,
            timer: coord.runtime.timer,
            ui,
        });
    }

    pub fn collect_policy_overview(&self) -> DesktopPolicyOverview {
        let clock = current_clock_reading();
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let (snap, runtime_dirty, newly_suspect) = coord.evaluate_snapshot(clock, false);
        if runtime_dirty {
            self.persist_runtime_from(&coord);
        }
        if let Some(detail) = newly_suspect {
            self.log(
                "WARN",
                "clock",
                format!("ناهماهنگی ساعت شناسایی شد: {detail}"),
            );
        }
        self.build_policy_overview(&coord, snap)
    }

    pub fn reconcile_policy(&self, reason: &str) -> DesktopPolicyOverview {
        let clock = current_clock_reading();
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let prev_plans = coord.repo.plans.clone();
        let rec = coord.reconcile(clock);
        if rec.policy_dirty {
            let plans_changed = coord.repo.plans != prev_plans;
            if let Err(err) = self.storage.save_policy(
                &coord.repo.plans,
                &coord.repo.settings,
                &coord.repo.pending,
                plans_changed,
            ) {
                self.log("ERROR", "storage", err);
            }
        }
        if rec.runtime_dirty {
            self.persist_runtime_from(&coord);
        }
        if !rec.pending_result.applied.is_empty() || !rec.pending_result.dropped.is_empty() {
            self.log(
                "INFO",
                "pending",
                format!(
                    "درخواست‌های در انتظار ({reason}): {} اعمال شد، {} منقضی/رد شد.",
                    rec.pending_result.applied.len(),
                    rec.pending_result.dropped.len()
                ),
            );
            self.persist_diagnostics();
        }
        if let Some(detail) = rec.newly_suspect_detail {
            self.log(
                "WARN",
                "clock",
                format!("ناهماهنگی ساعت شناسایی شد: {detail}"),
            );
            self.persist_diagnostics();
        }
        self.build_policy_overview(&coord, rec.snapshot)
    }

    pub fn save_plan(
        &self,
        mut plan: Plan,
        original: Option<Plan>,
    ) -> Result<PolicyMutationResult, String> {
        if plan.id.trim().is_empty() {
            plan.id = self.next_id("plan");
        }
        let clock = current_clock_reading();
        let pending_id = self.next_id("req");
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let prev_plans = coord.repo.plans.clone();
        let (outcome, rec) = coord.save_plan(plan.clone(), original.as_ref(), clock, pending_id)?;
        let plans_changed = coord.repo.plans != prev_plans;
        self.storage.save_policy(
            &coord.repo.plans,
            &coord.repo.settings,
            &coord.repo.pending,
            plans_changed,
        )?;
        self.persist_runtime_from(&coord);
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        let msg = match outcome {
            ChangeOutcome::Applied => format!("طرح «{}» با موفقیت ذخیره شد.", plan.name),
            ChangeOutcome::Requested => format!(
                "درخواست کاهش سخت‌گیری برای «{}» ثبت شد و پس از ۶ ساعت در پنجره آزاد اعمال می‌شود.",
                plan.name
            ),
            ChangeOutcome::Partial => format!(
                "بخش سخت‌گیرانه طرح «{}» اعمال شد و بخش کاهش در صف ۶ ساعته قرار گرفت.",
                plan.name
            ),
        };
        self.log("INFO", "policy", &msg);
        self.persist_diagnostics();
        Ok(PolicyMutationResult {
            outcome,
            message_fa: msg,
            state: overview,
        })
    }

    pub fn delete_plan(&self, plan: Plan) -> Result<PolicyMutationResult, String> {
        let clock = current_clock_reading();
        let pending_id = self.next_id("req");
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let prev_plans = coord.repo.plans.clone();
        let (outcome, rec) = coord.delete_plan(&plan, clock, pending_id)?;
        let plans_changed = coord.repo.plans != prev_plans;
        self.storage.save_policy(
            &coord.repo.plans,
            &coord.repo.settings,
            &coord.repo.pending,
            plans_changed,
        )?;
        self.persist_runtime_from(&coord);
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        let msg = match outcome {
            ChangeOutcome::Applied => format!("طرح «{}» حذف شد.", plan.name),
            ChangeOutcome::Requested | ChangeOutcome::Partial => format!(
                "درخواست حذف طرح سخت‌گیر «{}» ثبت شد و پس از ۶ ساعت اعمال می‌شود.",
                plan.name
            ),
        };
        self.log("INFO", "policy", &msg);
        self.persist_diagnostics();
        Ok(PolicyMutationResult {
            outcome,
            message_fa: msg,
            state: overview,
        })
    }

    pub fn update_settings(
        &self,
        next: ProtectionSettings,
        previous: ProtectionSettings,
    ) -> Result<PolicyMutationResult, String> {
        let clock = current_clock_reading();
        let pending_id = self.next_id("req");
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let (outcome, rec) = coord.update_settings(next, &previous, clock, pending_id)?;
        self.storage.save_policy(
            &coord.repo.plans,
            &coord.repo.settings,
            &coord.repo.pending,
            false,
        )?;
        self.persist_runtime_from(&coord);
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        let msg = match outcome {
            ChangeOutcome::Applied => "تنظیمات محافظت ذخیره شد.".to_string(),
            ChangeOutcome::Requested => {
                "درخواست کاهش سخت‌گیری تنظیمات ثبت شد و پس از ۶ ساعت اعمال می‌شود.".to_string()
            }
            ChangeOutcome::Partial => {
                "بخش سخت‌گیرانه تنظیمات فوراً اعمال شد و بخش کاهش در صف ۶ ساعته قرار گرفت."
                    .to_string()
            }
        };
        self.log("INFO", "settings", &msg);
        self.persist_diagnostics();
        Ok(PolicyMutationResult {
            outcome,
            message_fa: msg,
            state: overview,
        })
    }

    pub fn cancel_pending_change(&self, id: &str) -> Result<PolicyMutationResult, String> {
        let clock = current_clock_reading();
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let (removed, rec) = coord.cancel_pending(id, clock);
        if removed {
            self.storage.save_policy(
                &coord.repo.plans,
                &coord.repo.settings,
                &coord.repo.pending,
                false,
            )?;
            self.persist_runtime_from(&coord);
        }
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        let msg = if removed {
            "درخواست کاهش سخت‌گیری لغو شد."
        } else {
            "درخواست موردنظر یافت نشد یا قبلاً اعمال شده است."
        }
        .to_string();
        if removed {
            self.log("INFO", "pending", &msg);
            self.persist_diagnostics();
        }
        Ok(PolicyMutationResult {
            outcome: ChangeOutcome::Applied,
            message_fa: msg,
            state: overview,
        })
    }

    pub fn start_one_shot_timer(&self, minutes: u32) -> Result<PolicyMutationResult, String> {
        let clock = current_clock_reading();
        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let rec = coord.start_timer(minutes, clock)?;
        self.persist_runtime_from(&coord);
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        let msg = format!("تایمر تمرکز یک‌باره به مدت {minutes} دقیقه آغاز شد.");
        self.log("INFO", "timer", &msg);
        self.persist_diagnostics();
        Ok(PolicyMutationResult {
            outcome: ChangeOutcome::Applied,
            message_fa: msg,
            state: overview,
        })
    }

    pub fn set_ui_preferences(
        &self,
        theme_mode: String,
        reduced_motion: bool,
    ) -> Result<DesktopPolicyOverview, String> {
        let bridge_enabled = self
            .ui_prefs
            .lock()
            .map(|u| u.browser_bridge_enabled)
            .unwrap_or(true);
        let normalized = UiPreferences {
            theme_mode,
            reduced_motion,
            browser_bridge_enabled: bridge_enabled,
        }
        .normalized();
        if let Ok(mut guard) = self.ui_prefs.lock() {
            *guard = normalized;
        }
        let coord = self.policy.lock().expect("policy lock poisoned");
        self.persist_runtime_from(&coord);
        drop(coord);
        Ok(self.collect_policy_overview())
    }

    pub fn set_autostart(&self, enabled: bool) -> Result<DesktopPolicyOverview, String> {
        if !enabled && self.enforcer.is_autostart_disable_locked() {
            return Err(
                "در زمان فعال بودن قفل سخت‌گیر، گارد یا تایمر، غیرفعال کردن اجرای خودکار مجاز نیست."
                    .to_string(),
            );
        }
        let applied = set_autostart_enabled(enabled)?;
        self.log(
            "INFO",
            "autostart",
            if applied {
                "اجرای خودکار هنگام ورود به ویندوز (میانبر Startup بدون رجیستری) فعال شد."
            } else {
                "اجرای خودکار هنگام ورود به ویندوز غیرفعال شد."
            },
        );
        self.persist_diagnostics();
        Ok(self.collect_policy_overview())
    }

    pub fn set_browser_bridge(&self, enabled: bool) -> Result<DesktopPolicyOverview, String> {
        if !enabled && self.enforcer.is_tray_exit_locked() {
            return Err(
                "در زمان جلسه سخت‌گیر یا تایمر فعال، خاموش کردن پل افزونه مرورگر مجاز نیست."
                    .to_string(),
            );
        }
        if enabled {
            self.bridge.start()?;
        } else {
            self.bridge.stop();
        }
        if let Ok(mut guard) = self.ui_prefs.lock() {
            guard.browser_bridge_enabled = enabled;
        }
        let coord = self.policy.lock().expect("policy lock poisoned");
        self.persist_runtime_from(&coord);
        drop(coord);
        self.log(
            "INFO",
            "bridge",
            if enabled {
                "پل محلی افزونه مرورگر (127.0.0.1:47921) فعال شد."
            } else {
                "پل محلی افزونه مرورگر خاموش شد."
            },
        );
        self.persist_diagnostics();
        Ok(self.collect_policy_overview())
    }

    pub fn export_policy_bundle_bytes(&self) -> Result<Vec<u8>, String> {
        let coord = self.policy.lock().expect("policy lock poisoned");
        PolicyEnvelope::encode(
            &coord.repo.plans,
            &coord.repo.settings,
            &coord.repo.pending,
        )
    }

    /// Imports a CRC32-verified policy bundle (from Android or another Windows PC).
    /// Blocked during active lock/guard/timer/tamper, and routes every plan through
    /// `PolicyCoordinator::save_plan` so strict rules can never be bypassed by a crafted file.
    pub fn import_policy_bundle_bytes(
        &self,
        bytes: &[u8],
    ) -> Result<(usize, DesktopPolicyOverview), String> {
        let doc = PolicyEnvelope::decode(bytes)?;
        let clock = current_clock_reading();

        let mut coord = self.policy.lock().expect("policy lock poisoned");
        let (snap, _, _) = coord.evaluate_snapshot(clock, false);
        if snap.lock_window_active || snap.tamper_locked {
            return Err(
                "در زمان فعال بودن قفل، گارد یا ناهماهنگی ساعت، وارد کردن فایل طرح‌ها مجاز نیست."
                    .to_string(),
            );
        }

        let mut imported_count = 0usize;
        for incoming in doc.plans {
            let existing = coord
                .repo
                .plans
                .iter()
                .find(|p| p.id == incoming.id)
                .cloned();
            let pending_id = self.next_id("imp");
            if coord
                .save_plan(incoming, existing.as_ref(), clock, pending_id)
                .is_ok()
            {
                imported_count += 1;
            }
        }

        self.storage.save_policy(
            &coord.repo.plans,
            &coord.repo.settings,
            &coord.repo.pending,
            imported_count > 0,
        )?;
        self.persist_runtime_from(&coord);
        let rec = coord.reconcile(clock);
        let overview = self.build_policy_overview(&coord, rec.snapshot);
        drop(coord);

        self.scheduler.notify();
        self.log(
            "INFO",
            "sync",
            format!("بسته طرح‌های تأییدشده (CRC32) وارد شد ({imported_count} طرح پردازش شد)."),
        );
        self.persist_diagnostics();
        Ok((imported_count, overview))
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
        if self.explicit_exit.swap(true, Ordering::SeqCst) {
            return;
        }
        self.benchmark_cancel.store(true, Ordering::SeqCst);
        self.scheduler.stop();
        self.bridge.stop();
        self.enforcer.stop_all();
        self.foreground_monitor.stop();
        if let Ok(a) = self.analytics.lock() {
            let _ = self.storage.save_analytics(&a);
        }
        self.log(
            "INFO",
            "lifecycle",
            "درخواست خروج کامل دریافت و منابع آزاد شدند.",
        );
        self.persist_diagnostics();
    }
}
