use crate::plan::Plan;
use crate::time::{DayOfWeek, LocalTime, DAY_MINUTES, WEEK_MINUTES};
use std::collections::BTreeSet;

/// Half-open minute interval `[start, end)` inside the 10,080-minute week circle
/// (`Monday 00:00 = 0` .. `Sunday 23:59 = 10,079`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct MinuteInterval {
    pub start: i32,
    pub end: i32,
}

impl MinuteInterval {
    pub fn new(start: i32, end: i32) -> Result<Self, String> {
        if !(0..WEEK_MINUTES).contains(&start) || !((start + 1)..=WEEK_MINUTES).contains(&end) {
            return Err(format!("Invalid minute interval [{start}, {end})"));
        }
        Ok(Self { start, end })
    }
}

/// Normalized (sorted, disjoint, non-adjacent) union of half-open minute intervals `[start, end)`.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct WeeklyIntervalSet {
    intervals: Vec<MinuteInterval>,
}

impl WeeklyIntervalSet {
    pub fn empty() -> Self {
        Self {
            intervals: Vec::new(),
        }
    }

    pub fn intervals(&self) -> &[MinuteInterval] {
        &self.intervals
    }

    pub fn is_empty(&self) -> bool {
        self.intervals.is_empty()
    }

    pub fn total_minutes(&self) -> i32 {
        self.intervals.iter().map(|iv| iv.end - iv.start).sum()
    }

    /// Exact O(n + m) two-pointer subset check: true iff every minute in `other` is covered by `self`.
    pub fn contains_all(&self, other: &WeeklyIntervalSet) -> bool {
        if other.intervals.is_empty() {
            return true;
        }
        if self.intervals.is_empty() {
            return false;
        }
        let mut i = 0usize;
        let mine = &self.intervals;
        for req in &other.intervals {
            while i < mine.len() && mine[i].end <= req.start {
                i += 1;
            }
            if i >= mine.len() {
                return false;
            }
            let cur = mine[i];
            if cur.start > req.start || cur.end < req.end {
                return false;
            }
        }
        true
    }

    /// Exact point query for minute-of-week `m` in `0..10_080` using binary search.
    pub fn contains_minute(&self, minute_of_week: i32) -> bool {
        let mut lo = 0isize;
        let mut hi = (self.intervals.len() as isize) - 1;
        while lo <= hi {
            let mid = ((lo + hi) / 2) as usize;
            let iv = self.intervals[mid];
            if minute_of_week < iv.start {
                hi = (mid as isize) - 1;
            } else if minute_of_week >= iv.end {
                lo = (mid as isize) + 1;
            } else {
                return true;
            }
        }
        false
    }

    pub fn union(&self, other: &WeeklyIntervalSet) -> WeeklyIntervalSet {
        if self.is_empty() {
            return other.clone();
        }
        if other.is_empty() {
            return self.clone();
        }
        let mut combined = Vec::with_capacity(self.intervals.len() + other.intervals.len());
        combined.extend_from_slice(&self.intervals);
        combined.extend_from_slice(&other.intervals);
        Self::merge(combined)
    }

    /// Sweep-line O(n log n) merge of arbitrary intervals into a canonical disjoint non-adjacent set.
    pub fn merge(mut raw: Vec<MinuteInterval>) -> WeeklyIntervalSet {
        if raw.is_empty() {
            return Self::empty();
        }
        raw.sort();
        let mut merged = Vec::with_capacity(raw.len());
        let mut cur_start = raw[0].start;
        let mut cur_end = raw[0].end;
        for next in raw.into_iter().skip(1) {
            if next.start <= cur_end {
                if next.end > cur_end {
                    cur_end = next.end;
                }
            } else {
                merged.push(MinuteInterval {
                    start: cur_start,
                    end: cur_end,
                });
                cur_start = next.start;
                cur_end = next.end;
            }
        }
        merged.push(MinuteInterval {
            start: cur_start,
            end: cur_end,
        });
        WeeklyIntervalSet { intervals: merged }
    }
}

