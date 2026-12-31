use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::fmt;

/// Fixed UTC+03:30 offset for `Asia/Tehran` (Iran permanently abolished DST in September 2022).
/// Matches Android's `PolicyClock.zone = ZoneId.of("Asia/Tehran")` for all modern timestamps.
pub const TEHRAN_UTC_OFFSET_MINUTES: i64 = 210;
pub const TEHRAN_UTC_OFFSET_MS: i64 = TEHRAN_UTC_OFFSET_MINUTES * 60_000;
pub const DAY_MS: i64 = 86_400_000;
pub const DAY_MINUTES: i32 = 1_440;
pub const WEEK_MINUTES: i32 = 7 * DAY_MINUTES;

/// ISO-8601 day of week (`Monday = 1` .. `Sunday = 7`), matching `java.time.DayOfWeek.value`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum DayOfWeek {
    Monday = 1,
    Tuesday = 2,
    Wednesday = 3,
    Thursday = 4,
    Friday = 5,
    Saturday = 6,
    Sunday = 7,
}

impl DayOfWeek {
    pub const ALL: [DayOfWeek; 7] = [
        DayOfWeek::Monday,
        DayOfWeek::Tuesday,
        DayOfWeek::Wednesday,
        DayOfWeek::Thursday,
        DayOfWeek::Friday,
        DayOfWeek::Saturday,
        DayOfWeek::Sunday,
    ];

    pub fn from_iso(value: u8) -> Option<Self> {
        match value {
            1 => Some(Self::Monday),
            2 => Some(Self::Tuesday),
            3 => Some(Self::Wednesday),
            4 => Some(Self::Thursday),
            5 => Some(Self::Friday),
            6 => Some(Self::Saturday),
            7 => Some(Self::Sunday),
            _ => None,
        }
    }

    pub fn iso_value(self) -> u8 {
        self as u8
    }
}

impl Serialize for DayOfWeek {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_u8(self.iso_value())
    }
}

impl<'de> Deserialize<'de> for DayOfWeek {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let v = u8::deserialize(deserializer)?;
        DayOfWeek::from_iso(v).ok_or_else(|| serde::de::Error::custom("invalid ISO day of week"))
    }
}

/// Wall clock time of day (`00:00`..`23:59`) serialized as `"HH:MM"` matching `java.time.LocalTime`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct LocalTime {
    pub hour: u8,
    pub minute: u8,
}

impl LocalTime {
    pub fn new(hour: u8, minute: u8) -> Result<Self, String> {
        if hour > 23 || minute > 59 {
            return Err(format!("ساعت نامعتبر است: {hour:02}:{minute:02}"));
        }
        Ok(Self { hour, minute })
    }

    pub const fn from_hm_unchecked(hour: u8, minute: u8) -> Self {
        Self { hour, minute }
    }

    pub fn parse_hh_mm(raw: &str) -> Result<Self, String> {
        let trimmed = raw.trim();
        let mut parts = trimmed.split(':');
        let h_str = parts
            .next()
            .ok_or_else(|| "فرمت ساعت نامعتبر است.".to_string())?;
        let m_str = parts
            .next()
            .ok_or_else(|| "فرمت ساعت نامعتبر است.".to_string())?;
        // Allow optional :00 seconds suffix for compatibility with ISO LocalTime strings.
        if let Some(sec_str) = parts.next() {
            let sec: u8 = sec_str
                .parse()
                .map_err(|_| "ثانیه در ساعت نامعتبر است.".to_string())?;
            if sec > 59 || parts.next().is_some() {
                return Err("فرمت ساعت نامعتبر است.".to_string());
            }
        }
        let hour: u8 = h_str.parse().map_err(|_| "ساعت نامعتبر است.".to_string())?;
        let minute: u8 = m_str
            .parse()
            .map_err(|_| "دقیقه نامعتبر است.".to_string())?;
        Self::new(hour, minute)
    }

    pub fn minute_of_day(self) -> i32 {
        (self.hour as i32) * 60 + (self.minute as i32)
    }

    pub fn to_hh_mm(self) -> String {
        format!("{:02}:{:02}", self.hour, self.minute)
    }
}

impl fmt::Display for LocalTime {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:02}:{:02}", self.hour, self.minute)
    }
}

impl Serialize for LocalTime {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(&self.to_hh_mm())
    }
}

impl<'de> Deserialize<'de> for LocalTime {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let s = String::deserialize(deserializer)?;
        LocalTime::parse_hh_mm(&s).map_err(serde::de::Error::custom)
    }
}

/// Proleptic Gregorian civil date represented as days since Unix epoch (`1970-01-01 = 0`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct CivilDate {
    days_since_epoch: i64,
}

