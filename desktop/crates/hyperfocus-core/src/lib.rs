#![forbid(unsafe_code)]

pub mod analytics;
pub mod clock;
pub mod coordinator;
pub mod crc32;
pub mod diagnostics;
pub mod enforcement;
pub mod envelope;
pub mod pending;
pub mod plan;
pub mod plan_engine;
pub mod time;
pub mod timer;
pub mod weekly_coverage;

pub use analytics::{
    DailyFocusBucket, FocusAnalytics, FocusAnalyticsSummary, MAX_ANALYTICS_DAYS,
};
pub use clock::{
    evaluate_clock, ClockEvaluation, ClockState, ClockVerdict, CHECKPOINT_INTERVAL_MS,
    CLOCK_TOLERANCE_MS, RECOVERY_STABLE_MS,
};
pub use coordinator::{
    ClockReading, PolicyCoordinator, PolicyRepoState, ReconcileOutcome, RuntimeClockAndTimer,
    WAKE_MARGIN_MS,
};
pub use crc32::crc32_ieee;
pub use diagnostics::*;
pub use enforcement::{
    is_protected_windows_executable, AppCandidateSource, DesktopAppCandidate, EnforcementMode,
    EnforcementStatus,
};
pub use envelope::{DecodedPolicyDocument, PolicyEnvelope, POLICY_ENVELOPE_SCHEMA_VERSION};
pub use pending::{PendingApplyResult, PendingChange};
pub use plan::{
    normalize_domain, ChangeOutcome, FocusDisplay, LockReason, Plan, PlanOccurrence, PlanState,
    PlanType, PolicyMessages, ProtectionSettings, LOCK_HOURS_GUARD_MINUTES, LOOSENING_DELAY_HOURS,
    LOOSENING_DELAY_MS, STRICT_MIN_GUARD_MINUTES,
};
pub use plan_engine::{Loosening, PlanEngine, ProtectionSnapshot, SettingsSplit};
pub use time::{
    format_tehran_clock_fa, tehran_date_from_epoch_ms, to_persian_digits, CivilDate, DayOfWeek,
    LocalTime, DAY_MINUTES, DAY_MS, TEHRAN_UTC_OFFSET_MINUTES, TEHRAN_UTC_OFFSET_MS, WEEK_MINUTES,
};
pub use timer::{DelayClock, DelayDeadline, OneShotTimer};
pub use weekly_coverage::{MinuteInterval, WeeklyCoverage, WeeklyIntervalSet};
