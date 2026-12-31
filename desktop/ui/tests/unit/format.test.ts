import { describe, expect, it } from 'vitest';
import {
  computeWindowSpanMinutes,
  dismissReasonLabel,
  formatCountdown,
  formatDaysSummary,
  formatDurationPersian,
  formatMb,
  formatSignedCount,
  formatSignedMb,
  formatTehranClock,
  formatUptime,
  planStateLabel,
  targetStatusLabel,
  toPersianDigits,
} from '../../src/lib/format';

describe('Persian formatting and schedule helpers', () => {
  it('converts ASCII digits to Persian digits', () => {
    expect(toPersianDigits('0123456789')).toBe('۰۱۲۳۴۵۶۷۸۹');
  });

  it('formats MB values and handles unavailable metrics honestly', () => {
    expect(formatMb(null)).toBe('در دسترس نیست');
    expect(formatMb(10 * 1024 * 1024)).toBe('۱۰.۰۰ مگابایت');
    expect(formatSignedMb(-2 * 1024 * 1024)).toBe('−۲.۰۰ مگابایت');
    expect(formatSignedCount(38)).toBe('+۳۸');
    expect(formatSignedCount(-2)).toBe('−۲');
  });

  it('formats uptime and countdown durations accurately', () => {
    expect(formatUptime(3661_000)).toBe('۰۱:۰۱:۰۱');
    expect(formatCountdown(90_000)).toBe('۰۱:۳۰');
    expect(formatCountdown(3665_000)).toBe('۰۱:۰۱:۰۵');
  });

  it('computes overnight spans and Asia/Tehran clock accurately', () => {
    expect(computeWindowSpanMinutes('23:00', '05:00')).toEqual({ minutes: 360, overnight: true });
    expect(computeWindowSpanMinutes('09:00', '12:30')).toEqual({ minutes: 210, overnight: false });
    expect(computeWindowSpanMinutes('23:00', '23:00')).toBeNull();
    expect(formatDurationPersian(360)).toBe('۶ ساعت');
    expect(formatDurationPersian(210)).toBe('۳ ساعت و ۳۰ دقیقه');
    expect(formatTehranClock(1797102000000)).toBe('۲۲:۳۰');
  });

  it('formats weekday summaries and status labels in Persian', () => {
    expect(formatDaysSummary([1, 2, 3, 4, 5, 6, 7])).toBe('همه روزها');
    expect(formatDaysSummary([4, 5])).toBe('پنجشنبه و جمعه');
    expect(formatDaysSummary([6, 7, 1, 2, 3])).toBe('شنبه تا چهارشنبه');
    expect(planStateLabel('GUARD')).toBe('در دوره گارد');
    expect(targetStatusLabel('untested')).toBe('آزمایش‌نشده');
    expect(dismissReasonLabel('system_close')).toBe('بستن سیستمی (Alt+F4)');
  });
});
