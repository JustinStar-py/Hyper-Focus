use crate::time::{tehran_date_from_epoch_ms, CivilDate};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const MAX_ANALYTICS_DAYS: usize = 90;

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DailyFocusBucket {
    /// Tehran calendar date in `YYYY-MM-DD` format.
    pub date: String,
    pub focus_minutes: u32,
    pub completed_sessions: u32,
    pub blocked_attempts: u32,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FocusAnalytics {
    /// Strictly local aggregate counters (zero app titles, zero visited URLs, zero history logs).
    #[serde(default)]
    pub daily: BTreeMap<String, DailyFocusBucket>,
    #[serde(default)]
    pub total_focus_minutes: u64,
    #[serde(default)]
    pub total_completed_sessions: u64,
    #[serde(default)]
    pub total_blocked_attempts: u64,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FocusAnalyticsSummary {
    pub today_date: String,
    pub today_focus_minutes: u32,
    pub today_completed_sessions: u32,
    pub today_blocked_attempts: u32,
    pub total_focus_minutes: u64,
    pub total_completed_sessions: u64,
    pub total_blocked_attempts: u64,
    pub current_streak_days: u32,
    pub best_streak_days: u32,
    pub last_7_days: Vec<DailyFocusBucket>,
}

fn format_date(d: CivilDate) -> String {
    let (year, month, day) = d.to_ymd();
    format!("{year:04}-{month:02}-{day:02}")
}

impl FocusAnalytics {
    pub fn record_completed_session(&mut self, now_epoch_ms: i64, duration_minutes: u32) {
        let mins = duration_minutes.max(1);
        let key = format_date(tehran_date_from_epoch_ms(now_epoch_ms));
        let entry = self
            .daily
            .entry(key.clone())
            .or_insert_with(|| DailyFocusBucket {
                date: key,
                focus_minutes: 0,
                completed_sessions: 0,
                blocked_attempts: 0,
            });
        entry.focus_minutes = entry.focus_minutes.saturating_add(mins);
        entry.completed_sessions = entry.completed_sessions.saturating_add(1);
        self.total_focus_minutes = self.total_focus_minutes.saturating_add(mins as u64);
        self.total_completed_sessions = self.total_completed_sessions.saturating_add(1);
        self.prune_old_days();
    }

    pub fn record_blocked_attempt(&mut self, now_epoch_ms: i64) {
        let key = format_date(tehran_date_from_epoch_ms(now_epoch_ms));
        let entry = self
            .daily
            .entry(key.clone())
            .or_insert_with(|| DailyFocusBucket {
                date: key,
                focus_minutes: 0,
                completed_sessions: 0,
                blocked_attempts: 0,
            });
        entry.blocked_attempts = entry.blocked_attempts.saturating_add(1);
        self.total_blocked_attempts = self.total_blocked_attempts.saturating_add(1);
        self.prune_old_days();
    }

    fn prune_old_days(&mut self) {
        while self.daily.len() > MAX_ANALYTICS_DAYS {
            if let Some(oldest) = self.daily.keys().next().cloned() {
                self.daily.remove(&oldest);
            } else {
                break;
            }
        }
    }

    pub fn summarize(&self, now_epoch_ms: i64) -> FocusAnalyticsSummary {
        let today = tehran_date_from_epoch_ms(now_epoch_ms);
        let today_key = format_date(today);
        let today_bucket = self.daily.get(&today_key);

        let mut last_7_days = Vec::with_capacity(7);
        for offset in (-6i64)..=0 {
            let day = today.plus_days(offset);
            let key = format_date(day);
            let bucket = self
                .daily
                .get(&key)
                .cloned()
                .unwrap_or_else(|| DailyFocusBucket {
                    date: key,
                    focus_minutes: 0,
                    completed_sessions: 0,
                    blocked_attempts: 0,
                });
            last_7_days.push(bucket);
        }

        // Current consecutive-day streak ending today (or yesterday if today hasn't started yet).
        let has_focus = |d: CivilDate| {
            let key = format_date(d);
            self.daily.get(&key).is_some_and(|b| b.focus_minutes > 0)
        };
        let mut current_streak = 0u32;
        let mut cursor = if has_focus(today) {
            today
        } else {
            today.plus_days(-1)
        };
        while current_streak < MAX_ANALYTICS_DAYS as u32 && has_focus(cursor) {
            current_streak += 1;
            cursor = cursor.plus_days(-1);
        }

        // Best streak within retained window.
        let mut best_streak = current_streak;
        let mut running = 0u32;
        for offset in (-(MAX_ANALYTICS_DAYS as i64 - 1))..=0 {
            if has_focus(today.plus_days(offset)) {
                running += 1;
                best_streak = best_streak.max(running);
            } else {
                running = 0;
            }
        }

        FocusAnalyticsSummary {
            today_date: today_key,
            today_focus_minutes: today_bucket.map(|b| b.focus_minutes).unwrap_or(0),
            today_completed_sessions: today_bucket.map(|b| b.completed_sessions).unwrap_or(0),
            today_blocked_attempts: today_bucket.map(|b| b.blocked_attempts).unwrap_or(0),
            total_focus_minutes: self.total_focus_minutes,
            total_completed_sessions: self.total_completed_sessions,
            total_blocked_attempts: self.total_blocked_attempts,
            current_streak_days: current_streak,
            best_streak_days: best_streak,
            last_7_days,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::time::DAY_MS;

    #[test]
    fn analytics_tracks_streaks_and_prunes_to_90_days() {
        let mut stats = FocusAnalytics::default();
        let base_ms = 1_797_100_000_000i64; // Tehran civil date anchor

        stats.record_completed_session(base_ms - 2 * DAY_MS, 25);
        stats.record_completed_session(base_ms - DAY_MS, 45);
        stats.record_completed_session(base_ms, 30);
        stats.record_blocked_attempt(base_ms);
        stats.record_blocked_attempt(base_ms);

        let summary = stats.summarize(base_ms);
        assert_eq!(summary.today_focus_minutes, 30);
        assert_eq!(summary.today_completed_sessions, 1);
        assert_eq!(summary.today_blocked_attempts, 2);
        assert_eq!(summary.total_focus_minutes, 100);
        assert_eq!(summary.total_completed_sessions, 3);
        assert_eq!(summary.current_streak_days, 3);
        assert_eq!(summary.best_streak_days, 3);
        assert_eq!(summary.last_7_days.len(), 7);
        assert_eq!(summary.last_7_days[6].focus_minutes, 30);

        for day in 1..=110i64 {
            stats.record_blocked_attempt(base_ms + day * DAY_MS);
        }
        assert_eq!(stats.daily.len(), MAX_ANALYTICS_DAYS);
    }
}
