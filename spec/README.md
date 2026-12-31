# Hyper Focus Shared Domain Conformance Specification

This directory defines the language-independent behavioral contract shared between **Hyper Focus Android** (Kotlin) and **Hyper Focus Desktop** (Rust).

## Policy Invariants Verified Here

1. **`weekly_coverage.json`** — Exact 10,080-minute circular week interval arithmetic (`Monday 00:00 = 0` .. `Sunday 23:59 = 10,079`), overnight spans, Sunday→Monday wrap-around, adjacent merges, and `containsAll` subset checks.
2. **`plan_engine.json`** — `Asia/Tehran` (`UTC+03:30`) schedule evaluation, guard windows crossing midnight, overlapping & adjacent plans, consecutive `release(app)` computation, one-shot timer override, `nextBoundary`, and structural validation.
3. **`loosening.json`** — Daily circular `windowCovers`, single-plan `planCovers`, multi-plan union `strictPlansCover` (immediate redundant deletion vs. 6-hour delayed genuine loosening), `splitSettings` (immediate tightening + deferred loosening), and `applySettingsOp` (never undoing later tightening).
4. **`timer_and_delay.json`** — `OneShotTimer` monotonic same-boot wall-jump immunity, normal reboot recovery, suspect-clock post-reboot fail-closed countdown, and `DelayDeadline` (6-hour loosening wait).
5. **`clock_consistency.json`** — Same-boot rollback/forward jump detection, active schedule hold offset, 1-hour steady-clock recovery, clean reboot without false rollback, cross-boot rollback, and network time drift fail-closed behavior.

## Day-of-Week Convention

ISO-8601 integer day-of-week matching `java.time.DayOfWeek.value`:
`1 = Monday`, `2 = Tuesday`, `3 = Wednesday`, `4 = Thursday`, `5 = Friday`, `6 = Saturday`, `7 = Sunday`.

## Running

- **Rust (Desktop):** `cargo test --locked -p hyperfocus-core --test conformance_vectors` (runs automatically in GitHub Actions on every push).
- **Android (Kotlin):** Vectors mirror `PlanEngineTest.kt`, `LooseningOracleTest.kt`, `StrictModeTest.kt`, and `ResilienceAndStorageTest.kt` verbatim without modifying the Android project.
