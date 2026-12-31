use crate::bridge::BROWSER_BRIDGE_PORT;
use crate::lifecycle::close_dashboard_if_open;
use crate::state::AppState;
use hyperfocus_core::{
    is_protected_windows_executable, EnforcementMode, EnforcementStatus, ProtectionSnapshot,
};
use hyperfocus_win32::{
    current_foreground_window, is_autostart_enabled, minimize_all_visible_windows_for_exes,
    minimize_window_by_raw, EnforcementHook, EnforcementOverlayConfig,
    EnforcementOverlayController, ForegroundWindowEvent, SystemEventListener, SystemWakeEvent,
};
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager};

/// Coordinates live strict desktop enforcement:
/// - Persistent multi-monitor Win32 focus overlay (NO close button / Esc / Alt+F4 in strict mode)
/// - Event-driven `SetWinEventHook` + initial visible-window sweep minimizing blocked apps
/// - Native `WM_TIMECHANGE` & `WM_POWERBROADCAST` wakeup for instant clock/resume reconciliation
/// - Read-only local browser bridge sync + local focus session analytics tracking
pub struct EnforcementEngine {
    overlay: EnforcementOverlayController,
    hook: EnforcementHook,
    sys_events: SystemEventListener,
    current_snapshot: Mutex<Option<ProtectionSnapshot>>,
    active_mode: Mutex<EnforcementMode>,
    enforced_apps: Mutex<Vec<String>>,
    active_domains: Mutex<Vec<String>>,
    active_session_started_at: Mutex<Option<Instant>>,
    blocked_attempts: AtomicU64,
    last_blocked_app: Mutex<Option<String>>,
    last_log_by_exe: Mutex<HashMap<String, Instant>>,
}