pub struct WeeklyCoverage;

impl WeeklyCoverage {
    pub fn span_minutes(start: LocalTime, end: LocalTime) -> i32 {
        let d = (end.minute_of_day() - start.minute_of_day()).rem_euclid(DAY_MINUTES);
        if d == 0 {
            DAY_MINUTES
        } else {
            d
        }
    }

    fn add_wrapped(out: &mut Vec<MinuteInterval>, start_min: i32, end_min: i32) {
        let len = end_min - start_min;
        if len <= 0 {
            return;
        }
        if len >= WEEK_MINUTES {
            out.push(MinuteInterval {
                start: 0,
                end: WEEK_MINUTES,
            });
            return;
        }
        let norm_start = start_min.rem_euclid(WEEK_MINUTES);
        let norm_end = norm_start + len;
        if norm_end <= WEEK_MINUTES {
            out.push(MinuteInterval {
                start: norm_start,
                end: norm_end,
            });
        } else {
            out.push(MinuteInterval {
                start: norm_start,
                end: WEEK_MINUTES,
            });
            out.push(MinuteInterval {
                start: 0,
                end: norm_end - WEEK_MINUTES,
            });
        }
    }

    pub fn window_intervals(
        days: &BTreeSet<DayOfWeek>,
        start: LocalTime,
        end: LocalTime,
        guard_minutes: i32,
    ) -> WeeklyIntervalSet {
        if days.is_empty() || start == end {
            return WeeklyIntervalSet::empty();
        }
        let span = Self::span_minutes(start, end);
        let start_of_day = start.minute_of_day();
        let lead = guard_minutes.max(0);
        let mut raw = Vec::with_capacity(days.len() * 2);
        for &day in days {
            let day_offset = ((day.iso_value() as i32) - 1) * DAY_MINUTES;
            let s = day_offset + start_of_day - lead;
            let e = day_offset + start_of_day + span;
            Self::add_wrapped(&mut raw, s, e);
        }
        WeeklyIntervalSet::merge(raw)
    }

    pub fn daily_active(start: LocalTime, end: LocalTime) -> WeeklyIntervalSet {
        let all: BTreeSet<DayOfWeek> = DayOfWeek::ALL.into_iter().collect();
        Self::window_intervals(&all, start, end, 0)
    }

    pub fn daily_protected(
        start: LocalTime,
        end: LocalTime,
        guard_minutes: i32,
    ) -> WeeklyIntervalSet {
        let all: BTreeSet<DayOfWeek> = DayOfWeek::ALL.into_iter().collect();
        Self::window_intervals(&all, start, end, guard_minutes)
    }

    pub fn plan_active(plan: &Plan) -> WeeklyIntervalSet {
        if !plan.enabled {
            WeeklyIntervalSet::empty()
        } else {
            Self::window_intervals(&plan.days, plan.start_time, plan.end_time, 0)
        }
    }

    /// Guard union Active: every minute where loosening/editing is blocked by this plan.
    pub fn plan_protected(plan: &Plan) -> WeeklyIntervalSet {
        if !plan.enabled {
            WeeklyIntervalSet::empty()
        } else {
            Self::window_intervals(
                &plan.days,
                plan.start_time,
                plan.end_time,
                plan.guard_minutes,
            )
        }
    }

    pub fn union_active<'a>(plans: impl IntoIterator<Item = &'a Plan>) -> WeeklyIntervalSet {
        let mut raw = Vec::new();
        for plan in plans {
            if !plan.enabled {
                continue;
            }
            raw.extend_from_slice(Self::plan_active(plan).intervals());
        }
        WeeklyIntervalSet::merge(raw)
    }

    pub fn union_protected<'a>(plans: impl IntoIterator<Item = &'a Plan>) -> WeeklyIntervalSet {
        let mut raw = Vec::new();
        for plan in plans {
            if !plan.enabled {
                continue;
            }
            raw.extend_from_slice(Self::plan_protected(plan).intervals());
        }
        WeeklyIntervalSet::merge(raw)
    }
}
