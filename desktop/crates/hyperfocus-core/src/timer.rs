use serde::{Deserialize, Serialize};

/// Millisecond values for a strict one-shot focus timer.
/// A boot change invalidates the old elapsed-realtime deadline.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OneShotTimer {
    pub wall_end: i64,
    pub elapsed_end: i64,
    pub checkpoint: i64,
    pub boot: i64,
    pub saved_remaining: i64,
    pub duration: i64,
}

impl OneShotTimer {
    pub fn start(wall_ms: i64, elapsed_ms: i64, boot: i64, duration_ms: i64) -> Self {
        let clamped_dur = duration_ms.max(0);
        Self {
            wall_end: wall_ms.saturating_add(clamped_dur),
            elapsed_end: elapsed_ms.saturating_add(clamped_dur),
            checkpoint: elapsed_ms,
            boot,
            saved_remaining: clamped_dur,
            duration: clamped_dur,
        }
    }

    pub fn same_boot(&self, boot_count: i64, elapsed: i64) -> bool {
        let boot_matches = if self.boot < 0 || boot_count < 0 {
            true
        } else {
            self.boot == boot_count
        };
        boot_matches && elapsed >= self.checkpoint
    }

    /// Exact port of Android `OneShotTimer.remaining()`.
    pub fn remaining(&self, wall: i64, elapsed: i64, boot_count: i64, suspect: bool) -> i64 {
        let total = self.duration.max(0);
        let limit = if self.saved_remaining < 0 {
            total
        } else {
            self.saved_remaining.clamp(0, total)
        };
        let raw = if self.same_boot(boot_count, elapsed) {
            self.elapsed_end.saturating_sub(elapsed)
        } else if suspect {
            limit.saturating_sub(elapsed)
        } else {
            self.wall_end.saturating_sub(wall)
        };
        raw.clamp(0, limit)
    }
}

/// One consistent reading of every clock input the delay logic needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DelayClock {
    pub wall_ms: i64,
    pub elapsed_ms: i64,
    pub boot: i64,
    pub suspect: bool,
}

/// Deadline of a 6-hour delayed loosening change.
/// Same boot: monotonic elapsed time decides (wall clock changes cannot shorten the wait).
/// Different boot: wall clock decides only when trustworthy; suspect clock stays fail-closed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DelayDeadline {
    pub due_wall: i64,
    pub due_elapsed: i64,
    pub created_elapsed: i64,
    pub boot: i64,
    pub delay_ms: i64,
}

impl DelayDeadline {
    pub fn start(c: DelayClock, delay_ms: i64) -> Self {
        Self {
            due_wall: c.wall_ms.saturating_add(delay_ms),
            due_elapsed: c.elapsed_ms.saturating_add(delay_ms),
            created_elapsed: c.elapsed_ms,
            boot: c.boot,
            delay_ms,
        }
    }

    pub fn same_boot(&self, c: DelayClock) -> bool {
        let boot_matches = if self.boot < 0 || c.boot < 0 {
            true
        } else {
            self.boot == c.boot
        };
        boot_matches && c.elapsed_ms >= self.created_elapsed
    }

    pub fn is_due(&self, c: DelayClock) -> bool {
        if self.same_boot(c) {
            c.elapsed_ms >= self.due_elapsed
        } else if c.suspect {
            false
        } else {
            c.wall_ms >= self.due_wall
        }
    }

    /// For UI display and wake scheduling.
    pub fn remaining_ms(&self, c: DelayClock) -> i64 {
        let left = if self.same_boot(c) {
            self.due_elapsed.saturating_sub(c.elapsed_ms)
        } else {
            self.due_wall.saturating_sub(c.wall_ms)
        };
        left.clamp(0, self.delay_ms.max(0))
    }
}
