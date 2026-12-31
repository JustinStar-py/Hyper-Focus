import { expect, test } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';

const SCREENSHOT_DIR = path.resolve(process.cwd(), 'test-results', 'screenshots');

test.beforeAll(() => {
  fs.mkdirSync(SCREENSHOT_DIR, { recursive: true });
});

async function snapSettled(page: import('@playwright/test').Page, fileName: string) {
  await page.waitForTimeout(260);
  await page.evaluate(async () => {
    await Promise.all(
      Array.from(document.images).map((img) => img.decode().catch(() => undefined)),
    );
  });
  await page.screenshot({
    path: path.join(SCREENSHOT_DIR, fileName),
    fullPage: true,
  });
}

test('renders Persian RTL v1.0.0 screens in dark and light themes cleanly', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 820 });
  await page.goto('/');

  await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
  await expect(page.locator('html')).toHaveAttribute('lang', 'fa');
  await expect(page.getByRole('heading', { name: 'هایپرفوکوس' })).toBeVisible();
  await expect(page.getByText('حالت پیش‌نمایش مرورگر (داده‌های نمایشی)')).toBeVisible();
  await expect(page.getByRole('heading', { name: /آمار تمرکز و پیشرفت/ })).toBeVisible();

  await snapSettled(page, '01-overview-dark-rtl.png');

  // Plans screen + open inline Plan Editor with App Picker & Website Blocking
  await page.getByRole('button', { name: /طرح‌های تمرکز/ }).click();
  await expect(page.getByText('خواب شبانه')).toBeVisible();
  await page.getByRole('button', { name: /ساخت طرح جدید/ }).click();
  await expect(page.getByRole('heading', { name: 'ساخت طرح تمرکز جدید' })).toBeVisible();
  await page.getByRole('button', { name: 'برنامه‌های منتخب' }).click();
  await expect(page.getByText('discord.exe').first()).toBeVisible();
  await expect(page.getByRole('button', { name: 'youtube.com' })).toBeVisible();
  await snapSettled(page, '02-plans-and-editor-rtl.png');

  // Timer screen
  await page.getByRole('button', { name: /تایمر تمرکز/ }).click();
  await expect(page.getByRole('heading', { name: 'تایمر تمرکز یک‌باره', exact: true })).toBeVisible();
  await snapSettled(page, '03-timer-rtl.png');

  // Settings screen (Auto-Start, Browser Bridge, Android↔Windows Sync) + Light Theme
  await page.getByRole('button', { name: /تنظیمات و ایمنی/ }).click();
  await expect(page.getByText(/همگام‌سازی آفلاین اندروید/)).toBeVisible();
  await page.getByRole('button', { name: /روشن روزانه/ }).click();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await snapSettled(page, '04-settings-light-rtl.png');

  // Switch back to Dark for Performance & Reports
  await page.getByRole('button', { name: /تاریک شبانه/ }).click();
  await page.getByRole('button', { name: /عملکرد و آزمایش‌ها/ }).click();
  await expect(page.getByRole('heading', { name: 'ارزیابی اهداف مهندسی' })).toBeVisible();
  await snapSettled(page, '05-performance-dark-rtl.png');

  await page.getByRole('button', { name: /گزارش‌ها و عیب‌یابی/ }).click();
  await expect(page.getByRole('heading', { name: /رویدادهای تشخیصی ماندگار/ })).toBeVisible();
  await snapSettled(page, '06-reports-rtl.png');
});
