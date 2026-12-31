use crate::time::{format_tehran_clock_fa, to_persian_digits, DayOfWeek, LocalTime};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

/// Delay before a loosening change takes effect.
pub const LOOSENING_DELAY_HOURS: i64 = 6;
pub const LOOSENING_DELAY_MS: i64 = LOOSENING_DELAY_HOURS * 3_600_000;

/// A strict plan may not have a shorter guard than this. Enforced on save (and raised on load).
pub const STRICT_MIN_GUARD_MINUTES: i32 = 30;

/// Daily lock hours get their own 30-minute guard before starting.
pub const LOCK_HOURS_GUARD_MINUTES: i32 = 30;

/// Single source of truth for Persian policy error and lock messages shared with Android.
pub struct PolicyMessages;

impl PolicyMessages {
    pub const PENDING_PLAN_EXISTS: &'static str =
        "برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن.";
    pub const TAMPER_LOCKED: &'static str = "ساعت دستگاه مشکوک است؛ تغییرات فعلاً قفل‌اند.";
    pub const SAME_START_END: &'static str = "شروع و پایان باید متفاوت باشند.";
    pub const SETTINGS_LOCKED: &'static str = "تنظیمات الان قفل‌اند.";
    pub const PLAN_LOCKED: &'static str = "این طرح الان قفل است.";
    pub const PLAN_DELETE_FORBIDDEN: &'static str = "حذف این طرح مجاز نیست.";
    pub const PLAN_CHANGED: &'static str = "طرح تغییر کرده است.";
    pub const PLAN_CHANGED_OR_DELETED: &'static str = "طرح تغییر کرده یا حذف شده است.";
    pub const SETTINGS_CHANGED: &'static str = "تنظیمات تغییر کرده‌اند.";
}

/// Wire format matches Android (`PHONE_LOCK` = Full-device focus, `APP_LOCK` = Selected apps).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PlanType {
    PhoneLock,
    AppLock,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PlanState {
    Off,
    Scheduled,
    Guard,
    Active,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FocusDisplay {
    Normal,
    Overlay,
    LockScreen,
    GoHome,
}

/// Outcome of a policy mutation: applied immediately, queued behind the 6h loosening delay, or both.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ChangeOutcome {
    Applied,
    Requested,
    Partial,
}

/// Single source of truth describing why an action/switch/plan is locked.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum LockReason {
    TamperLocked,
    TimerActive {
        until_epoch_ms: i64,
    },
    PlanActive {
        plan_name: Option<String>,
        until_epoch_ms: Option<i64>,
    },
    PlanGuard {
        plan_name: Option<String>,
        until_epoch_ms: Option<i64>,
    },
    LockHours,
    LockHoursGuard,
    PendingRequest,
}

impl LockReason {
    pub fn describe(&self) -> String {
        match self {
            LockReason::TamperLocked => PolicyMessages::TAMPER_LOCKED.to_string(),
            LockReason::TimerActive { until_epoch_ms } => format!(
                "تایمر یک‌باره تا ساعت {} فعال است.",
                format_tehran_clock_fa(*until_epoch_ms)
            ),
            LockReason::PlanActive { until_epoch_ms, .. } => match until_epoch_ms {
                Some(until) => format!(
                    "طرح در حال اجراست و تا ساعت {} قفل است.",
                    format_tehran_clock_fa(*until)
                ),
                None => "طرح در حال اجراست و فعلاً قفل است.".to_string(),
            },
            LockReason::PlanGuard { until_epoch_ms, .. } => match until_epoch_ms {
                Some(until) => format!(
                    "طرح در گارد است و تا پایان اجرا در ساعت {} قفل است.",
                    format_tehran_clock_fa(*until)
                ),
                None => "طرح در گارد است و فعلاً قفل است.".to_string(),
            },
            LockReason::LockHours => {
                "اکنون در ساعت‌های قفل هستی؛ تغییر تا پایان این بازه قفل است.".to_string()
            }
            LockReason::LockHoursGuard => {
                "در گارد پیش از ساعت‌های قفل هستی؛ تغییر فعلاً قفل است.".to_string()
            }
            LockReason::PendingRequest => PolicyMessages::PENDING_PLAN_EXISTS.to_string(),
        }
    }
}

fn default_true() -> bool {
    true
}

