use crate::plan::{Plan, ProtectionSettings};
use crate::plan_engine::PlanEngine;
use serde::{Deserialize, Serialize};

pub const CLOCK_TOLERANCE_MS: i64 = 5 * 60_000;
pub const CHECKPOINT_INTERVAL_MS: i64 = 60_000;
pub const RECOVERY_STABLE_MS: i64 = 60 * 60_000;

/// Immutable point-in-time snapshot of clock tamper state and active schedule hold offset.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClockState {
    pub last_wall_ms: i64,
    pub last_elapsed_ms: i64,
    pub checkpoint_boot: i64,
    pub suspect: bool,
    pub suspect_elapsed_ms: i64,
    pub offset_ms: i64,
    pub hold_until_ms: i64,
}

impl Default for ClockState {
    fn default() -> Self {
        Self {
            last_wall_ms: 0,
            last_elapsed_ms: 0,
            checkpoint_boot: -1,
            suspect: false,
            suspect_elapsed_ms: 0,
            offset_ms: 0,
            hold_until_ms: 0,
        }
    }
}

impl ClockState {
    pub fn effective_offset(&self, elapsed_ms: i64, boot_count: i64) -> i64 {
        let boot_ok = if self.checkpoint_boot < 0 || boot_count < 0 {
            elapsed_ms >= self.last_elapsed_ms
        } else {
            self.checkpoint_boot == boot_count
        };
        if elapsed_ms < self.hold_until_ms && boot_ok {
            self.offset_ms
        } else {
            0
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClockVerdict {
    pub suspect: bool,
    pub offset_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClockEvaluation {
    pub verdict: ClockVerdict,
    pub next_state: ClockState,
    pub should_persist: bool,
    pub newly_suspect: bool,
    pub detail: Option<String>,
}

/// Pure clock consistency check ported verbatim from Android `GuardStore.evaluateClock()`.
#[allow(clippy::too_many_arguments)]
pub fn evaluate_clock(
    prev: &ClockState,
    now_wall_ms: i64,
    now_elapsed_ms: i64,
    boot_count: i64,
    network_delta_ms: Option<i64>,
    plans: &[Plan],
    settings: &ProtectionSettings,
    persist_checkpoint: bool,
) -> ClockEvaluation {
    let network_drift = network_delta_ms
        .map(|d| d.abs() > CLOCK_TOLERANCE_MS)
        .unwrap_or(false);

    let same_boot_likely = now_elapsed_ms >= prev.last_elapsed_ms
        && (boot_count < 0 || prev.checkpoint_boot < 0 || prev.checkpoint_boot == boot_count);
    let expected_wall = prev
        .last_wall_ms
        .saturating_add(now_elapsed_ms.saturating_sub(prev.last_elapsed_ms));

    let same_boot_rollback = prev.last_wall_ms != 0
        && same_boot_likely
        && now_wall_ms.saturating_add(CLOCK_TOLERANCE_MS) < expected_wall;
    let same_boot_forward_jump = prev.last_wall_ms != 0
        && same_boot_likely
        && now_wall_ms.saturating_sub(CLOCK_TOLERANCE_MS) > expected_wall;
    let cross_boot_rollback = prev.last_wall_ms != 0
        && !same_boot_likely
        && now_wall_ms.saturating_add(CLOCK_TOLERANCE_MS) < prev.last_wall_ms;

    let suspicious =
        same_boot_rollback || same_boot_forward_jump || cross_boot_rollback || network_drift;
    let existing = prev.suspect;
    let recovered = existing
        && !suspicious
        && same_boot_likely
        && now_elapsed_ms.saturating_sub(prev.suspect_elapsed_ms) >= RECOVERY_STABLE_MS;
    let result_suspect = suspicious || (existing && !recovered);

    let should_persist = suspicious
        || recovered
        || (existing && !same_boot_likely)
        || (persist_checkpoint
            && (prev.last_wall_ms == 0
                || !same_boot_likely
                || now_elapsed_ms.saturating_sub(prev.last_elapsed_ms) >= CHECKPOINT_INTERVAL_MS));

    if !should_persist {
        return ClockEvaluation {
            verdict: ClockVerdict {
                suspect: result_suspect,
                offset_ms: prev.effective_offset(now_elapsed_ms, boot_count),
            },
            next_state: *prev,
            should_persist: false,
            newly_suspect: false,
            detail: None,
        };
    }

    let mut next_offset = prev.offset_ms;
    let mut next_hold_until = prev.hold_until_ms;
    let mut next_suspect_elapsed = prev.suspect_elapsed_ms;

    if suspicious || (existing && !same_boot_likely) {
        let previous = if prev.last_wall_ms == 0 {
            0
        } else if same_boot_likely {
            expected_wall.saturating_add(prev.effective_offset(now_elapsed_ms, boot_count))
        } else {
            prev.last_wall_ms
        };
        if previous > 0 {
            let eval = PlanEngine::evaluate(plans, settings, previous, 0, false, &[]);
            let until = eval
                .occurrences
                .iter()
                .filter(|o| o.guard_start_epoch_ms <= previous)
                .map(|o| o.end_epoch_ms)
                .max();
            let hold = until.unwrap_or(previous).saturating_sub(previous);
            next_offset = if hold > 0 {
                previous.saturating_sub(now_wall_ms)
            } else {
                0
            };
            next_hold_until = now_elapsed_ms.saturating_add(hold.max(0));
        } else {
            next_offset = 0;
            next_hold_until = now_elapsed_ms;
        }
        next_suspect_elapsed = now_elapsed_ms;
    } else if now_elapsed_ms >= prev.hold_until_ms {
        next_offset = 0;
    }

    let next_state = ClockState {
        last_wall_ms: now_wall_ms,
        last_elapsed_ms: now_elapsed_ms,
        checkpoint_boot: boot_count,
        suspect: result_suspect,
        suspect_elapsed_ms: next_suspect_elapsed,
        offset_ms: next_offset,
        hold_until_ms: next_hold_until,
    };

    let newly_suspect = suspicious && !existing;
    let detail = if newly_suspect {
        Some(format!(
            "rollback={same_boot_rollback} forward={same_boot_forward_jump} crossBootRollback={cross_boot_rollback} netDrift={network_drift}"
        ))
    } else {
        None
    };

    ClockEvaluation {
        verdict: ClockVerdict {
            suspect: next_state.suspect,
            offset_ms: next_state.effective_offset(now_elapsed_ms, boot_count),
        },
        next_state,
        should_persist: true,
        newly_suspect,
        detail,
    }
}
