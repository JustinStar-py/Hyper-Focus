use hyperfocus_core::{
    evaluate_clock, ClockReading, ClockState, DayOfWeek, DelayClock, DelayDeadline, LocalTime,
    Loosening, OneShotTimer, Plan, PlanEngine, PlanState, PlanType, PolicyCoordinator,
    PolicyEnvelope, PolicyRepoState, ProtectionSettings, RuntimeClockAndTimer, WeeklyCoverage,
    LOCK_HOURS_GUARD_MINUTES,
};
use serde::Deserialize;
use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;

fn spec_path(file: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../spec/vectors")
        .join(file)
}

fn read_spec<T: for<'de> Deserialize<'de>>(file: &str) -> T {
    let path = spec_path(file);
    let raw = std::fs::read_to_string(&path)
        .unwrap_or_else(|e| panic!("failed to read spec vector {}: {e}", path.display()));
    serde_json::from_str(&raw)
        .unwrap_or_else(|e| panic!("failed to parse spec vector {}: {e}", path.display()))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WeeklyCoverageSpec {
    span_minutes_cases: Vec<SpanCase>,
    window_interval_cases: Vec<WindowIntervalCase>,
    subset_cases: Vec<SubsetCase>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SpanCase {
    name: String,
    start: LocalTime,
    end: LocalTime,
    expected_minutes: i32,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WindowIntervalCase {
    name: String,
    days: BTreeSet<DayOfWeek>,
    start: LocalTime,
    end: LocalTime,
    guard_minutes: i32,
    expected_intervals: Vec<[i32; 2]>,
    expected_total_minutes: i32,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WindowSpec {
    days: BTreeSet<DayOfWeek>,
    start: LocalTime,
    end: LocalTime,
    guard_minutes: i32,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SubsetCase {
    name: String,
    superset: WindowSpec,
    subset: WindowSpec,
    expected_contains_all: bool,
}

#[test]
fn conformance_weekly_coverage() {
    let spec: WeeklyCoverageSpec = read_spec("weekly_coverage.json");
    for c in spec.span_minutes_cases {
        assert_eq!(
            WeeklyCoverage::span_minutes(c.start, c.end),
            c.expected_minutes,
            "span_minutes case: {}",
            c.name
        );
    }
    for c in spec.window_interval_cases {
        let set = WeeklyCoverage::window_intervals(&c.days, c.start, c.end, c.guard_minutes);
        let actual: Vec<[i32; 2]> = set
            .intervals()
            .iter()
            .map(|iv| [iv.start, iv.end])
            .collect();
        assert_eq!(actual, c.expected_intervals, "intervals case: {}", c.name);
        assert_eq!(
            set.total_minutes(),
            c.expected_total_minutes,
            "total_minutes case: {}",
            c.name
        );
    }
    for c in spec.subset_cases {
        let sup = WeeklyCoverage::window_intervals(
            &c.superset.days,
            c.superset.start,
            c.superset.end,
            c.superset.guard_minutes,
        );
        let sub = WeeklyCoverage::window_intervals(
            &c.subset.days,
            c.subset.start,
            c.subset.end,
            c.subset.guard_minutes,
        );
        assert_eq!(
            sup.contains_all(&sub),
            c.expected_contains_all,
            "subset case: {}",
            c.name
        );
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlanEngineSpec {
    cases: Vec<PlanEngineCase>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlanEngineCase {
    name: String,
    now_epoch_ms: i64,
    timer_remaining_ms: i64,
    clock_suspect: bool,
    settings: ProtectionSettings,
    plans: Vec<Plan>,
    expected: PlanEngineExpected,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlanEngineExpected {
    plan_states: Option<BTreeMap<String, PlanState>>,
    can_edit_sleep: Option<bool>,
    can_edit_other: Option<bool>,
    can_disable_master: Option<bool>,
    phone_lock_active: Option<bool>,
    strict_phone_lock_active: Option<bool>,
    strict_focus_active: Option<bool>,
    lock_hours_active: Option<bool>,
    lock_hours_guard_active: Option<bool>,
    next_boundary_epoch_ms: Option<i64>,
    next_plan_start_epoch_ms: Option<i64>,
    blocked_packages: Option<BTreeSet<String>>,
    release_for_both_epoch_ms: Option<i64>,
    release_for_one_epoch_ms: Option<i64>,
    release_global_epoch_ms: Option<i64>,
}

#[test]
fn conformance_plan_engine() {
    let spec: PlanEngineSpec = read_spec("plan_engine.json");
    for c in spec.cases {
        let snap = PlanEngine::evaluate(
            &c.plans,
            &c.settings,
            c.now_epoch_ms,
            c.timer_remaining_ms,
            c.clock_suspect,
            &[],
        );
        let e = c.expected;
        if let Some(states) = e.plan_states {
            for (k, v) in states {
                assert_eq!(
                    snap.plan_states.get(&k),
                    Some(&v),
                    "case {} plan {}",
                    c.name,
                    k
                );
            }
        }
        if let Some(v) = e.can_edit_sleep {
            assert_eq!(snap.can_edit_plan("sleep"), v, "case {}", c.name);
        }
        if let Some(v) = e.can_edit_other {
            assert_eq!(snap.can_edit_plan("other"), v, "case {}", c.name);
        }
        if let Some(v) = e.can_disable_master {
            assert_eq!(snap.can_disable_master, v, "case {}", c.name);
        }
        if let Some(v) = e.phone_lock_active {
            assert_eq!(snap.phone_lock_active, v, "case {}", c.name);
        }
        if let Some(v) = e.strict_phone_lock_active {
            assert_eq!(snap.strict_phone_lock_active, v, "case {}", c.name);
        }
        if let Some(v) = e.strict_focus_active {
            assert_eq!(snap.strict_focus_active, v, "case {}", c.name);
        }
        if let Some(v) = e.lock_hours_active {
            assert_eq!(snap.lock_hours_active, v, "case {}", c.name);
        }
        if let Some(v) = e.lock_hours_guard_active {
            assert_eq!(snap.lock_hours_guard_active, v, "case {}", c.name);
        }
        if let Some(v) = e.next_boundary_epoch_ms {
            assert_eq!(snap.next_boundary_epoch_ms, Some(v), "case {}", c.name);
        }
        if let Some(v) = e.next_plan_start_epoch_ms {
            assert_eq!(snap.next_plan_start_epoch_ms, Some(v), "case {}", c.name);
        }
        if let Some(pkgs) = e.blocked_packages {
            assert_eq!(snap.blocked_packages, pkgs, "case {}", c.name);
        }
        if let Some(v) = e.release_for_both_epoch_ms {
            assert_eq!(snap.release(Some("both")), Some(v), "case {}", c.name);
        }
        if let Some(v) = e.release_for_one_epoch_ms {
            assert_eq!(snap.release(Some("one")), Some(v), "case {}", c.name);
        }
        if let Some(v) = e.release_global_epoch_ms {
            assert_eq!(snap.release(None), Some(v), "case {}", c.name);
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LooseningSpec {
    window_covers_cases: Vec<WindowCoversCase>,
    plan_change_delay_cases: Vec<PlanChangeDelayCase>,
    settings_split_cases: Vec<SettingsSplitCase>,
    apply_settings_op_cases: Vec<ApplySettingsOpCase>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WindowCoversCase {
    name: String,
    new_start: LocalTime,
    new_end: LocalTime,
    old_start: LocalTime,
    old_end: LocalTime,
    expected: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlanChangeDelayCase {
    name: String,
    settings: ProtectionSettings,
    plans: Vec<Plan>,
    target_id: String,
    new_plan: Option<Plan>,
    expected_needs_delay: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingsSplitCase {
    name: String,
    plans: Vec<Plan>,
    current: ProtectionSettings,
    requested: ProtectionSettings,
    expected_immediate: ProtectionSettings,
    expected_has_deferred: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ApplySettingsOpCase {
    name: String,
    base: ProtectionSettings,
    target: ProtectionSettings,
    current: ProtectionSettings,
    expected_applied: Option<ProtectionSettings>,
}

#[test]
fn conformance_loosening() {
    let spec: LooseningSpec = read_spec("loosening.json");
    for c in spec.window_covers_cases {
        assert_eq!(
            Loosening::window_covers(c.new_start, c.new_end, c.old_start, c.old_end),
            c.expected,
            "windowCovers case: {}",
            c.name
        );
    }
    for c in spec.plan_change_delay_cases {
        let old = c
            .plans
            .iter()
            .find(|p| p.id == c.target_id)
            .expect("target plan exists");
        assert_eq!(
            Loosening::plan_change_needs_delay(&c.plans, &c.settings, old, c.new_plan.as_ref()),
            c.expected_needs_delay,
            "planChangeNeedsDelay case: {}",
            c.name
        );
    }
    for c in spec.settings_split_cases {
        let split = Loosening::split_settings(&c.plans, &c.current, &c.requested);
        assert_eq!(split.immediate, c.expected_immediate, "case {}", c.name);
        assert_eq!(
            split.deferred.is_some(),
            c.expected_has_deferred,
            "case {}",
            c.name
        );
    }
    for c in spec.apply_settings_op_cases {
        assert_eq!(
            Loosening::apply_settings_op(&c.current, &c.base, &c.target),
            c.expected_applied,
            "applySettingsOp case: {}",
            c.name
        );
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TimerAndDelaySpec {
    timer_cases: Vec<TimerCase>,
    delay_deadline_cases: Vec<DelayDeadlineCase>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TimerCase {
    name: String,
    timer: OneShotTimer,
    wall: i64,
    elapsed: i64,
    boot: i64,
    suspect: bool,
    expected_remaining_ms: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DelayDeadlineCase {
    name: String,
    deadline: DelayDeadline,
    clock: DelayClock,
    expected_is_due: bool,
    expected_remaining_ms: i64,
}

#[test]
fn conformance_timer_and_delay() {
    let spec: TimerAndDelaySpec = read_spec("timer_and_delay.json");
    for c in spec.timer_cases {
        assert_eq!(
            c.timer.remaining(c.wall, c.elapsed, c.boot, c.suspect),
            c.expected_remaining_ms,
            "timer case: {}",
            c.name
        );
    }
    for c in spec.delay_deadline_cases {
        assert_eq!(
            c.deadline.is_due(c.clock),
            c.expected_is_due,
            "delay isDue case: {}",
            c.name
        );
        assert_eq!(
            c.deadline.remaining_ms(c.clock),
            c.expected_remaining_ms,
            "delay remainingMs case: {}",
            c.name
        );
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ClockConsistencySpec {
    cases: Vec<ClockConsistencyCase>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ClockConsistencyCase {
    name: String,
    initial_state: ClockState,
    plans: Vec<Plan>,
    settings: ProtectionSettings,
    now_wall_ms: i64,
    now_elapsed_ms: i64,
    boot: i64,
    network_delta_ms: Option<i64>,
    expected_suspect: bool,
    expected_offset_ms: i64,
    expected_hold_duration_ms: i64,
}

#[test]
fn conformance_clock_consistency() {
    let spec: ClockConsistencySpec = read_spec("clock_consistency.json");
    for c in spec.cases {
        let eval = evaluate_clock(
            &c.initial_state,
            c.now_wall_ms,
            c.now_elapsed_ms,
            c.boot,
            c.network_delta_ms,
            &c.plans,
            &c.settings,
            true,
        );
        assert_eq!(eval.verdict.suspect, c.expected_suspect, "case {}", c.name);
        assert_eq!(
            eval.verdict.offset_ms, c.expected_offset_ms,
            "case {}",
            c.name
        );
        if c.expected_hold_duration_ms > 0 {
            let actual_hold = eval.next_state.hold_until_ms - c.now_elapsed_ms;
            assert_eq!(actual_hold, c.expected_hold_duration_ms, "case {}", c.name);
        }
    }
}

/// Deterministic 10,080-minute brute-force oracle matching Android `LooseningOracleTest.kt`.
#[test]
fn weekly_interval_oracle_matches_brute_force_over_midnight_and_week_wrap() {
    fn oracle_protected(plan: &Plan, m: i32) -> bool {
        if !plan.enabled {
            return false;
        }
        let start_min = plan.start_time.minute_of_day();
        let end_min = plan.end_time.minute_of_day();
        let span = (end_min - start_min).rem_euclid(1_440);
        let span = if span == 0 { 1_440 } else { span };
        let guard = plan.guard_minutes;
        for &day in &plan.days {
            let base =
                ((day.iso_value() as i32 - 1) * 1_440 + start_min - guard).rem_euclid(10_080);
            let dist = (m - base).rem_euclid(10_080);
            if dist < guard + span {
                return true;
            }
        }
        false
    }

    let cases = vec![
        Plan {
            id: "sun".to_string(),
            name: "یکشنبه شب".to_string(),
            plan_type: PlanType::PhoneLock,
            enabled: true,
            start_time: LocalTime::from_hm_unchecked(23, 0),
            end_time: LocalTime::from_hm_unchecked(5, 0),
            days: BTreeSet::from([DayOfWeek::Sunday]),
            strict: true,
            guard_minutes: LOCK_HOURS_GUARD_MINUTES,
            packages: BTreeSet::new(),
            blocked_domains: BTreeSet::new(),
            mute_messages: true,
        },
        Plan {
            id: "mon".to_string(),
            name: "بامداد دوشنبه".to_string(),
            plan_type: PlanType::AppLock,
            enabled: true,
            start_time: LocalTime::from_hm_unchecked(0, 15),
            end_time: LocalTime::from_hm_unchecked(2, 30),
            days: BTreeSet::from([DayOfWeek::Monday, DayOfWeek::Friday]),
            strict: true,
            guard_minutes: 90,
            packages: BTreeSet::from(["discord.exe".to_string()]),
            blocked_domains: BTreeSet::from(["youtube.com".to_string()]),
            mute_messages: false,
        },
    ];

    for plan in &cases {
        let prot = WeeklyCoverage::plan_protected(plan);
        for m in 0..10_080 {
            assert_eq!(
                prot.contains_minute(m),
                oracle_protected(plan, m),
                "mismatch for plan {} at minute {}",
                plan.id,
                m
            );
        }
    }
}

#[test]
fn policy_envelope_detects_crc32_tamper_and_coordinator_enforces_6h_delay() {
    let plan = Plan {
        id: "sleep".to_string(),
        name: "خواب شبانه".to_string(),
        plan_type: PlanType::PhoneLock,
        enabled: true,
        start_time: LocalTime::from_hm_unchecked(23, 0),
        end_time: LocalTime::from_hm_unchecked(5, 0),
        days: DayOfWeek::ALL.into_iter().collect(),
        strict: true,
        guard_minutes: 30,
        packages: BTreeSet::new(),
        blocked_domains: BTreeSet::from(["youtube.com".to_string(), "instagram.com".to_string()]),
        mute_messages: true,
    };

    let settings = ProtectionSettings {
        master_enabled: true,
        ..Default::default()
    };

    let encoded =
        PolicyEnvelope::encode(std::slice::from_ref(&plan), &settings, &[]).expect("encode");
    let decoded = PolicyEnvelope::decode(&encoded).expect("decode");
    assert_eq!(decoded.plans, vec![plan.clone()]);

    // Corrupt a Persian character in the serialized envelope -> CRC32 must reject it.
    let raw = String::from_utf8(encoded).expect("utf8");
    let tampered = raw.replace("شبانه", "خراب!");
    let err = PolicyEnvelope::decode(tampered.as_bytes()).expect_err("must reject CRC32 mismatch");
    assert!(err.contains("CRC32"), "unexpected error: {err}");

    // End-to-end coordinator check: disabling a strict plan queues a 6-hour delayed request
    // and applies only once 6h elapsed AND outside any lock/guard window.
    let mut coord = PolicyCoordinator::new(
        PolicyRepoState {
            plans: vec![plan.clone()],
            settings,
            pending: Vec::new(),
            load_problem: None,
            plans_problem: None,
        },
        RuntimeClockAndTimer::default(),
    );

    // Saturday 12:00 Tehran (well outside 22:30..05:00)
    let t0_wall = 1_797_064_200_000i64;
    let t0 = ClockReading {
        wall_ms: t0_wall,
        elapsed_ms: 10_000,
        boot_id: 1,
        network_delta_ms: None,
    };
    let mut disabled = plan.clone();
    disabled.enabled = false;
    let (outcome, _) = coord
        .save_plan(disabled, Some(&plan), t0, "req-1".to_string())
        .expect("queue loosening");
    assert_eq!(outcome, hyperfocus_core::ChangeOutcome::Requested);
    assert_eq!(coord.repo.pending.len(), 1);
    assert!(coord.repo.plans[0].enabled);

    // After 6h elapsed (18:00 Tehran, outside lock window) -> applies automatically on reconcile!
    let t6h = ClockReading {
        wall_ms: t0_wall + 21_600_000,
        elapsed_ms: 10_000 + 21_600_000,
        boot_id: 1,
        network_delta_ms: None,
    };
    let rec = coord.reconcile(t6h);
    assert_eq!(rec.pending_result.applied.len(), 1);
    assert!(coord.repo.pending.is_empty());
    assert!(!coord.repo.plans[0].enabled);
}
