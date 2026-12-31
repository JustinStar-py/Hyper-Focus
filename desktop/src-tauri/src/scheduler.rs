use crate::state::AppState;
use crate::tray::sync_tray_tooltip;
use hyperfocus_win32::wall_time_ms;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;
use tauri::{AppHandle, Emitter, Manager};

const TIMER_CHECKPOINT_SLEEP_MS: u64 = 30_000;
const MIN_BOUNDARY_SLEEP_MS: u64 = 250;
const MAX_IDLE_BOUNDARY_SLEEP_MS: u64 = 30 * 60 * 1000;

#[derive(Default)]
struct SignalState {
    generation: u64,
    stopped: bool,
}

/// Event-driven next-boundary scheduler using a single parked OS thread (`Condvar`).
/// Uses 0% CPU when idle (no continuous polling loop) and wakes precisely at the next
/// schedule/guard/timer/pending-change boundary or whenever policy state mutates.
pub struct BoundaryScheduler {
    signal: Mutex<SignalState>,
    cvar: Condvar,
}

impl BoundaryScheduler {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            signal: Mutex::new(SignalState::default()),
            cvar: Condvar::new(),
        })
    }

    pub fn notify(&self) {
        if let Ok(mut guard) = self.signal.lock() {
            guard.generation = guard.generation.wrapping_add(1);
            self.cvar.notify_all();
        }
    }

    pub fn stop(&self) {
        if let Ok(mut guard) = self.signal.lock() {
            guard.stopped = true;
            guard.generation = guard.generation.wrapping_add(1);
            self.cvar.notify_all();
        }
    }

    pub fn start(self: &Arc<Self>, app: AppHandle) {
        let scheduler = Arc::clone(self);
        let _ = std::thread::Builder::new()
            .name("hf-policy-scheduler".to_string())
            .spawn(move || {
                scheduler.run_loop(app);
            });
    }

    fn run_loop(&self, app: AppHandle) {
        let mut last_gen = 0u64;
        loop {
            let state = app.state::<AppState>();
            if state.explicit_exit.load(Ordering::SeqCst) {
                return;
            }

            let mut overview = state.reconcile_policy("boundary");
            state
                .enforcer
                .sync_with_snapshot(&app, &overview.snapshot);
            overview.enforcement = state.enforcer.status();
            sync_tray_tooltip(&app, &overview);
            if state.dashboard_open.load(Ordering::SeqCst) {
                let _ = app.emit("hf:policy-updated", &overview);
            }

            let wait_duration = compute_wait_duration(
                overview.snapshot.next_boundary_epoch_ms,
                overview.snapshot.timer_active,
                wall_time_ms(),
            );

            let Ok(guard) = self.signal.lock() else {
                return;
            };
            if guard.stopped {
                return;
            }
            if guard.generation != last_gen {
                last_gen = guard.generation;
                continue;
            }

            match wait_duration {
                Some(dur) => {
                    let res = self.cvar.wait_timeout(guard, dur);
                    if let Ok((g, _)) = res {
                        if g.stopped {
                            return;
                        }
                        last_gen = g.generation;
                    } else {
                        return;
                    }
                }
                None => {
                    // No upcoming boundary and no active timer: park indefinitely with 0% CPU.
                    let res = self.cvar.wait(guard);
                    if let Ok(g) = res {
                        if g.stopped {
                            return;
                        }
                        last_gen = g.generation;
                    } else {
                        return;
                    }
                }
            }
        }
    }
}

fn compute_wait_duration(
    next_boundary_epoch_ms: Option<i64>,
    timer_active: bool,
    now_wall_ms: i64,
) -> Option<Duration> {
    let boundary_wait_ms = next_boundary_epoch_ms.map(|b| {
        let delta = b.saturating_sub(now_wall_ms).saturating_add(250);
        (delta.max(MIN_BOUNDARY_SLEEP_MS as i64) as u64).min(MAX_IDLE_BOUNDARY_SLEEP_MS)
    });

    match (boundary_wait_ms, timer_active) {
        (Some(ms), true) => Some(Duration::from_millis(ms.min(TIMER_CHECKPOINT_SLEEP_MS))),
        (Some(ms), false) => Some(Duration::from_millis(ms)),
        (None, true) => Some(Duration::from_millis(TIMER_CHECKPOINT_SLEEP_MS)),
        (None, false) => None,
    }
}
