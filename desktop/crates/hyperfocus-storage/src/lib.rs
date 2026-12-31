#![forbid(unsafe_code)]

use hyperfocus_core::{
    sanitize_diagnostic_text, to_persian_digits, ClockState, DiagnosticEntry, FocusAnalytics,
    OneShotTimer, PendingChange, Plan, PolicyEnvelope, PolicyRepoState, ProtectionSettings,
    RuntimeClockAndTimer, MAX_DIAGNOSTIC_LOG_ENTRIES,
};
use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::Duration;

pub const POLICY_STATE_FILE: &str = "policy_state.json";
pub const POLICY_BACKUP_FILE: &str = "policy_state.backup.json";
pub const RUNTIME_STATE_FILE: &str = "runtime_state.json";
pub const DIAGNOSTIC_RING_FILE: &str = "diag_ring.json";
pub const FOCUS_STATS_FILE: &str = "focus_stats.json";

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UiPreferences {
    pub theme_mode: String,
    pub reduced_motion: bool,
    #[serde(default = "default_true")]
    pub browser_bridge_enabled: bool,
}

impl Default for UiPreferences {
    fn default() -> Self {
        Self {
            theme_mode: "dark".to_string(),
            reduced_motion: false,
            browser_bridge_enabled: true,
        }
    }
}

impl UiPreferences {
    pub fn normalized(mut self) -> Self {
        if self.theme_mode != "light" && self.theme_mode != "dark" {
            self.theme_mode = "dark".to_string();
        }
        self
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PersistedRuntime {
    pub clock_state: ClockState,
    pub timer: Option<OneShotTimer>,
    #[serde(default)]
    pub ui: UiPreferences,
}

impl PersistedRuntime {
    pub fn to_clock_and_timer(&self) -> RuntimeClockAndTimer {
        RuntimeClockAndTimer {
            clock_state: self.clock_state,
            timer: self.timer,
        }
    }
}

/// Resolves the per-user offline storage directory without administrator rights or registry writes.
pub fn default_storage_dir() -> PathBuf {
    #[cfg(windows)]
    {
        if let Ok(local) = std::env::var("LOCALAPPDATA") {
            if !local.trim().is_empty() {
                return PathBuf::from(local).join("HyperFocus");
            }
        }
        if let Ok(roaming) = std::env::var("APPDATA") {
            if !roaming.trim().is_empty() {
                return PathBuf::from(roaming).join("HyperFocus");
            }
        }
    }
    #[cfg(not(windows))]
    {
        if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
            if !xdg.trim().is_empty() {
                return PathBuf::from(xdg).join("hyperfocus");
            }
        }
        if let Ok(home) = std::env::var("HOME") {
            if !home.trim().is_empty() {
                return PathBuf::from(home)
                    .join(".local")
                    .join("share")
                    .join("hyperfocus");
            }
        }
    }
    std::env::temp_dir().join("hyperfocus-data")
}

/// Writes `bytes` to a sibling temp file, flushes OS buffers (`FlushFileBuffers` / `fsync`),
/// and atomically replaces `target`. Retries briefly on transient Windows AV sharing locks.
pub fn atomic_write_bytes(target: &Path, bytes: &[u8]) -> Result<(), String> {
    let parent = target
        .parent()
        .ok_or_else(|| "مسیر ذخیره‌سازی نامعتبر است.".to_string())?;
    fs::create_dir_all(parent)
        .map_err(|e| sanitize_diagnostic_text(&format!("ایجاد پوشه داده ناموفق بود: {e}")))?;

    let file_name = target
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("state.json");
    let tmp_path = parent.join(format!("{file_name}.tmp.{}", std::process::id()));

    {
        let mut f = File::create(&tmp_path)
            .map_err(|e| sanitize_diagnostic_text(&format!("ایجاد فایل موقت ناموفق بود: {e}")))?;
        f.write_all(bytes)
            .map_err(|e| sanitize_diagnostic_text(&format!("نوشتن فایل موقت ناموفق بود: {e}")))?;
        f.sync_all()
            .map_err(|e| sanitize_diagnostic_text(&format!("همگام‌سازی دیسک ناموفق بود: {e}")))?;
    }

    let mut last_err = None;
    for attempt in 0..4 {
        match fs::rename(&tmp_path, target) {
            Ok(()) => return Ok(()),
            Err(e) => {
                last_err = Some(e);
                if attempt < 3 {
                    std::thread::sleep(Duration::from_millis(25));
                }
            }
        }
    }

    let _ = fs::remove_file(&tmp_path);
    let err_msg = last_err
        .map(|e| e.to_string())
        .unwrap_or_else(|| "خطای ناشناخته".to_string());
    Err(sanitize_diagnostic_text(&format!(
        "جایگزینی اتمیک فایل داده ناموفق بود: {err_msg}"
    )))
}

/// Single authoritative per-user storage engine mirroring Android's `PlanRepository` AtomicFile
/// + CRC32 + verified backup architecture.
#[derive(Debug, Clone)]
pub struct PolicyStorage {
    dir: PathBuf,
}

impl PolicyStorage {
    pub fn new(dir: PathBuf) -> Self {
        Self { dir }
    }

