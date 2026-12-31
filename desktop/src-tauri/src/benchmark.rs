use crate::lifecycle::{close_dashboard_if_open, open_or_focus_dashboard, MAIN_WINDOW_LABEL};
use crate::state::AppState;
use hyperfocus_core::{
    compute_milestones, evaluate_targets, BenchmarkConfig, BenchmarkCycleSample, BenchmarkReport,
    BenchmarkState, InitialBaseline, TargetInputs, APP_VERSION,
};
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TeardownWait {
    Exited,
    Cancelled,
    TimedOut,
}

fn is_cancelled_or_exiting(state: &AppState) -> bool {
    state.benchmark_cancel.load(Ordering::SeqCst) || state.explicit_exit.load(Ordering::SeqCst)
}

pub fn start_cycle_benchmark(
    app: AppHandle,
    config: BenchmarkConfig,
) -> Result<BenchmarkReport, String> {
    config.validate()?;

    let state = app.state::<AppState>();
    if state
        .benchmark_running
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Err("آزمایش چرخه‌ای هم‌اکنون در حال اجرا است.".to_string());
    }

    state.benchmark_cancel.store(false, Ordering::SeqCst);

    let (initial_host, _) = state.sample_metrics_tracking_wv2();
    let initial_baseline = InitialBaseline {
        memory: initial_host.memory,
        handle_count: initial_host.handle_count,
        gdi_object_count: initial_host.gdi_object_count,
        user_object_count: initial_host.user_object_count,
    };

    if let Ok(mut rep) = state.benchmark_report.lock() {
        *rep = BenchmarkReport {
            schema_version: 2,
            app_version: APP_VERSION.to_string(),
            is_preview_mock: false,
            state: BenchmarkState::Running,
            planned_cycles: config.cycles,
            completed_cycles: 0,
            started_at_uptime_ms: state.uptime_ms(),
            finished_at_uptime_ms: None,
            milestones: compute_milestones(&initial_baseline, &[], None, None),
            samples: Vec::with_capacity(config.cycles as usize),
            target_evaluations: Vec::new(),
            notes: vec![
                "آزمایش چرخه‌ای به درخواست کاربر آغاز شد. پنجره داشبورد در هر چرخه ساخته و به‌صورت کامل تخریب می‌شود.".to_string(),
            ],
        };
    }

    state.log(
        "INFO",
        "benchmark",
        format!("شروع آزمایش چرخه‌ای {} مرحله‌ای.", config.cycles),
    );

    let initial_snapshot = state.snapshot_benchmark();

    let runner_app = app.clone();
    if let Err(e) = std::thread::Builder::new()
        .name("hf-benchmark-runner".to_string())
        .spawn(move || {
            run_benchmark_loop(&runner_app, config);
        })
    {
        state.benchmark_running.store(false, Ordering::SeqCst);
        return Err(format!("ایجاد نخ آزمایش ممکن نشد: {e}"));
    }

    Ok(initial_snapshot)
}

