import fs from 'node:fs';
import path from 'node:path';
import { expect, test } from '@playwright/test';

const screenshotsDir = path.resolve(process.cwd(), 'test-results/screenshots');

test.beforeAll(() => {
  fs.mkdirSync(screenshotsDir, { recursive: true });
});

test('renders Persian RTL dashboard and captures review screenshots', async ({ page }) => {
  await page.goto('/');

  await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
  await expect(page.locator('html')).toHaveAttribute('lang', 'fa');
  await expect(page.getByRole('heading', { name: 'هایپرفوکوس' })).toBeVisible();
  await expect(page.getByText('حالت پیش‌نمایش مرورگر (داده‌های نمایشی)')).toBeVisible();

  await page.screenshot({
    path: path.join(screenshotsDir, '01-status-desktop-rtl.png'),
    fullPage: true,
  });

  await page.getByRole('button', { name: 'عملکرد و منابع' }).click();
  await expect(page.getByText('ارزیابی اهداف مهندسی نسخه ۰.۰.۱')).toBeVisible();
  await page.screenshot({
    path: path.join(screenshotsDir, '02-performance-targets-rtl.png'),
    fullPage: true,
  });

  await page.getByRole('button', { name: 'آزمایش‌های بومی' }).click();
  await expect(page.getByText('آزمایش صفحه تمرکز بومی')).toBeVisible();
  await page.screenshot({
    path: path.join(screenshotsDir, '03-experiments-rtl.png'),
    fullPage: true,
  });

  await page.getByRole('button', { name: 'گزارش‌ها و عیب‌یابی' }).click();
  await expect(page.getByText('خروجی گزارش و ابزار عیب‌یابی')).toBeVisible();
  await page.screenshot({
    path: path.join(screenshotsDir, '04-reports-diagnostics-rtl.png'),
    fullPage: true,
  });

  // Compact desktop viewport verification
  await page.setViewportSize({ width: 900, height: 700 });
  await page.getByRole('button', { name: 'وضعیت برنامه' }).click();
  await page.screenshot({
    path: path.join(screenshotsDir, '05-compact-900x700-rtl.png'),
    fullPage: true,
  });
});
