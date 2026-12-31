import { expect, test } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';

const SCREENSHOT_DIR = path.resolve(process.cwd(), 'test-results', 'screenshots');

test.beforeAll(() => {
  fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });
});

test('renders Persian RTL v0.2.0 screens in dark and light themes cleanly', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 820 });
  await page.goto('/');

  await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
  await expect(page.locator('html')).toHaveAttribute('lang', 'fa');
  await expect(page.getByRole('heading', { name: 'هایپرفوکوس' })).toBeVisible();
  await expect(page.getByText('حالت پیش‌نمایش مرورگر (داده‌های نمایشی)')).toBeVisible();

  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '01-overview-dark-rtl.png'),
    fullPage: true,
  });

  // Plans screen + open inline Plan Editor with App Picker
  await page.getByRole('button', { name: /طرح‌های تمرکز/ }).click();
  await expect(page.getByText('خواب شبانه')).toBeVisible();
  await page.getByRole('button', { name: /ساخت طرح جدید/ }).click();
  await expect(page.getByRole('heading', { name: 'ساخت طرح تمرکز جدید' })).toBeVisible();
  await page.getByRole('button', { name: 'برنامه‌های منتخب' }).click();
  await expect(page.getByText('discord.exe').first()).toBeVisible();
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '02-plans-and-editor-rtl.png'),
    fullPage: true,
  });

  // Timer screen
  await page.getByRole('button', { name: /تایمر تمرکز/ }).click();
  await expect(page.getByRole('heading', { name: 'تایمر تمرکز یک‌باره', exact: true })).toBeVisible();
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '03-timer-rtl.png'),
    fullPage: true,
  });

  // Settings screen + switch to Light Theme
  await page.getByRole('button', { name: /تنظیمات و ایمنی/ }).click();
  await page.getByRole('button', { name: /روشن روزانه/ }).click();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '04-settings-light-rtl.png'),
    fullPage: true,
  });

  // Switch back to Dark for Performance & Reports
  await page.getByRole('button', { name: /تاریک شبانه/ }).click();
  await page.getByRole('button', { name: /عملکرد و آزمایش‌ها/ }).click();
  await expect(page.getByRole('heading', { name: 'ارزیابی اهداف مهندسی' })).toBeVisible();
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '05-performance-dark-rtl.png'),
    fullPage: true,
  });

  await page.getByRole('button', { name: /گزارش‌ها و عیب‌یابی/ }).click();
  await expect(page.getByRole('heading', { name: /رویدادهای تشخیصی ماندگار/ })).toBeVisible();
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, '06-reports-rtl.png'),
    fullPage: true,
  });
});
