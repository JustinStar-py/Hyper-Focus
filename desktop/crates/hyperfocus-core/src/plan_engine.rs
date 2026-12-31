use crate::pending::PendingChange;
use crate::plan::{
    FocusDisplay, LockReason, Plan, PlanOccurrence, PlanState, PlanType, ProtectionSettings,
    LOCK_HOURS_GUARD_MINUTES,
};
use crate::time::{tehran_date_from_epoch_ms, LocalTime, DAY_MS};
use crate::weekly_coverage::WeeklyCoverage;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProtectionSnapshot {
    pub now_epoch_ms: i64,
    pub settings: ProtectionSettings,
    pub plan_states: BTreeMap<String, PlanState>,
    pub occurrences: Vec<PlanOccurrence>,
    pub active_plans: Vec<Plan>,
    pub timer_remaining_ms: i64,
    pub lock_hours_active: bool,
    pub next_boundary_epoch_ms: Option<i64>,
    pub clock_suspect: bool,
    pub strict_enabled: bool,
    pub lock_hours_guard_active: bool,
    pub pending: Vec<PendingChange>,
    pub fail_open_problem: Option<String>,
    // Pre-computed summary booleans serialized cleanly for the desktop UI.
    pub timer_active: bool,
    pub running: bool,
    pub guard_active: bool,
    pub tamper_locked: bool,
    pub lock_window_active: bool,
    pub can_loosen_settings: bool,
    pub can_disable_master: bool,
    pub can_file_loosening: bool,
    pub loosening_window_open: bool,
    pub phone_lock_active: bool,
    pub strict_phone_lock_active: bool,
    pub strict_focus_active: bool,
    pub mute_messages_active: bool,
    pub sensitive_protection_active: bool,
    pub blocked_packages: BTreeSet<String>,
    #[serde(default)]
    pub blocked_domains: BTreeSet<String>,
    pub next_plan_start_epoch_ms: Option<i64>,
    pub next_plan_name: Option<String>,
    pub immediate_lock_reason_fa: Option<String>,
    pub settings_lock_reason_fa: Option<String>,
}

impl ProtectionSnapshot {
    pub fn next_plan(&self) -> Option<&PlanOccurrence> {
        self.occurrences
            .iter()
            .find(|o| o.start_epoch_ms > self.now_epoch_ms)
    }

    pub fn can_edit_plan(&self, id: &str) -> bool {
        if self.timer_active || self.tamper_locked {
            return false;
        }
        !matches!(
            self.plan_states.get(id),
            Some(PlanState::Active | PlanState::Guard)
        )
    }

    pub fn pending_for_plan(&self, plan_id: &str) -> Option<&PendingChange> {
        self.pending.iter().find(|p| p.plan_id() == Some(plan_id))
    }

    pub fn immediate_window_lock_reason(&self) -> Option<LockReason> {
        if self.tamper_locked {
            return Some(LockReason::TamperLocked);
        }
        if self.timer_active {
            return Some(LockReason::TimerActive {
                until_epoch_ms: self.now_epoch_ms.saturating_add(self.timer_remaining_ms),
            });
        }
        if let Some(active) = self.active_plans.first() {
            let until = self
                .occurrences
                .iter()
                .find(|o| o.plan.id == active.id)
                .map(|o| o.end_epoch_ms);
            return Some(LockReason::PlanActive {
                plan_name: Some(active.name.clone()),
                until_epoch_ms: until,
            });
        }
        if self.guard_active {
            if let Some((guard_id, _)) = self
                .plan_states
                .iter()
                .find(|(_, st)| **st == PlanState::Guard)
            {
                let occ = self.occurrences.iter().find(|o| o.plan.id == *guard_id);
                return Some(LockReason::PlanGuard {
                    plan_name: occ.map(|o| o.plan.name.clone()),
                    until_epoch_ms: occ.map(|o| o.end_epoch_ms),
                });
            }
        }
        if self.lock_hours_active {
            return Some(LockReason::LockHours);
        }
        if self.lock_hours_guard_active {
            return Some(LockReason::LockHoursGuard);
        }
        None
    }

