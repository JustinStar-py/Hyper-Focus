use crate::clock::{evaluate_clock, ClockState, CLOCK_TOLERANCE_MS};
use crate::pending::{PendingApplyResult, PendingChange};
use crate::plan::{ChangeOutcome, Plan, PolicyMessages, ProtectionSettings, LOOSENING_DELAY_MS};
use crate::plan_engine::{Loosening, PlanEngine, ProtectionSnapshot};
use crate::timer::{DelayClock, DelayDeadline, OneShotTimer};
use serde::{Deserialize, Serialize};

/// Extra margin after a monotonic deadline so the boundary timer never fires a hair early.
pub const WAKE_MARGIN_MS: i64 = 1_000;

/// Injected clock reading for deterministic pure-Rust domain execution and testing.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClockReading {
    pub wall_ms: i64,
    pub elapsed_ms: i64,
    pub boot_id: i64,
    pub network_delta_ms: Option<i64>,
}

/// Authoritative in-memory repository state (immutable snapshot values).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PolicyRepoState {
    pub plans: Vec<Plan>,
    pub settings: ProtectionSettings,
    pub pending: Vec<PendingChange>,
    pub load_problem: Option<String>,
    pub plans_problem: Option<String>,
}

/// Persistent runtime state (clock tamper checkpoint + active one-shot timer).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeClockAndTimer {
    pub clock_state: ClockState,
    pub timer: Option<OneShotTimer>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReconcileOutcome {
    pub snapshot: ProtectionSnapshot,
    pub pending_result: PendingApplyResult,
    pub policy_dirty: bool,
    pub runtime_dirty: bool,
    pub newly_suspect_detail: Option<String>,
}

/// Pure, side-effect-free policy coordinator mirroring Android `PolicyCoordinator` + `PlanRepository`
/// + `GuardStore` timer/clock semantics.
#[derive(Debug, Clone, Default)]
pub struct PolicyCoordinator {
    pub repo: PolicyRepoState,
    pub runtime: RuntimeClockAndTimer,
}

impl PolicyCoordinator {
    pub fn new(repo: PolicyRepoState, runtime: RuntimeClockAndTimer) -> Self {
        Self { repo, runtime }
    }

    pub fn fail_open_problem(&self) -> Option<String> {
        if self.repo.plans.is_empty() {
            self.repo.plans_problem.clone()
        } else {
            None
        }
    }

    /// Evaluates current snapshot without mutating policy data; updates in-memory clock/timer
    /// checkpoints and returns `(snapshot, runtime_dirty, newly_suspect_detail)`.
    pub fn evaluate_snapshot(
        &mut self,
        clock: ClockReading,
        persist_clock: bool,
    ) -> (ProtectionSnapshot, bool, Option<String>) {
        let eval = evaluate_clock(
            &self.runtime.clock_state,
            clock.wall_ms,
            clock.elapsed_ms,
            clock.boot_id,
            clock.network_delta_ms,
            &self.repo.plans,
            &self.repo.settings,
            persist_clock,
        );
        let mut runtime_dirty = false;
        if eval.should_persist {
            self.runtime.clock_state = eval.next_state;
            runtime_dirty = true;
        }
        let suspect = eval.verdict.suspect;
        let offset = eval.verdict.offset_ms;
        let effective_now = clock.wall_ms.saturating_add(offset);

        let (remaining, timer_dirty) = self.resolve_timer_remaining(clock, persist_clock);
        if timer_dirty {
            runtime_dirty = true;
        }

        let mut snap = PlanEngine::evaluate(
            &self.repo.plans,
            &self.repo.settings,
            effective_now,
            remaining,
            suspect,
            &self.repo.pending,
        );

        // Shift next_boundary back to wall clock time if schedule hold offset is active.
        if offset != 0 {
            snap.next_boundary_epoch_ms = snap
                .next_boundary_epoch_ms
                .map(|b| b.saturating_sub(offset));
        }

        let dclock = DelayClock {
            wall_ms: clock.wall_ms,
            elapsed_ms: clock.elapsed_ms,
            boot: clock.boot_id,
            suspect,
        };
        if let Some(wake) = Self::pending_wake(&self.repo.pending, dclock) {
            snap.next_boundary_epoch_ms = match snap.next_boundary_epoch_ms {
                Some(b) if b <= wake => Some(b),
                _ => Some(wake),
            };
        }
        snap.fail_open_problem = self.fail_open_problem();

        let newly_suspect_detail = if eval.newly_suspect {
            eval.detail
        } else {
            None
        };
        (snap, runtime_dirty, newly_suspect_detail)
    }