impl CivilDate {
    /// Howard Hinnant's exact `days_from_civil` algorithm.
    pub fn from_ymd(year: i32, month: u8, day: u8) -> Self {
        let y = (year as i64) - if month <= 2 { 1 } else { 0 };
        let era = if y >= 0 { y } else { y - 399 } / 400;
        let yoe = y - era * 400;
        let m = month as i64;
        let d = day as i64;
        let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d - 1;
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        Self {
            days_since_epoch: era * 146_097 + doe - 719_468,
        }
    }

    pub fn from_days_since_epoch(days: i64) -> Self {
        Self {
            days_since_epoch: days,
        }
    }

    pub fn days_since_epoch(self) -> i64 {
        self.days_since_epoch
    }

    /// Howard Hinnant's exact `civil_from_days` algorithm (`(year, month, day)`).
    pub fn to_ymd(self) -> (i32, u8, u8) {
        let z = self.days_since_epoch + 719_468;
        let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
        let doe = z - era * 146_097;
        let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
        let y = yoe + era * 400;
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        let mp = (5 * doy + 2) / 153;
        let d = doy - (153 * mp + 2) / 5 + 1;
        let m = if mp < 10 { mp + 3 } else { mp - 9 };
        let year = y + if m <= 2 { 1 } else { 0 };
        (year as i32, m as u8, d as u8)
    }

    pub fn plus_days(self, delta: i64) -> Self {
        Self {
            days_since_epoch: self.days_since_epoch + delta,
        }
    }

    /// ISO day of week (`1970-01-01` was Thursday = `4`).
    pub fn day_of_week(self) -> DayOfWeek {
        let zero_based_mon = (self.days_since_epoch + 3).rem_euclid(7) as u8;
        DayOfWeek::from_iso(zero_based_mon + 1).unwrap_or(DayOfWeek::Monday)
    }

    /// Convert `(self, time)` in `Asia/Tehran` (`UTC+03:30`) to UTC epoch milliseconds.
    pub fn at_time_tehran_epoch_ms(self, time: LocalTime) -> i64 {
        let local_ms = self.days_since_epoch * DAY_MS + (time.minute_of_day() as i64) * 60_000;
        local_ms - TEHRAN_UTC_OFFSET_MS
    }
}

/// Extract the `Asia/Tehran` civil date for a UTC epoch millisecond timestamp.
pub fn tehran_date_from_epoch_ms(epoch_ms: i64) -> CivilDate {
    let local_ms = epoch_ms + TEHRAN_UTC_OFFSET_MS;
    let days = local_ms.div_euclid(DAY_MS);
    CivilDate::from_days_since_epoch(days)
}

/// Format a UTC epoch millisecond timestamp as `"HH:MM"` in `Asia/Tehran` with Persian digits.
pub fn format_tehran_clock_fa(epoch_ms: i64) -> String {
    let local_ms = epoch_ms + TEHRAN_UTC_OFFSET_MS;
    let ms_of_day = local_ms.rem_euclid(DAY_MS);
    let total_min = (ms_of_day / 60_000) as u32;
    let hour = total_min / 60;
    let minute = total_min % 60;
    to_persian_digits(&format!("{hour:02}:{minute:02}"))
}

pub fn to_persian_digits(input: &str) -> String {
    input
        .chars()
        .map(|c| match c {
            '0' => '۰',
            '1' => '۱',
            '2' => '۲',
            '3' => '۳',
            '4' => '۴',
            '5' => '۵',
            '6' => '۶',
            '7' => '۷',
            '8' => '۸',
            '9' => '۹',
            other => other,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tehran_epoch_roundtrip_matches_known_iso_timestamps() {
        let mon = CivilDate::from_ymd(2026, 12, 7);
        assert_eq!(mon.to_ymd(), (2026, 12, 7));
        assert_eq!(mon.day_of_week(), DayOfWeek::Monday);
        assert_eq!(
            mon.at_time_tehran_epoch_ms(LocalTime::from_hm_unchecked(0, 0)),
            1_796_589_000_000
        );

        let sat = CivilDate::from_ymd(2026, 12, 12);
        assert_eq!(sat.day_of_week(), DayOfWeek::Saturday);
        assert_eq!(
            sat.at_time_tehran_epoch_ms(LocalTime::from_hm_unchecked(22, 30)),
            1_797_102_000_000
        );
        assert_eq!(tehran_date_from_epoch_ms(1_797_102_000_000), sat);
        assert_eq!(format_tehran_clock_fa(1_797_102_000_000), "۲۲:۳۰");

        let sun = CivilDate::from_ymd(2026, 12, 13);
        assert_eq!(sun.day_of_week(), DayOfWeek::Sunday);
        assert_eq!(
            sun.at_time_tehran_epoch_ms(LocalTime::from_hm_unchecked(5, 0)),
            1_797_125_400_000
        );
    }
}