    pub fn open_default() -> Self {
        Self::new(default_storage_dir())
    }

    pub fn storage_dir(&self) -> &Path {
        &self.dir
    }

    /// Privacy-safe label (no Windows username exposed).
    pub fn sanitized_dir_label(&self) -> String {
        sanitize_diagnostic_text(&self.dir.to_string_lossy())
    }

    fn policy_path(&self) -> PathBuf {
        self.dir.join(POLICY_STATE_FILE)
    }

    fn backup_path(&self) -> PathBuf {
        self.dir.join(POLICY_BACKUP_FILE)
    }

    fn runtime_path(&self) -> PathBuf {
        self.dir.join(RUNTIME_STATE_FILE)
    }

    fn diag_path(&self) -> PathBuf {
        self.dir.join(DIAGNOSTIC_RING_FILE)
    }

    fn analytics_path(&self) -> PathBuf {
        self.dir.join(FOCUS_STATS_FILE)
    }

    /// Never panics. Restores automatically from verified CRC32 backup if primary is corrupt.
    pub fn load_policy(&self) -> PolicyRepoState {
        let primary = self.policy_path();
        let backup = self.backup_path();

        if !primary.exists() && !backup.exists() {
            return PolicyRepoState::default();
        }

        let mut plan_problems: Vec<String> = Vec::new();
        let mut minor_problems: Vec<String> = Vec::new();

        if primary.exists() {
            match fs::read(&primary)
                .map_err(|_| "خواندن فایل اصلی طرح‌ها ناموفق بود.".to_string())
                .and_then(|bytes| PolicyEnvelope::decode(&bytes))
            {
                Ok(doc) => {
                    if doc.skipped_plans > 0 {
                        plan_problems.push(format!(
                            "{} طرح خوانده نشد.",
                            to_persian_digits(&doc.skipped_plans.to_string())
                        ));
                    }
                    minor_problems.extend(doc.minor_problems);
                    return Self::build_repo_state(
                        doc.plans,
                        doc.settings,
                        doc.pending,
                        plan_problems,
                        minor_problems,
                    );
                }
                Err(err) => {
                    plan_problems.push(err);
                }
            }
        }

        if backup.exists() {
            match fs::read(&backup)
                .map_err(|_| "خواندن نسخهٔ پشتیبان ناموفق بود.".to_string())
                .and_then(|bytes| PolicyEnvelope::decode(&bytes))
            {
                Ok(doc) => {
                    minor_problems
                        .push("داده از نسخهٔ پشتیبان تأییدشده (CRC32) برگردانده شد.".to_string());
                    if doc.skipped_plans > 0 {
                        plan_problems.push(format!(
                            "{} طرح خوانده نشد.",
                            to_persian_digits(&doc.skipped_plans.to_string())
                        ));
                    }
                    minor_problems.extend(doc.minor_problems);
                    return Self::build_repo_state(
                        doc.plans,
                        doc.settings,
                        doc.pending,
                        plan_problems,
                        minor_problems,
                    );
                }
                Err(_) => {
                    plan_problems.push("نسخهٔ پشتیبان نیز خراب است.".to_string());
                }
            }
        }

        Self::build_repo_state(
            Vec::new(),
            ProtectionSettings::default(),
            Vec::new(),
            plan_problems,
            minor_problems,
        )
    }