fn run_benchmark_loop(app: &AppHandle, config: BenchmarkConfig) {
    struct RunningGuard<'a>(&'a AppState);
    impl Drop for RunningGuard<'_> {
        fn drop(&mut self) {
            self.0.benchmark_running.store(false, Ordering::SeqCst);
        }
    }

    let state = app.state::<AppState>();
    let _running_guard = RunningGuard(&state);

    // First close dashboard if open so baseline reflects closed state cleanly.
    let _ = close_dashboard_if_open(app);
    let pre_wait =
        wait_for_window_and_webview_close(app, Duration::from_millis(config.settle_timeout_ms));

    let (baseline_host, _) = state.sample_metrics_tracking_wv2();
    let baseline = InitialBaseline {
        memory: baseline_host.memory,
        handle_count: baseline_host.handle_count,
        gdi_object_count: baseline_host.gdi_object_count,
        user_object_count: baseline_host.user_object_count,
    };
    let mut samples: Vec<BenchmarkCycleSample> = Vec::with_capacity(config.cycles as usize);
    let mut cancelled = pre_wait == TeardownWait::Cancelled || is_cancelled_or_exiting(&state);

    if !cancelled {
        for cycle in 1..=config.cycles {
            if is_cancelled_or_exiting(&state) {
                cancelled = true;
                break;
            }

            let mut error_msg: Option<String> = None;

            // Step 1: Recreate dashboard WebView on demand.
            let creation_ms = match open_or_focus_dashboard(app, None) {
                Ok(ms) => Some(ms),
                Err(e) => {
                    error_msg = Some(e);
                    None
                }
            };

            // Hold briefly so WebView2 subprocesses finish spinning up before measuring open state.
            sleep_cancellable(&state, Duration::from_millis(config.open_hold_ms));

            if is_cancelled_or_exiting(&state) {
                let _ = close_dashboard_if_open(app);
                cancelled = true;
                break;
            }

            // Record open host + all owned WebView2 PIDs (populated into tracked_wv2_pids).
            let (open_host, open_wv2) = state.sample_metrics_tracking_wv2();

            // Step 2: Close dashboard completely (destroys WebView2, never hides).
            let close_started = Instant::now();
            if let Err(e) = close_dashboard_if_open(app) {
                error_msg = Some(match error_msg {
                    Some(prev) => format!("{prev}; {e}"),
                    None => e,
                });
            }

            let wait_result = wait_for_window_and_webview_close(
                app,
                Duration::from_millis(config.settle_timeout_ms),
            );

            if wait_result == TeardownWait::Cancelled || is_cancelled_or_exiting(&state) {
                cancelled = true;
                break;
            }

            let shutdown_ms = match wait_result {
                TeardownWait::Exited => Some(close_started.elapsed().as_millis() as u64),
                TeardownWait::TimedOut | TeardownWait::Cancelled => None,
            };

            let (closed_host, closed_wv2) = state.sample_metrics_tracking_wv2();
            if wait_result == TeardownWait::TimedOut {
                let timeout_msg = format!(
                    "پردازش‌های WebView2 در چرخه {cycle} ظرف {} ms خارج نشدند (وضعیت: {:?}).",
                    config.settle_timeout_ms, closed_wv2.process_count
                );
                error_msg = Some(match error_msg {
                    Some(prev) => format!("{prev}; {timeout_msg}"),
                    None => timeout_msg,
                });
            }

            if let Ok(mut mem) = state.last_closed_host_memory.lock() {
                *mem = Some(closed_host.memory);
            }
            if let Some(ms) = shutdown_ms {
                if let Ok(mut slot) = state.webview2_last_shutdown_ms.lock() {
                    *slot = Some(ms);
                }
            }

            samples.push(BenchmarkCycleSample {
                cycle,
                dashboard_creation_ms: creation_ms,
                open_host_private_ws_bytes: open_host.memory.private_working_set_bytes,
                open_webview2_process_count: open_wv2.process_count,
                open_webview2_private_ws_bytes: open_wv2.memory.private_working_set_bytes,
                closed_host_private_ws_bytes: closed_host.memory.private_working_set_bytes,
                closed_host_private_bytes: closed_host.memory.private_bytes,
                closed_handle_count: closed_host.handle_count,
                closed_gdi_object_count: closed_host.gdi_object_count,
                closed_user_object_count: closed_host.user_object_count,
                closed_webview2_process_count: closed_wv2.process_count,
                webview2_shutdown_ms: shutdown_ms,
                error: error_msg,
            });

            let milestones = compute_milestones(&baseline, &samples, None, None);
            if let Ok(mut rep) = state.benchmark_report.lock() {
                rep.completed_cycles = cycle;
                rep.milestones = milestones;
                rep.samples = samples.clone();
            }
        }
    }

    let final_state = if cancelled {
        BenchmarkState::Cancelled
    } else {
        BenchmarkState::Completed
    };

    // After completing all cycles (still in closed-tray state), let handles settle for 3s and
    // measure a clean 5s Tray-Only idle CPU window before reopening the dashboard.
    let (post_settle_handles, post_settle_idle_cpu) =
        if !cancelled && !state.explicit_exit.load(Ordering::SeqCst) {
            sleep_cancellable(&state, Duration::from_secs(3));
            let (settled_host, _) = state.sample_metrics_tracking_wv2();
            let idle_cpu = state.sample_tray_idle_cpu_window(Duration::from_secs(5), false);
            (settled_host.handle_count, idle_cpu)
        } else {
            (None, None)
        };

    let milestones = compute_milestones(
        &baseline,
        &samples,
        post_settle_handles,
        post_settle_idle_cpu,
    );
    let initial_tray = state
        .initial_tray_memory
        .lock()
        .ok()
        .and_then(|g| *g)
        .and_then(|m| m.private_working_set_bytes);
    let overlay_paint = state
        .last_overlay_result
        .lock()
        .ok()
        .and_then(|g| g.as_ref().and_then(|o| o.first_paint_ms));
    let idle_tray_cpu =
        post_settle_idle_cpu.or_else(|| state.idle_tray_cpu_percent.lock().ok().and_then(|g| *g));

    let evals = evaluate_targets(&TargetInputs {
        initial_tray_private_ws_bytes: initial_tray,
        after_close_private_ws_bytes: milestones.after_first_close_private_ws_bytes,
        webview2_shutdown_ms: milestones.max_webview2_shutdown_ms,
        idle_tray_cpu_percent: idle_tray_cpu,
        growth_10_to_50_bytes: milestones.growth_10_to_50_bytes,
        handle_delta_initial_to_end: milestones.handle_delta_initial_to_end,
        handle_delta_10_to_50: milestones.handle_delta_10_to_50,
        benchmark_completed_50: final_state == BenchmarkState::Completed && samples.len() >= 50,
        overlay_first_paint_ms: overlay_paint,
        installer_size_mb: None,
        launched_in_background: state.launched_in_background,
        benchmark_errors: Some(milestones.error_count),
    });

    if let Ok(mut rep) = state.benchmark_report.lock() {
        rep.state = final_state;
        rep.completed_cycles = samples.len() as u32;
        rep.finished_at_uptime_ms = Some(state.uptime_ms());
        rep.milestones = milestones;
        rep.samples = samples;
        rep.target_evaluations = evals;
    }

    state.log(
        "INFO",
        "benchmark",
        format!("آزمایش چرخه‌ای با وضعیت {:?} پایان یافت.", final_state),
    );

    // Release benchmark_running before reopening the dashboard so subsequent manual closes
    // are observed normally.
    drop(_running_guard);

    if !state.explicit_exit.load(Ordering::SeqCst) {
        let _ = open_or_focus_dashboard(app, Some("reports"));
        let final_report = state.snapshot_benchmark();
        let _ = app.emit("hf:benchmark-updated", &final_report);
    }
}

fn sleep_cancellable(state: &AppState, duration: Duration) {
    let start = Instant::now();
    while start.elapsed() < duration {
        if is_cancelled_or_exiting(state) {
            return;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

fn wait_for_window_and_webview_close(app: &AppHandle, timeout: Duration) -> TeardownWait {
    let start = Instant::now();
    let state = app.state::<AppState>();
    while start.elapsed() < timeout {
        if is_cancelled_or_exiting(&state) {
            return TeardownWait::Cancelled;
        }
        let win_gone = app.get_webview_window(MAIN_WINDOW_LABEL).is_none();
        let (_, wv2) = state.sample_metrics_tracking_wv2();
        // Strictly require `Some(0)` so a snapshot failure (`None`) can never register as a pass.
        if win_gone && wv2.process_count == Some(0) {
            return TeardownWait::Exited;
        }
        std::thread::sleep(Duration::from_millis(150));
    }
    TeardownWait::TimedOut
}