/// Normalizes and validates a user-provided domain name for offline website blocking
/// (e.g. `"https://www.YouTube.com/watch?v=1"` -> `Some("youtube.com")`).
pub fn normalize_domain(raw: &str) -> Option<String> {
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.is_empty() || trimmed.len() > 253 {
        return None;
    }
    let without_scheme = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(&trimmed);
    let host_part = without_scheme
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("")
        .trim_end_matches('.');
    let host = host_part.strip_prefix("www.").unwrap_or(host_part);

    if host.is_empty()
        || !host.contains('.')
        || host == "localhost"
        || host.starts_with('.')
        || host.contains("..")
    {
        return None;
    }

    let valid_labels = host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .chars()
                .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-')
    });
    if !valid_labels {
        return None;
    }

    // Reject pure numeric IPv4 literals so local loopback / router IPs are never blocked.
    if host
        .split('.')
        .all(|seg| seg.chars().all(|c| c.is_ascii_digit()))
    {
        return None;
    }

    Some(host.to_string())
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Plan {
    pub id: String,
    pub name: String,
    #[serde(rename = "type")]
    pub plan_type: PlanType,
    #[serde(default = "default_true")]
    pub enabled: bool,
    pub start_time: LocalTime,
    pub end_time: LocalTime,
    pub days: BTreeSet<DayOfWeek>,
    #[serde(default = "default_true")]
    pub strict: bool,
    pub guard_minutes: i32,
    #[serde(default)]
    pub packages: BTreeSet<String>,
    #[serde(default)]
    pub blocked_domains: BTreeSet<String>,
    #[serde(default = "default_true")]
    pub mute_messages: bool,
}

impl Plan {
    /// Structural validity (used on load as well, so it contains no strict-guard product rules).
    pub fn validate(&self) -> Result<(), String> {
        if self.id.trim().is_empty() || self.name.trim().is_empty() {
            return Err("نام طرح را بنویس.".to_string());
        }
        if self.days.is_empty() {
            return Err("حداقل یک روز انتخاب کن.".to_string());
        }
        if !(0..=120).contains(&self.guard_minutes) {
            return Err("گارد باید بین ۰ و ۱۲۰ دقیقه باشد.".to_string());
        }
        if self.start_time == self.end_time {
            return Err(PolicyMessages::SAME_START_END.to_string());
        }
        let app_match = (self.plan_type == PlanType::AppLock) == !self.packages.is_empty();
        let valid_pkgs = self
            .packages
            .iter()
            .all(|p| !p.trim().is_empty() && !p.chars().any(char::is_whitespace));
        if !app_match || !valid_pkgs {
            return Err("برنامه‌های طرح را بررسی کن.".to_string());
        }
        let valid_domains = self
            .blocked_domains
            .iter()
            .all(|d| normalize_domain(d).as_deref() == Some(d.as_str()));
        if !valid_domains {
            return Err("دامنه وب‌سایت‌های مسدودشده نامعتبر است (مثلاً youtube.com).".to_string());
        }
        Ok(())
    }

    /// Product rules applied when saving a plan.
    pub fn require_savable(&self) -> Result<(), String> {
        self.validate()?;
        if self.strict && self.guard_minutes < STRICT_MIN_GUARD_MINUTES {
            return Err(format!(
                "طرح سخت‌گیر باید گاردی دست‌کم {} دقیقه‌ای داشته باشد.",
                to_persian_digits(&STRICT_MIN_GUARD_MINUTES.to_string())
            ));
        }
        Ok(())
    }

    /// Used when loading older data: raise strict guard instead of rejecting and losing the plan.
    pub fn with_minimum_guard(mut self) -> Self {
        if self.strict && self.guard_minutes < STRICT_MIN_GUARD_MINUTES {
            self.guard_minutes = STRICT_MIN_GUARD_MINUTES;
        }
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProtectionSettings {
    #[serde(default)]
    pub master_enabled: bool,
    #[serde(default = "default_lock_start")]
    pub lock_hours_start: LocalTime,
    #[serde(default = "default_lock_end")]
    pub lock_hours_end: LocalTime,
    #[serde(default)]
    pub reject_calls: bool,
    #[serde(default)]
    pub mute_messages: bool,
    #[serde(default)]
    pub allow_repeated_calls: bool,
}

fn default_lock_start() -> LocalTime {
    LocalTime::from_hm_unchecked(23, 0)
}

fn default_lock_end() -> LocalTime {
    LocalTime::from_hm_unchecked(5, 0)
}

impl Default for ProtectionSettings {
    fn default() -> Self {
        Self {
            master_enabled: false,
            lock_hours_start: default_lock_start(),
            lock_hours_end: default_lock_end(),
            reject_calls: false,
            mute_messages: false,
            allow_repeated_calls: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanOccurrence {
    pub plan: Plan,
    pub guard_start_epoch_ms: i64,
    pub start_epoch_ms: i64,
    pub end_epoch_ms: i64,
}