    fn build_repo_state(
        plans: Vec<Plan>,
        settings: ProtectionSettings,
        pending: Vec<PendingChange>,
        plan_problems: Vec<String>,
        minor_problems: Vec<String>,
    ) -> PolicyRepoState {
        let plans_problem = if plan_problems.is_empty() {
            None
        } else {
            Some(plan_problems.join(" "))
        };
        let mut all = plan_problems;
        all.extend(minor_problems);
        let load_problem = if all.is_empty() {
            None
        } else {
            Some(all.join(" "))
        };
        PolicyRepoState {
            plans,
            settings,
            pending,
            load_problem,
            plans_problem,
        }
    }

    /// Single atomic write path: verifies CRC32 round-trip before touching disk, snapshots previous
    /// valid file into `policy_state.backup.json` when plans change, then atomically replaces primary.
    pub fn save_policy(
        &self,
        plans: &[Plan],
        settings: &ProtectionSettings,
        pending: &[PendingChange],
        plans_changed: bool,
    ) -> Result<(), String> {
        let encoded = PolicyEnvelope::encode(plans, settings, pending)?;
        let verified = PolicyEnvelope::decode(&encoded)?;
        if verified.skipped_plans != 0 || verified.plans != plans {
            return Err("تأیید بستهٔ CRC32 پیش از ذخیره ناموفق بود.".to_string());
        }

        let primary = self.policy_path();
        let backup = self.backup_path();
        if plans_changed && primary.exists() {
            if let Ok(prev_bytes) = fs::read(&primary) {
                if PolicyEnvelope::decode(&prev_bytes).is_ok() {
                    let _ = atomic_write_bytes(&backup, &prev_bytes);
                }
            }
        }

        atomic_write_bytes(&primary, &encoded)
    }

    pub fn load_runtime(&self) -> PersistedRuntime {
        let path = self.runtime_path();
        if !path.exists() {
            return PersistedRuntime::default();
        }
        fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<PersistedRuntime>(&bytes).ok())
            .map(|mut rt| {
                rt.ui = rt.ui.normalized();
                rt
            })
            .unwrap_or_default()
    }

    pub fn save_runtime(&self, runtime: &PersistedRuntime) -> Result<(), String> {
        let bytes = serde_json::to_vec(runtime)
            .map_err(|e| format!("سریال‌سازی وضعیت زمان‌اجرا ناموفق بود: {e}"))?;
        atomic_write_bytes(&self.runtime_path(), &bytes)
    }

