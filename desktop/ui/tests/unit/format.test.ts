import { describe, expect, it } from 'vitest';
import {
  formatCount,
  formatMb,
  formatMs,
  formatPercent,
  formatSignedMb,
  formatUptime,
  targetStatusLabel,
  toPersianDigits,
} from '../../src/lib/format';

describe('Persian formatting helpers', () => {
  it('converts ASCII digits to Persian digits', () => {
    expect(toPersianDigits('0123456789')).toBe('۰۱۲۳۴۵۶۷۸۹');
    expect(toPersianDigits('14.25')).toBe('۱۴.۲۵');
  });

  it('formats bytes cleanly and reports missing values honestly', () => {
    expect(formatMb(10 * 1024 * 1024)).toBe('۱۰.۰۰ مگابایت');
    expect(formatMb(null)).toBe('در دسترس نیست');
    expect(formatSignedMb(2 * 1024 * 1024)).toBe('+۲.۰۰ مگابایت');
    expect(formatSignedMb(-1 * 1024 * 1024)).toBe('−۱.۰۰ مگابایت');
  });

  it('formats latency, percentages, counts, and uptime', () => {
    expect(formatMs(12.34)).toBe('۱۲.۳ میلی‌ثانیه');
    expect(formatMs(null)).toBe('ثبت نشده');
    expect(formatPercent(0.05)).toBe('۰.۰۵٪');
    expect(formatCount(5)).toBe('۵');
    expect(formatUptime(3_661_000)).toBe('۰۱:۰۱:۰۱');
  });

  it('maps target statuses to unambiguous Persian labels', () => {
    expect(targetStatusLabel('pass')).toBe('در محدوده هدف');
    expect(targetStatusLabel('fail')).toBe('خارج از محدوده هدف');
    expect(targetStatusLabel('untested')).toBe('آزمایش‌نشده');
    expect(targetStatusLabel('unavailable')).toBe('در دسترس نیست');
  });
});