    fn resolve_timer_remaining(&mut self, clock: ClockReading, persist: bool) -> (i64, bool) {
        let Some(timer) = self.runtime.timer else {
            return (0, false);
        };
        let cs = self.runtime.clock_state;
        let jump = cs.last_wall_ms > 0
            && clock.wall_ms.saturating_sub(cs.last_wall_ms)
                > timer.saved_remaining.saturating_add(CLOCK_TOLERANCE_MS)
            && clock.elapsed_ms < timer.saved_remaining;
        let remaining = timer.remaining(
            clock.wall_ms,
            clock.elapsed_ms,
            clock.boot_id,
            cs.suspect || jump,
        );
        if !persist {
            return (remaining, false);
        }
        if remaining == 0 {
            self.runtime.timer = None;
            return (0, true);
        }
        let needs_checkpoint = !timer.same_boot(clock.boot_id, clock.elapsed_ms)
            || timer.saved_remaining.saturating_sub(remaining) >= 15_000
            || clock
                .wall_ms
                .saturating_add(remaining)
                .saturating_sub(timer.wall_end)
                .abs()
                > 1_000;
        if needs_checkpoint {
            let new_end_sec = (clock.wall_ms.saturating_add(remaining).saturating_add(999)) / 1000;
            self.runtime.timer = Some(OneShotTimer {
                wall_end: new_end_sec * 1000,
                elapsed_end: clock.elapsed_ms.saturating_add(remaining),
                checkpoint: clock.elapsed_ms,
                boot: clock.boot_id,
                saved_remaining: remaining,
                duration: timer.duration,
            });
            return (remaining, true);
        }
        (remaining, false)
    }

    fn pending_wake(pending: &[PendingChange], clock: DelayClock) -> Option<i64> {
        let mut wake: Option<i64> = None;
        for c in pending {
            let d = c.deadline();
            if d.is_due(clock) {
                continue;
            }
            if !d.same_boot(clock) && clock.suspect {
                continue;
            }
            let left = d.remaining_ms(clock);
            if left > 0 {
                let candidate = clock
                    .wall_ms
                    .saturating_add(left)
                    .saturating_add(WAKE_MARGIN_MS);
                wake = Some(match wake {
                    Some(cur) => cur.min(candidate),
                    None => candidate,
                });
            }
        }
        wake
    }

    fn has_pending_plan(&self, id: &str) -> bool {
        self.repo.pending.iter().any(|p| p.plan_id() == Some(id))
    }

    pub fn save_plan(
        &mut self,
        plan: Plan,
        original: Option<&Plan>,
        clock: ClockReading,
        new_pending_id: String,
    ) -> Result<(ChangeOutcome, ReconcileOutcome), String> {
        plan.require_savable()?;
        let current = self.repo.plans.iter().find(|p| p.id == plan.id).cloned();
        if current.as_ref() != original {
            return Err(PolicyMessages::PLAN_CHANGED.to_string());
        }
        if self.has_pending_plan(&plan.id) {
            return Err(PolicyMessages::PENDING_PLAN_EXISTS.to_string());
        }

        let (s, _, _) = self.evaluate_snapshot(clock, true);
        if let Some(cur) = current.as_ref() {
            if Loosening::plan_change_needs_delay(
                &self.repo.plans,
                &self.repo.settings,
                cur,
                Some(&plan),
            ) {
                if !s.can_file_loosening {
                    return Err(PolicyMessages::TAMPER_LOCKED.to_string());
                }
                let dclock = DelayClock {
                    wall_ms: clock.wall_ms,
                    elapsed_ms: clock.elapsed_ms,
                    boot: clock.boot_id,
                    suspect: s.clock_suspect,
                };
                self.repo.pending.push(PendingChange::Plan {
                    id: new_pending_id,
                    deadline: DelayDeadline::start(dclock, LOOSENING_DELAY_MS),
                    base: cur.clone(),
                    target: Some(plan),
                });
                let mut rec = self.reconcile(clock);
                rec.policy_dirty = true;
                return Ok((ChangeOutcome::Requested, rec));
            }
        }

        if !s.can_edit_plan(&plan.id) {
            return Err(PolicyMessages::PLAN_LOCKED.to_string());
        }

        match current {
            None => self.repo.plans.push(plan),
            Some(cur) => {
                for p in &mut self.repo.plans {
                    if *p == cur {
                        *p = plan.clone();
                        break;
                    }
                }
            }
        }
        self.repo.plans_problem = None;
        let mut rec = self.reconcile(clock);
        rec.policy_dirty = true;
        Ok((ChangeOutcome::Applied, rec))
    }

