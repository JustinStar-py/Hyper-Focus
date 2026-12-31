# Hyper Focus Desktop Test Matrix (`v1.0.0`)

## 1. Automated CI Checks (`desktop-build.yml`)

| Suite | Runner | What Is Verified |
|---|---|---|
| `cargo fmt --all -- --check` | Linux & Windows | Consistent Rust formatting across all 4 crates |
| `cargo clippy --locked -- -D warnings` | Linux & Windows | Zero compiler or Clippy warnings across all crates (including Windows COM/Win32 modules) |
| `hyperfocus-core` unit + `conformance_vectors` | Linux & Windows | All 5 shared JSON specs (`weekly_coverage`, `plan_engine`, `loosening`, `timer_and_delay`, `clock_consistency`), 10,080-minute brute-force oracle, strict domain coverage, IEEE CRC32 tamper detection, 6-hour delayed loosening lifecycle, 90-day `FocusAnalytics` streak math, protected shell allowlist |
| `hyperfocus-storage` unit tests | Linux & Windows | Atomic write + CRC32 bit-flip corruption detection + automatic backup restore + runtime/timer/UI reload + `focus_stats.json` + 50-entry bounded diagnostic ring |
| `tsc` + `svelte-check` + `vitest` | Linux | TypeScript types, Svelte 5 templates, Persian formatters, `Asia/Tehran` clock/span helpers, preview mock adapter covering domains, autostart, browser bridge, analytics, and policy bundle sync |
| Production mock exclusion | Linux & Windows | Verifies `__HYPERFOCUS_PREVIEW_MOCK_ONLY__` is absent from `desktop/ui/dist/` |
| Playwright RTL screenshots | Linux (Chromium) | Captures 6 settled Persian RTL screenshots across Overview (with Win32 Enforcement + 7-day Focus Analytics chart), Plans + Plan Editor (with App Picker & Website Blocking), Timer, Settings (Auto-Start + Browser Bridge + Android↔Windows Sync in Light Theme), Performance (Dark Theme), and Reports |
| Packaging & Checksums | Windows x64 | Builds NSIS Setup (`1.0.0`), Portable ZIP (`1.0.0`), MV3 Browser Extension ZIP (`1.0.0`), and `SHA256SUMS.txt` |

## 2. Real Windows Device Verification Checklist (`v1.0.0`)

1. **Auto-Start at Login:** Enable Auto-Start in Settings; verify `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\HyperFocus.lnk` is created pointing to `hyper-focus.exe --background` (visible in Windows Settings → Startup Apps, zero Registry edits). Verify disabling is blocked while a strict timer is running.
2. **Tray Quick Strict Focus:** Right-click Tray → «تمرکز فوری سخت‌گیر (۱۵ دقیقه)» (or 1-minute timer from UI); verify instant multi-monitor strict Win32 overlay (no close button, `Esc`/`Alt+F4` ignored, 500ms topmost re-assertion, Tray Exit locked) and automatic release + `FocusAnalytics` increment on completion.
3. **App Block Multi-Window Sweep (`APP_LOCK`):** Open 2 windows of a test app (e.g. `notepad.exe`), activate an `APP_LOCK` plan containing `notepad.exe`; verify all open windows minimize immediately and refocusing any window minimizes it again.
4. **Companion Browser Extension (`MV3`):** Load `HyperFocus-Browser-Extension-1.0.0-mv3` unpacked in Chrome/Edge (`chrome://extensions`), verify popup shows **«متصل به دسکتاپ»**, verify Overview shows **«متصل به افزونه مرورگر»**, add `youtube.com` to an active plan, and open `youtube.com` to verify redirect to the offline Persian RTL block page with live release countdown.
5. **Android ↔ Windows Offline Sync:** Click «خروجی بسته طرح‌ها (Export)», verify CRC32 JSON saves via isolated dialog (zero memory bloat), then test «ورودی بسته طرح‌ها (Import)» cleanly when unlocked and verify import is refused during an active strict session.
6. **Memory & CPU Baseline:** Verify `hyper-focus.exe --background` stays ~`1–4 MB` Private WS and `0.00%` idle CPU with `EnforcementHook`, `SystemEventListener`, `BrowserBridgeServer`, and `BoundaryScheduler` all active.