    pub fn load_diagnostics(&self) -> Vec<DiagnosticEntry> {
        let path = self.diag_path();
        if !path.exists() {
            return Vec::new();
        }
        let mut entries = fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Vec<DiagnosticEntry>>(&bytes).ok())
            .unwrap_or_default();
        if entries.len() > MAX_DIAGNOSTIC_LOG_ENTRIES {
            let drain_count = entries.len() - MAX_DIAGNOSTIC_LOG_ENTRIES;
            entries.drain(0..drain_count);
        }
        entries
    }

    pub fn save_diagnostics(&self, entries: &[DiagnosticEntry]) -> Result<(), String> {
        let bounded = if entries.len() > MAX_DIAGNOSTIC_LOG_ENTRIES {
            &entries[entries.len() - MAX_DIAGNOSTIC_LOG_ENTRIES..]
        } else {
            entries
        };
        let bytes = serde_json::to_vec(bounded)
            .map_err(|e| format!("سریال‌سازی لاگ تشخیصی ناموفق بود: {e}"))?;
        atomic_write_bytes(&self.diag_path(), &bytes)
    }

    pub fn load_analytics(&self) -> FocusAnalytics {
        let path = self.analytics_path();
        if !path.exists() {
            return FocusAnalytics::default();
        }
        fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<FocusAnalytics>(&bytes).ok())
            .unwrap_or_default()
    }

    pub fn save_analytics(&self, analytics: &FocusAnalytics) -> Result<(), String> {
        let bytes = serde_json::to_vec(analytics)
            .map_err(|e| format!("سریال‌سازی آمار تمرکز ناموفق بود: {e}"))?;
        atomic_write_bytes(&self.analytics_path(), &bytes)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use hyperfocus_core::{DayOfWeek, LocalTime, PlanType};
    use std::collections::BTreeSet;
    use std::sync::atomic::{AtomicU64, Ordering};

    fn unique_temp_dir(label: &str) -> PathBuf {
        static SEQ: AtomicU64 = AtomicU64::new(1);
        let id = SEQ.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!(
            "hyperfocus_storage_test_{label}_{}_{}",
            std::process::id(),
            id
        ))
    }

    fn sample_plan(id: &str, name: &str) -> Plan {
        Plan {
            id: id.to_string(),
            name: name.to_string(),
            plan_type: PlanType::PhoneLock,
            enabled: true,
            start_time: LocalTime::from_hm_unchecked(23, 0),
            end_time: LocalTime::from_hm_unchecked(5, 0),
            days: BTreeSet::from([DayOfWeek::Saturday, DayOfWeek::Sunday]),
            strict: true,
            guard_minutes: 30,
            packages: BTreeSet::new(),
            blocked_domains: BTreeSet::new(),
            mute_messages: true,
        }
    }

    #[test]
    fn atomic_storage_detects_crc32_corruption_and_restores_backup() {
        let dir = unique_temp_dir("crc_backup");
        let storage = PolicyStorage::new(dir.clone());

        let plan1 = sample_plan("p1", "طرح اول");
        let plan2 = sample_plan("p2", "طرح دوم");
        let settings = ProtectionSettings {
            master_enabled: true,
            ..Default::default()
        };

        storage
            .save_policy(std::slice::from_ref(&plan1), &settings, &[], true)
            .expect("save plan1");
        storage
            .save_policy(std::slice::from_ref(&plan2), &settings, &[], true)
            .expect("save plan2 (backs up plan1)");

        // Tamper with primary payload so CRC32 fails.
        let primary = dir.join(POLICY_STATE_FILE);
        let raw = fs::read_to_string(&primary).expect("read primary");
        let tampered = raw.replace("طرح دوم", "طرح خراب");
        assert_ne!(raw, tampered);
        fs::write(&primary, tampered).expect("write tampered");

        let recovered = storage.load_policy();
        assert_eq!(recovered.plans, vec![plan1]);
        let lp = recovered.load_problem.expect("expected CRC32 diagnostic");
        assert!(lp.contains("CRC32"), "unexpected load_problem: {lp}");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn runtime_and_bounded_diagnostics_persist_cleanly() {
        let dir = unique_temp_dir("runtime_diag");
        let storage = PolicyStorage::new(dir.clone());

        let rt = PersistedRuntime {
            clock_state: ClockState {
                last_wall_ms: 1_797_100_000_000,
                last_elapsed_ms: 50_000,
                checkpoint_boot: 3,
                suspect: false,
                suspect_elapsed_ms: 0,
                offset_ms: 0,
                hold_until_ms: 0,
            },
            timer: Some(OneShotTimer::start(1_797_100_000_000, 50_000, 3, 900_000)),
            ui: UiPreferences {
                theme_mode: "light".to_string(),
                reduced_motion: true,
                browser_bridge_enabled: false,
            },
        };
        storage.save_runtime(&rt).expect("save runtime");
        let loaded_rt = storage.load_runtime();
        assert_eq!(loaded_rt, rt);

        let entries: Vec<DiagnosticEntry> = (1..=70)
            .map(|i| DiagnosticEntry {
                uptime_ms: i * 1000,
                level: "INFO".to_string(),
                category: "test".to_string(),
                message: format!("event-{i}"),
            })
            .collect();
        storage.save_diagnostics(&entries).expect("save diag");
        let loaded_diag = storage.load_diagnostics();
        assert_eq!(loaded_diag.len(), MAX_DIAGNOSTIC_LOG_ENTRIES);
        assert_eq!(loaded_diag.first().unwrap().message, "event-21");
        assert_eq!(loaded_diag.last().unwrap().message, "event-70");

        let _ = fs::remove_dir_all(&dir);
    }
}