impl EnforcementEngine {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            overlay: EnforcementOverlayController::new(),
            hook: EnforcementHook::new(),
            sys_events: SystemEventListener::new(),
            current_snapshot: Mutex::new(None),
            active_mode: Mutex::new(EnforcementMode::None),
            enforced_apps: Mutex::new(Vec::new()),
            active_domains: Mutex::new(Vec::new()),
            active_session_started_at: Mutex::new(None),
            blocked_attempts: AtomicU64::new(0),
            last_blocked_app: Mutex::new(None),
            last_log_by_exe: Mutex::new(HashMap::new()),
        })
    }

    pub fn start_listeners(self: &Arc<Self>, app: AppHandle) {
        let engine_fg = Arc::clone(self);
        let app_fg = app.clone();
        if let Err(err) = self.hook.start(Arc::new(move |ev| {
            engine_fg.handle_foreground_event(&app_fg, ev);
        })) {
            app.state::<AppState>().log(
                "WARN",
                "enforcement",
                format!("شروع هوک اجرا ناموفق بود: {err}"),
            );
        }

        let app_sys = app.clone();
        if let Err(err) = self.sys_events.start(Arc::new(move |ev| {
            let st = app_sys.state::<AppState>();
            match ev {
                SystemWakeEvent::TimeChanged => {
                    st.log(
                        "WARN",
                        "clock",
                        "رویداد WM_TIMECHANGE دریافت شد؛ بررسی فوری یکپارچگی ساعت و زمان‌بندی.",
                    );
                    st.scheduler.notify();
                }
                SystemWakeEvent::PowerResumed => {
                    st.log(
                        "INFO",
                        "power",
                        "بیدار شدن سیستم (WM_POWERBROADCAST)؛ بازهمگام‌سازی فوری طرح‌ها و تایمر.",
                    );
                    st.scheduler.notify();
                }
                SystemWakeEvent::PowerSuspended => {
                    st.log("INFO", "power", "ورود سیستم به حالت Sleep/Suspend ثبت شد.");
                }
            }
        })) {
            app.state::<AppState>().log(
                "WARN",
                "system",
                format!("شروع شنودگر رویداد سیستم ناموفق بود: {err}"),
            );
        }
    }

    pub fn stop_all(&self) {
        self.hook.stop();
        self.sys_events.stop();
        self.overlay.hide();
    }

    pub fn status_with_bridge(
        &self,
        bridge_enabled: bool,
        bridge_connected: bool,
    ) -> EnforcementStatus {
        let snap = self.current_snapshot.lock().ok().and_then(|g| g.clone());
        let mode = self
            .active_mode
            .lock()
            .map(|g| *g)
            .unwrap_or(EnforcementMode::None);
        let enforced_apps = self
            .enforced_apps
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default();
        let active_blocked_domains = self
            .active_domains
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default();
        let last_blocked_app = self.last_blocked_app.lock().ok().and_then(|g| g.clone());
        let strict_lock_active = snap.as_ref().is_some_and(|s| s.strict_phone_lock_active);
        let tray_exit_locked = snap
            .as_ref()
            .is_some_and(|s| s.strict_focus_active || s.timer_active);
        let auto_start_locked = snap
            .as_ref()
            .is_some_and(|s| s.strict_focus_active || s.timer_active || s.guard_active);

        EnforcementStatus {
            active_mode: mode,
            strict_lock_active,
            overlay_visible: self.overlay.is_visible(),
            enforcement_hook_active: self.hook.is_running(),
            system_events_listening: self.sys_events.is_running(),
            enforced_apps,
            active_blocked_domains,
            blocked_attempts_count: self.blocked_attempts.load(Ordering::Relaxed),
            last_blocked_app,
            tray_exit_locked,
            auto_start_enabled: is_autostart_enabled(),
            auto_start_locked,
            browser_bridge_enabled: bridge_enabled,
            browser_bridge_port: BROWSER_BRIDGE_PORT,
            browser_bridge_connected: bridge_connected,
        }
    }

    pub fn is_tray_exit_locked(&self) -> bool {
        self.current_snapshot
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|s| s.strict_focus_active || s.timer_active))
            .unwrap_or(false)
    }

    pub fn is_autostart_disable_locked(&self) -> bool {
        self.current_snapshot
            .lock()
            .ok()
            .and_then(|g| {
                g.as_ref()
                    .map(|s| s.strict_focus_active || s.timer_active || s.guard_active)
            })
            .unwrap_or(false)
    }

    pub fn is_strict_full_lock_active(&self) -> bool {
        self.current_snapshot
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|s| s.strict_phone_lock_active))
            .unwrap_or(false)
    }

    /// Synchronizes live Win32 enforcement and loopback browser bridge with `ProtectionSnapshot`.
    pub fn sync_with_snapshot(&self, app: &AppHandle, snapshot: &ProtectionSnapshot) {
        let mut apps: Vec<String> = snapshot
            .blocked_packages
            .iter()
            .map(|s| s.to_ascii_lowercase())
            .collect();
        apps.sort();
        apps.dedup();

        let mut domains: Vec<String> = snapshot.blocked_domains.iter().cloned().collect();
        domains.sort();
        domains.dedup();

        let prev_mode = self
            .active_mode
            .lock()
            .map(|g| *g)
            .unwrap_or(EnforcementMode::None);
        let prev_apps = self
            .enforced_apps
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default();

        let next_mode = if snapshot.strict_phone_lock_active {
            EnforcementMode::StrictFocus
        } else if snapshot.phone_lock_active {
            EnforcementMode::NormalFocus
        } else if !apps.is_empty() || !domains.is_empty() {
            EnforcementMode::AppBlock
        } else {
            EnforcementMode::None
        };

        if let Ok(mut slot) = self.current_snapshot.lock() {
            *slot = Some(snapshot.clone());
        }
        if let Ok(mut slot) = self.enforced_apps.lock() {
            *slot = apps.clone();
        }
        if let Ok(mut slot) = self.active_domains.lock() {
            *slot = domains.clone();
        }
        if let Ok(mut slot) = self.active_mode.lock() {
            *slot = next_mode;
        }

        // Update local read-only browser extension bridge immediately.
        let st = app.state::<AppState>();
        let tray_locked = snapshot.strict_focus_active || snapshot.timer_active;
        st.bridge.update_state(
            next_mode,
            snapshot.strict_phone_lock_active,
            domains,
            snapshot.release(None),
            tray_locked,
        );

        // Track focus session start/completion for local privacy-preserving analytics.
        if prev_mode == EnforcementMode::None && next_mode != EnforcementMode::None {
            if let Ok(mut started) = self.active_session_started_at.lock() {
                *started = Some(Instant::now());
            }
        } else if prev_mode != EnforcementMode::None && next_mode == EnforcementMode::None {
            let elapsed_mins = self
                .active_session_started_at
                .lock()
                .ok()
                .and_then(|mut s| s.take())
                .map(|started| ((started.elapsed().as_secs() + 30) / 60).max(1) as u32);
            if let Some(mins) = elapsed_mins {
                st.record_completed_focus_session(mins);
            }
        }

        match next_mode {
            EnforcementMode::StrictFocus => {
                // Destroy dashboard WebView2 if open so it does not compete with strict overlay.
                let _ = close_dashboard_if_open(app);

                if let Some(fg) = current_foreground_window() {
                    if !fg.inaccessible
                        && !fg.exe_lower.is_empty()
                        && !is_protected_windows_executable(&fg.exe_lower)
                    {
                        minimize_window_by_raw(fg.hwnd_raw);
                    }
                }

                let (title_fa, subtitle_fa) = if snapshot.timer_active {
                    (
                        "تایمر تمرکز سخت‌گیر فعال است".to_string(),
                        "خروج با Esc و Alt+F4 غیرفعال است. تا پایان شمارش معکوس روی هدف بمانید."
                            .to_string(),
                    )
                } else {
                    let plan_name = snapshot
                        .active_plans
                        .first()
                        .map(|p| p.name.as_str())
                        .unwrap_or("تمرکز سخت‌گیر");
                    (
                        format!("طرح سخت‌گیر «{plan_name}» فعال است"),
                        "خروج با Esc و Alt+F4 غیرفعال است. قفل صفحه پس از پایان بازه خودکار باز می‌شود."
                            .to_string(),
                    )
                };

                self.overlay.show_or_update(EnforcementOverlayConfig {
                    strict: true,
                    app_block_name: None,
                    title_fa,
                    subtitle_fa,
                    release_epoch_ms: snapshot.release(None),
                });

                if prev_mode != EnforcementMode::StrictFocus {
                    st.log(
                        "INFO",
                        "enforcement",
                        "قفل تمام‌صفحه سخت‌گیر (بدون Esc/Alt+F4) روی تمام مانیتورها فعال شد.",
                    );
                }
            }
            EnforcementMode::NormalFocus => {
                let plan_name = snapshot
                    .active_plans
                    .first()
                    .map(|p| p.name.as_str())
                    .unwrap_or("تمرکز");
                self.overlay.show_or_update(EnforcementOverlayConfig {
                    strict: false,
                    app_block_name: None,
                    title_fa: format!("طرح تمرکز «{plan_name}» فعال است"),
                    subtitle_fa:
                        "حالت عادی فعال است؛ برای تمرکز بدون راه فرار، حالت سخت‌گیر طرح را فعال کنید."
                            .to_string(),
                    release_epoch_ms: snapshot.release(None),
                });
            }
            EnforcementMode::AppBlock => {
                if prev_mode == EnforcementMode::StrictFocus
                    || prev_mode == EnforcementMode::NormalFocus
                {
                    self.overlay.hide();
                }
                // Sweep ALL visible restricted app windows immediately when AppBlock starts or expands.
                if !apps.is_empty() && (prev_mode != EnforcementMode::AppBlock || apps != prev_apps)
                {
                    let minimized = minimize_all_visible_windows_for_exes(&apps);
                    if minimized > 0 {
                        st.log(
                            "INFO",
                            "enforcement",
                            format!(
                                "{minimized} پنجره باز از برنامه‌های مسدودشده به‌صورت فوری کوچک شد."
                            ),
                        );
                    }
                }
                // Immediately enforce if the user is already sitting inside a blocked app.
                if let Some(fg) = current_foreground_window() {
                    self.handle_foreground_event(app, fg);
                }
            }
            EnforcementMode::None => {
                if self.overlay.is_visible() {
                    self.overlay.hide();
                }
                if prev_mode != EnforcementMode::None {
                    st.log(
                        "INFO",
                        "enforcement",
                        "بازه تمرکز پایان یافت و صفحه قفل به‌صورت خودکار بسته شد.",
                    );
                }
            }
        }
    }

    fn handle_foreground_event(&self, app: &AppHandle, ev: ForegroundWindowEvent) {
        let Some(snapshot) = self.current_snapshot.lock().ok().and_then(|g| g.clone()) else {
            return;
        };

        // Case 1: Strict full-device focus (strict PHONE_LOCK or OneShotTimer).
        if snapshot.strict_phone_lock_active {
            if !ev.inaccessible
                && !ev.exe_lower.is_empty()
                && !is_protected_windows_executable(&ev.exe_lower)
            {
                minimize_window_by_raw(ev.hwnd_raw);
                self.record_block(app, &ev.exe_lower);
            }
            if self.overlay.is_visible() {
                self.overlay.reassert_topmost();
            } else {
                self.sync_with_snapshot(app, &snapshot);
            }
            return;
        }

        // Case 2: App-specific restriction (APP_LOCK).
        if ev.inaccessible
            || ev.exe_lower.is_empty()
            || is_protected_windows_executable(&ev.exe_lower)
        {
            return;
        }

        let matched = snapshot.blocked_packages.iter().find(|pkg| {
            let p_lower = pkg.to_ascii_lowercase();
            p_lower == ev.exe_lower
                || format!("{p_lower}.exe") == ev.exe_lower
                || ev.exe_lower.strip_suffix(".exe") == Some(p_lower.as_str())
        });

        let Some(matched_pkg) = matched else {
            return;
        };

        // Immediately minimize the distracting window so it cannot be interacted with.
        minimize_window_by_raw(ev.hwnd_raw);
        self.record_block(app, &ev.exe_lower);

        let is_strict = snapshot
            .active_plans
            .iter()
            .any(|p| p.strict && p.packages.contains(matched_pkg));
        let release = snapshot.release(Some(matched_pkg));

        self.overlay.show_or_update(EnforcementOverlayConfig {
            strict: is_strict,
            app_block_name: Some(ev.exe_lower.clone()),
            title_fa: format!("برنامه {} مسدود است", ev.exe_lower),
            subtitle_fa:
                "پنجره این برنامه به‌صورت خودکار کوچک شد. در صورت بازگشت مجدد دوباره مسدود می‌شود."
                    .to_string(),
            release_epoch_ms: release,
        });
    }

    fn record_block(&self, app: &AppHandle, exe_lower: &str) {
        self.blocked_attempts.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut slot) = self.last_blocked_app.lock() {
            *slot = Some(exe_lower.to_string());
        }
        let st = app.state::<AppState>();
        st.record_blocked_attempt_analytics();
        let should_log = self
            .last_log_by_exe
            .lock()
            .map(|mut map| {
                let now = Instant::now();
                let allow = map
                    .get(exe_lower)
                    .is_none_or(|prev| now.duration_since(*prev) >= Duration::from_secs(3));
                if allow {
                    map.insert(exe_lower.to_string(), now);
                }
                allow
            })
            .unwrap_or(false);

        if should_log {
            st.log(
                "INFO",
                "enforcement",
                format!("دسترسی به {exe_lower} مسدود و پنجره کوچک شد."),
            );
        }
    }
}