    pub fn delete_plan(
        &mut self,
        plan: &Plan,
        clock: ClockReading,
        new_pending_id: String,
    ) -> Result<(ChangeOutcome, ReconcileOutcome), String> {
        if !self.repo.plans.contains(plan) {
            return Err(PolicyMessages::PLAN_CHANGED_OR_DELETED.to_string());
        }
        if self.has_pending_plan(&plan.id) {
            return Err(PolicyMessages::PENDING_PLAN_EXISTS.to_string());
        }

        let (s, _, _) = self.evaluate_snapshot(clock, true);
        if Loosening::plan_change_needs_delay(&self.repo.plans, &self.repo.settings, plan, None) {
            if !s.can_file_loosening {
                return Err(PolicyMessages::TAMPER_LOCKED.to_string());
            }
            let dclock = DelayClock {
                wall_ms: clock.wall_ms,
                elapsed_ms: clock.elapsed_ms,
                boot: clock.boot_id,
                suspect: s.clock_suspect,
            };
            self.repo.pending.push(PendingChange::Plan {
                id: new_pending_id,
                deadline: DelayDeadline::start(dclock, LOOSENING_DELAY_MS),
                base: plan.clone(),
                target: None,
            });
            let mut rec = self.reconcile(clock);
            rec.policy_dirty = true;
            return Ok((ChangeOutcome::Requested, rec));
        }

        if !s.can_edit_plan(&plan.id) {
            return Err(PolicyMessages::PLAN_DELETE_FORBIDDEN.to_string());
        }

        self.repo.plans.retain(|p| p.id != plan.id);
        let mut rec = self.reconcile(clock);
        rec.policy_dirty = true;
        Ok((ChangeOutcome::Applied, rec))
    }

    pub fn update_settings(
        &mut self,
        next: ProtectionSettings,
        previous: &ProtectionSettings,
        clock: ClockReading,
        new_pending_id: String,
    ) -> Result<(ChangeOutcome, ReconcileOutcome), String> {
        if next.lock_hours_start == next.lock_hours_end {
            return Err(PolicyMessages::SAME_START_END.to_string());
        }
        let (s, _, _) = self.evaluate_snapshot(clock, true);
        if &s.settings != previous {
            return Err(PolicyMessages::SETTINGS_CHANGED.to_string());
        }
        if s.tamper_locked {
            return Err(PolicyMessages::TAMPER_LOCKED.to_string());
        }
        if &next == previous {
            let rec = self.reconcile(clock);
            return Ok((ChangeOutcome::Applied, rec));
        }

        let split = Loosening::split_settings(&self.repo.plans, previous, &next);
        let Some(deferred) = split.deferred else {
            if !Loosening::strict_enabled(&self.repo.plans, previous) && !s.can_loosen_settings {
                return Err(PolicyMessages::SETTINGS_LOCKED.to_string());
            }
            self.repo.settings = split.immediate;
            let mut rec = self.reconcile(clock);
            rec.policy_dirty = true;
            return Ok((ChangeOutcome::Applied, rec));
        };

        let tightened = &split.immediate != previous;
        if tightened {
            self.repo.settings = split.immediate;
        }
        let base_after = self.repo.settings.clone();
        let already_waiting = self.repo.pending.iter().any(|p| {
            matches!(
                p,
                PendingChange::Settings { base, target, .. }
                    if base == &base_after && target == &deferred
            )
        });
        if !already_waiting {
            let dclock = DelayClock {
                wall_ms: clock.wall_ms,
                elapsed_ms: clock.elapsed_ms,
                boot: clock.boot_id,
                suspect: s.clock_suspect,
            };
            self.repo.pending.push(PendingChange::Settings {
                id: new_pending_id,
                deadline: DelayDeadline::start(dclock, LOOSENING_DELAY_MS),
                base: base_after,
                target: deferred,
            });
        }
        let mut rec = self.reconcile(clock);
        rec.policy_dirty = true;
        Ok((
            if tightened {
                ChangeOutcome::Partial
            } else {
                ChangeOutcome::Requested
            },
            rec,
        ))
    }