    pub fn settings_lock_reason(&self) -> Option<LockReason> {
        if self.tamper_locked {
            Some(LockReason::TamperLocked)
        } else if self.strict_enabled {
            None
        } else {
            self.immediate_window_lock_reason()
        }
    }

    pub fn plan_edit_lock_reason(
        &self,
        plan_id: &str,
        plan_name: Option<&str>,
    ) -> Option<LockReason> {
        if self.pending_for_plan(plan_id).is_some() {
            return Some(LockReason::PendingRequest);
        }
        if self.tamper_locked {
            return Some(LockReason::TamperLocked);
        }
        if self.timer_active {
            return Some(LockReason::TimerActive {
                until_epoch_ms: self.now_epoch_ms.saturating_add(self.timer_remaining_ms),
            });
        }
        let occ = self.occurrences.iter().find(|o| o.plan.id == plan_id);
        match self.plan_states.get(plan_id) {
            Some(PlanState::Active) => Some(LockReason::PlanActive {
                plan_name: occ
                    .map(|o| o.plan.name.clone())
                    .or_else(|| plan_name.map(str::to_string)),
                until_epoch_ms: occ.map(|o| o.end_epoch_ms),
            }),
            Some(PlanState::Guard) => Some(LockReason::PlanGuard {
                plan_name: occ
                    .map(|o| o.plan.name.clone())
                    .or_else(|| plan_name.map(str::to_string)),
                until_epoch_ms: occ.map(|o| o.end_epoch_ms),
            }),
            _ => None,
        }
    }

    pub fn display(&self, app_id: Option<&str>, exempt: bool) -> FocusDisplay {
        if exempt {
            return FocusDisplay::Normal;
        }
        if self.strict_phone_lock_active {
            FocusDisplay::LockScreen
        } else if self.phone_lock_active
            || app_id.is_some_and(|p| self.blocked_packages.contains(p))
        {
            FocusDisplay::Overlay
        } else {
            FocusDisplay::Normal
        }
    }

    /// Consecutive release timestamp covering the current restriction and any adjacent/overlapping
    /// future occurrences of the same restriction. Returns `None` if not active or >= 7 days continuous.
    pub fn release(&self, app_id: Option<&str>) -> Option<i64> {
        let mut until = self.now_epoch_ms.saturating_add(self.timer_remaining_ms);
        for o in &self.occurrences {
            if o.start_epoch_ms > until {
                break;
            }
            if o.plan.plan_type == PlanType::PhoneLock
                || app_id.is_some_and(|p| o.plan.packages.contains(p))
            {
                until = until.max(o.end_epoch_ms);
            }
        }
        if until > self.now_epoch_ms && until < self.now_epoch_ms.saturating_add(7 * DAY_MS) {
            Some(until)
        } else {
            None
        }
    }
}

pub struct PlanEngine;

