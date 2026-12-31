use hyperfocus_core::ClockReading;
use std::time::{SystemTime, UNIX_EPOCH};

/// Current UTC wall-clock timestamp in epoch milliseconds.
pub fn wall_time_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(windows)]
mod imp {
    use windows::Win32::System::SystemInformation::GetTickCount64;

    /// Monotonic milliseconds since Windows boot (includes sleep & hibernation time),
    /// matching Android's `SystemClock.elapsedRealtime()` semantics.
    pub fn monotonic_elapsed_ms() -> i64 {
        // SAFETY: `GetTickCount64` takes no parameters and always returns a valid u64 tick count.
        (unsafe { GetTickCount64() }) as i64
    }
}

#[cfg(not(windows))]
mod imp {
    use std::sync::OnceLock;
    use std::time::Instant;

    static EPOCH: OnceLock<Instant> = OnceLock::new();

    pub fn monotonic_elapsed_ms() -> i64 {
        let base = EPOCH.get_or_init(Instant::now);
        base.elapsed().as_millis() as i64
    }
}

pub use imp::monotonic_elapsed_ms;

/// Captures a consistent `(wall_ms, elapsed_ms)` reading for `PolicyCoordinator`.
/// On Windows, `boot_id` is `-1` (Windows does not expose a wall-independent unprivileged boot
/// counter; same-boot detection relies on `GetTickCount64()` monotonicity).
pub fn current_clock_reading() -> ClockReading {
    ClockReading {
        wall_ms: wall_time_ms(),
        elapsed_ms: monotonic_elapsed_ms(),
        boot_id: -1,
        network_delta_ms: None,
    }
}