    /// Cancelling only tightens: allowed always, immediate.
    pub fn cancel_pending(&mut self, id: &str, clock: ClockReading) -> (bool, ReconcileOutcome) {
        let before = self.repo.pending.len();
        self.repo.pending.retain(|p| p.id() != id);
        let removed = self.repo.pending.len() != before;
        let mut rec = self.reconcile(clock);
        if removed {
            rec.policy_dirty = true;
        }
        (removed, rec)
    }

    pub fn start_timer(
        &mut self,
        minutes: u32,
        clock: ClockReading,
    ) -> Result<ReconcileOutcome, String> {
        if !(1..=120).contains(&minutes) {
            return Err("مدت تایمر باید بین ۱ و ۱۲۰ دقیقه باشد.".to_string());
        }
        let (s, _, _) = self.evaluate_snapshot(clock, true);
        if s.timer_active {
            return Err("تایمر یک‌باره فعال است.".to_string());
        }
        let duration_ms = (minutes as i64) * 60_000;
        let wall_aligned_ms = (clock.wall_ms / 1000) * 1000;
        self.runtime.timer = Some(OneShotTimer::start(
            wall_aligned_ms,
            clock.elapsed_ms,
            clock.boot_id,
            duration_ms,
        ));
        let mut rec = self.reconcile(clock);
        rec.runtime_dirty = true;
        Ok(rec)
    }

    pub fn reconcile(&mut self, clock: ClockReading) -> ReconcileOutcome {
        let (mut snapshot, mut runtime_dirty, newly_suspect_detail) =
            self.evaluate_snapshot(clock, true);
        let mut policy_dirty = false;
        let mut pending_result = PendingApplyResult::default();

        if !self.repo.pending.is_empty() && snapshot.loosening_window_open {
            let dclock = DelayClock {
                wall_ms: clock.wall_ms,
                elapsed_ms: clock.elapsed_ms,
                boot: clock.boot_id,
                suspect: snapshot.clock_suspect,
            };
            let due: Vec<PendingChange> = self
                .repo
                .pending
                .iter()
                .filter(|c| c.deadline().is_due(dclock))
                .cloned()
                .collect();

            if !due.is_empty() {
                let mut next_plans = self.repo.plans.clone();
                let mut next_settings = self.repo.settings.clone();
                for c in &due {
                    match c {
                        PendingChange::Plan { base, target, .. } => {
                            let valid = target
                                .as_ref()
                                .map(|t| t.require_savable().is_ok())
                                .unwrap_or(true);
                            let applied_next = if valid {
                                Loosening::apply_plan_op(&next_plans, base, target.as_ref())
                            } else {
                                None
                            };
                            match applied_next {
                                Some(p) => {
                                    next_plans = p;
                                    pending_result.applied.push(c.clone());
                                }
                                None => pending_result.dropped.push(c.clone()),
                            }
                        }
                        PendingChange::Settings { base, target, .. } => {
                            match Loosening::apply_settings_op(&next_settings, base, target) {
                                Some(s) => {
                                    next_settings = s;
                                    pending_result.applied.push(c.clone());
                                }
                                None => pending_result.dropped.push(c.clone()),
                            }
                        }
                    }
                }
                let due_ids: Vec<&str> = due.iter().map(PendingChange::id).collect();
                self.repo.plans = next_plans;
                self.repo.settings = next_settings;
                self.repo.pending.retain(|c| !due_ids.contains(&c.id()));
                policy_dirty = true;

                let (re_snap, rd2, _) = self.evaluate_snapshot(clock, true);
                snapshot = re_snap;
                runtime_dirty |= rd2;
            }
        }

        ReconcileOutcome {
            snapshot,
            pending_result,
            policy_dirty,
            runtime_dirty,
            newly_suspect_detail,
        }
    }
}