impl PlanEngine {
    /// Pure schedule evaluation matching Android `PlanEngine.evaluate()` in `Asia/Tehran` (`+03:30`).
    pub fn evaluate(
        plans: &[Plan],
        settings: &ProtectionSettings,
        now_epoch_ms: i64,
        timer_remaining_ms: i64,
        clock_suspect: bool,
        pending: &[PendingChange],
    ) -> ProtectionSnapshot {
        let today = tehran_date_from_epoch_ms(now_epoch_ms);
        let mut plan_states = BTreeMap::new();
        let mut occurrences = Vec::new();
        let mut boundary: Option<i64> = None;

        let mut consider = |time_ms: i64| {
            if time_ms > now_epoch_ms && boundary.is_none_or(|b| time_ms < b) {
                boundary = Some(time_ms);
            }
        };

        let timer_rem = timer_remaining_ms.max(0);
        if timer_rem > 0 {
            consider(now_epoch_ms.saturating_add(timer_rem));
        }
        for c in pending {
            consider(c.deadline().due_wall);
        }

        let mut lock_hours = false;
        let mut lock_guard = false;
        if settings.master_enabled {
            let lead_ms = (LOCK_HOURS_GUARD_MINUTES as i64) * 60_000;
            for offset in -1i64..=1 {
                let day = today.plus_days(offset);
                let start = day.at_time_tehran_epoch_ms(settings.lock_hours_start);
                let end_day = if settings.lock_hours_end < settings.lock_hours_start {
                    day.plus_days(1)
                } else {
                    day
                };
                let end = end_day.at_time_tehran_epoch_ms(settings.lock_hours_end);
                let guard = start.saturating_sub(lead_ms);
                if start <= now_epoch_ms && now_epoch_ms < end {
                    lock_hours = true;
                } else if guard <= now_epoch_ms && now_epoch_ms < start {
                    lock_guard = true;
                }
                consider(guard);
                consider(start);
                consider(end);
            }
        }

        for plan in plans {
            if !settings.master_enabled || !plan.enabled {
                plan_states.insert(plan.id.clone(), PlanState::Off);
                continue;
            }
            let mut state = PlanState::Scheduled;
            for offset in -1i64..=7 {
                let day = today.plus_days(offset);
                if !plan.days.contains(&day.day_of_week()) {
                    continue;
                }
                let start = day.at_time_tehran_epoch_ms(plan.start_time);
                let end_day = if plan.end_time < plan.start_time {
                    day.plus_days(1)
                } else {
                    day
                };
                let end = end_day.at_time_tehran_epoch_ms(plan.end_time);
                if end <= now_epoch_ms {
                    continue;
                }
                let guard = start.saturating_sub((plan.guard_minutes as i64) * 60_000);
                occurrences.push(PlanOccurrence {
                    plan: plan.clone(),
                    guard_start_epoch_ms: guard,
                    start_epoch_ms: start,
                    end_epoch_ms: end,
                });
                consider(guard);
                consider(start);
                consider(end);
                if start <= now_epoch_ms {
                    state = PlanState::Active;
                } else if guard <= now_epoch_ms && state != PlanState::Active {
                    state = PlanState::Guard;
                }
            }
            plan_states.insert(plan.id.clone(), state);
        }

        occurrences.sort_by_key(|o| o.start_epoch_ms);

        let active_plans: Vec<Plan> = plans
            .iter()
            .filter(|p| plan_states.get(&p.id) == Some(&PlanState::Active))
            .cloned()
            .collect();

        let strict_enabled = Loosening::strict_enabled(plans, settings);
        let lock_hours_guard_active = lock_guard && !lock_hours;
        let timer_active = timer_rem > 0;
        let running = timer_active || !active_plans.is_empty();
        let guard_active = plan_states.values().any(|s| *s == PlanState::Guard);
        let tamper_locked = clock_suspect && settings.master_enabled;
        let lock_window_active = running || guard_active || lock_hours || lock_hours_guard_active;
        let can_loosen_settings = !lock_window_active && !tamper_locked;
        let can_disable_master = can_loosen_settings;
        let can_file_loosening = !tamper_locked;
        let loosening_window_open = !lock_window_active && !clock_suspect;
        let phone_lock_active = timer_active
            || active_plans
                .iter()
                .any(|p| p.plan_type == PlanType::PhoneLock);
        let strict_phone_lock_active = timer_active
            || active_plans
                .iter()
                .any(|p| p.plan_type == PlanType::PhoneLock && p.strict);
        let strict_focus_active = timer_active || active_plans.iter().any(|p| p.strict);
        let mute_messages_active = settings.master_enabled
            && settings.mute_messages
            && (lock_hours || timer_active || active_plans.iter().any(|p| p.mute_messages));
        let sensitive_protection_active = strict_enabled
            || timer_active
            || lock_hours
            || lock_hours_guard_active
            || tamper_locked;
        let mut blocked_packages = BTreeSet::new();
        let mut blocked_domains = BTreeSet::new();
        for p in &active_plans {
            for pkg in &p.packages {
                blocked_packages.insert(pkg.clone());
            }
            for dom in &p.blocked_domains {
                blocked_domains.insert(dom.clone());
            }
        }

        let next_occ = occurrences.iter().find(|o| o.start_epoch_ms > now_epoch_ms);
        let next_plan_start_epoch_ms = next_occ.map(|o| o.start_epoch_ms);
        let next_plan_name = next_occ.map(|o| o.plan.name.clone());

        let mut snap = ProtectionSnapshot {
            now_epoch_ms,
            settings: settings.clone(),
            plan_states,
            occurrences,
            active_plans,
            timer_remaining_ms: timer_rem,
            lock_hours_active: lock_hours,
            next_boundary_epoch_ms: boundary,
            clock_suspect,
            strict_enabled,
            lock_hours_guard_active,
            pending: pending.to_vec(),
            fail_open_problem: None,
            timer_active,
            running,
            guard_active,
            tamper_locked,
            lock_window_active,
            can_loosen_settings,
            can_disable_master,
            can_file_loosening,
            loosening_window_open,
            phone_lock_active,
            strict_phone_lock_active,
            strict_focus_active,
            mute_messages_active,
            sensitive_protection_active,
            blocked_packages,
            blocked_domains,
            next_plan_start_epoch_ms,
            next_plan_name,
            immediate_lock_reason_fa: None,
            settings_lock_reason_fa: None,
        };
        snap.immediate_lock_reason_fa = snap.immediate_window_lock_reason().map(|r| r.describe());
        snap.settings_lock_reason_fa = snap.settings_lock_reason().map(|r| r.describe());
        snap
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettingsSplit {
    pub immediate: ProtectionSettings,
    pub deferred: Option<ProtectionSettings>,
}

/// Exact coverage-based loosening rules matching Android `Loosening`.
pub struct Loosening;

impl Loosening {
    pub fn strict_enabled(plans: &[Plan], settings: &ProtectionSettings) -> bool {
        settings.master_enabled && plans.iter().any(|p| p.enabled && p.strict)
    }

    pub fn window_covers(
        new_start: LocalTime,
        new_end: LocalTime,
        old_start: LocalTime,
        old_end: LocalTime,
    ) -> bool {
        if new_start == new_end || old_start == old_end {
            return false;
        }
        WeeklyCoverage::daily_active(new_start, new_end)
            .contains_all(&WeeklyCoverage::daily_active(old_start, old_end))
            && WeeklyCoverage::daily_protected(new_start, new_end, LOCK_HOURS_GUARD_MINUTES)
                .contains_all(&WeeklyCoverage::daily_protected(
                    old_start,
                    old_end,
                    LOCK_HOURS_GUARD_MINUTES,
                ))
    }

    pub fn plan_covers(new: Option<&Plan>, old: &Plan) -> bool {
        let Some(new) = new else {
            return false;
        };
        if !new.enabled || !new.strict {
            return false;
        }
        if old.mute_messages && !new.mute_messages {
            return false;
        }
        let type_covers = match (new.plan_type, old.plan_type) {
            (PlanType::PhoneLock, _) => true,
            (_, PlanType::PhoneLock) => false,
            _ => old.packages.is_subset(&new.packages),
        };
        if !type_covers {
            return false;
        }
        if new.plan_type != PlanType::PhoneLock
            && !old.blocked_domains.is_subset(&new.blocked_domains)
        {
            return false;
        }
        WeeklyCoverage::plan_active(new).contains_all(&WeeklyCoverage::plan_active(old))
            && WeeklyCoverage::plan_protected(new)
                .contains_all(&WeeklyCoverage::plan_protected(old))
    }

    pub fn strict_plans_cover(new_plans: &[Plan], old_plans: &[Plan]) -> bool {
        let old_strict: Vec<&Plan> = old_plans.iter().filter(|p| p.enabled && p.strict).collect();
        if old_strict.is_empty() {
            return true;
        }
        let new_strict: Vec<&Plan> = new_plans.iter().filter(|p| p.enabled && p.strict).collect();
        if new_strict.is_empty() {
            return false;
        }

        // 1. Any strict plan active + protected
        if !WeeklyCoverage::union_active(new_strict.iter().copied())
            .contains_all(&WeeklyCoverage::union_active(old_strict.iter().copied()))
        {
            return false;
        }
        if !WeeklyCoverage::union_protected(new_strict.iter().copied())
            .contains_all(&WeeklyCoverage::union_protected(old_strict.iter().copied()))
        {
            return false;
        }

        // 2. Strict phone lock coverage
        let old_phone: Vec<&Plan> = old_strict
            .iter()
            .copied()
            .filter(|p| p.plan_type == PlanType::PhoneLock)
            .collect();
        if !old_phone.is_empty() {
            let new_phone: Vec<&Plan> = new_strict
                .iter()
                .copied()
                .filter(|p| p.plan_type == PlanType::PhoneLock)
                .collect();
            if !WeeklyCoverage::union_active(new_phone.iter().copied())
                .contains_all(&WeeklyCoverage::union_active(old_phone.iter().copied()))
            {
                return false;
            }
            if !WeeklyCoverage::union_protected(new_phone.iter().copied())
                .contains_all(&WeeklyCoverage::union_protected(old_phone.iter().copied()))
            {
                return false;
            }
        }

        // 3. Strict mute coverage
        let old_mute: Vec<&Plan> = old_strict
            .iter()
            .copied()
            .filter(|p| p.mute_messages)
            .collect();
        if !old_mute.is_empty() {
            let new_mute: Vec<&Plan> = new_strict
                .iter()
                .copied()
                .filter(|p| p.mute_messages)
                .collect();
            if !WeeklyCoverage::union_active(new_mute.iter().copied())
                .contains_all(&WeeklyCoverage::union_active(old_mute.iter().copied()))
            {
                return false;
            }
        }

        // 4. Per-package strict app lock coverage (a strict PhoneLock also covers every package)
        let mut old_packages = BTreeSet::new();
        for p in &old_strict {
            if p.plan_type == PlanType::AppLock {
                for pkg in &p.packages {
                    old_packages.insert(pkg.as_str());
                }
            }
        }
        for pkg in old_packages {
            let old_cov: Vec<&Plan> = old_strict
                .iter()
                .copied()
                .filter(|p| p.plan_type == PlanType::PhoneLock || p.packages.contains(pkg))
                .collect();
            let new_cov: Vec<&Plan> = new_strict
                .iter()
                .copied()
                .filter(|p| p.plan_type == PlanType::PhoneLock || p.packages.contains(pkg))
                .collect();
            if !WeeklyCoverage::union_active(new_cov.iter().copied())
                .contains_all(&WeeklyCoverage::union_active(old_cov.iter().copied()))
            {
                return false;
            }
            if !WeeklyCoverage::union_protected(new_cov.iter().copied())
                .contains_all(&WeeklyCoverage::union_protected(old_cov.iter().copied()))
            {
                return false;
            }
        }

        // 5. Per-domain strict website block coverage (a strict PhoneLock also covers every domain)
        let mut old_domains = BTreeSet::new();
        for p in &old_strict {
            for dom in &p.blocked_domains {
                old_domains.insert(dom.as_str());
            }
        }
        for dom in old_domains {
            let old_cov: Vec<&Plan> = old_strict
                .iter()
                .copied()
                .filter(|p| p.plan_type == PlanType::PhoneLock || p.blocked_domains.contains(dom))
                .collect();
            let new_cov: Vec<&Plan> = new_strict
                .iter()
                .copied()
                .filter(|p| p.plan_type == PlanType::PhoneLock || p.blocked_domains.contains(dom))
                .collect();
            if !WeeklyCoverage::union_active(new_cov.iter().copied())
                .contains_all(&WeeklyCoverage::union_active(old_cov.iter().copied()))
            {
                return false;
            }
            if !WeeklyCoverage::union_protected(new_cov.iter().copied())
                .contains_all(&WeeklyCoverage::union_protected(old_cov.iter().copied()))
            {
                return false;
            }
        }

        true
    }

    pub fn loosens_plan(old: &Plan, new: Option<&Plan>) -> bool {
        old.enabled && old.strict && !Self::plan_covers(new, old)
    }

    /// `new == None` means delete.
    pub fn plan_change_needs_delay(
        plans: &[Plan],
        settings: &ProtectionSettings,
        old: &Plan,
        new: Option<&Plan>,
    ) -> bool {
        if !Self::strict_enabled(plans, settings) {
            return false;
        }
        if !old.enabled || !old.strict {
            return false;
        }
        let next_plans: Vec<Plan> = match new {
            None => plans.iter().filter(|p| p.id != old.id).cloned().collect(),
            Some(replacement) => plans
                .iter()
                .map(|p| {
                    if p.id == old.id {
                        replacement.clone()
                    } else {
                        p.clone()
                    }
                })
                .collect(),
        };
        !Self::strict_plans_cover(&next_plans, plans)
    }

    pub fn split_settings(
        plans: &[Plan],
        current: &ProtectionSettings,
        requested: &ProtectionSettings,
    ) -> SettingsSplit {
        if !Self::strict_enabled(plans, current) {
            return SettingsSplit {
                immediate: requested.clone(),
                deferred: None,
            };
        }
        let mut immediate = requested.clone();
        let mut deferred = false;
        if current.master_enabled && !requested.master_enabled {
            immediate.master_enabled = true;
            deferred = true;
        }
        if !Self::window_covers(
            requested.lock_hours_start,
            requested.lock_hours_end,
            current.lock_hours_start,
            current.lock_hours_end,
        ) {
            immediate.lock_hours_start = current.lock_hours_start;
            immediate.lock_hours_end = current.lock_hours_end;
            deferred = true;
        }
        if current.reject_calls && !requested.reject_calls {
            immediate.reject_calls = true;
            deferred = true;
        }
        if current.mute_messages && !requested.mute_messages {
            immediate.mute_messages = true;
            deferred = true;
        }
        if !current.allow_repeated_calls && requested.allow_repeated_calls {
            immediate.allow_repeated_calls = false;
            deferred = true;
        }
        SettingsSplit {
            immediate,
            deferred: if deferred {
                Some(requested.clone())
            } else {
                None
            },
        }
    }

    pub fn apply_plan_op(
        current: &[Plan],
        base: &Plan,
        target: Option<&Plan>,
    ) -> Option<Vec<Plan>> {
        let existing = current.iter().find(|p| p.id == base.id)?;
        if existing != base {
            return None;
        }
        match target {
            None => Some(
                current
                    .iter()
                    .filter(|p| p.id != base.id)
                    .cloned()
                    .collect(),
            ),
            Some(rep) => Some(
                current
                    .iter()
                    .map(|p| {
                        if p.id == base.id {
                            rep.clone()
                        } else {
                            p.clone()
                        }
                    })
                    .collect(),
            ),
        }
    }

    pub fn apply_settings_op(
        current: &ProtectionSettings,
        base: &ProtectionSettings,
        target: &ProtectionSettings,
    ) -> Option<ProtectionSettings> {
        let mut r = current.clone();
        if target.master_enabled != base.master_enabled
            && current.master_enabled == base.master_enabled
        {
            r.master_enabled = target.master_enabled;
        }
        let base_hours = (base.lock_hours_start, base.lock_hours_end);
        if (target.lock_hours_start, target.lock_hours_end) != base_hours
            && (current.lock_hours_start, current.lock_hours_end) == base_hours
        {
            r.lock_hours_start = target.lock_hours_start;
            r.lock_hours_end = target.lock_hours_end;
        }
        if target.reject_calls != base.reject_calls && current.reject_calls == base.reject_calls {
            r.reject_calls = target.reject_calls;
        }
        if target.mute_messages != base.mute_messages && current.mute_messages == base.mute_messages
        {
            r.mute_messages = target.mute_messages;
        }
        if target.allow_repeated_calls != base.allow_repeated_calls
            && current.allow_repeated_calls == base.allow_repeated_calls
        {
            r.allow_repeated_calls = target.allow_repeated_calls;
        }
        if r.lock_hours_start == r.lock_hours_end {
            return None;
        }
        if r != *current {
            Some(r)
        } else {
            None
        }
    }
}
