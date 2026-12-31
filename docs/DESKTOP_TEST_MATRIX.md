# Hyper Focus Desktop Test Matrix (`v0.1.0`)

## 1. Automated CI Checks (`desktop-build.yml`)

| Suite | Runner | What Is Verified |
|---|---|---|
| `cargo fmt --all -- --check` | Linux & Windows | Consistent Rust formatting across all 4 crates |
| `cargo clippy --locked -- -D warnings` | Linux & Windows | Zero compiler or Clippy warnings |
| `hyperfocus-core` unit + `conformance_vectors` | Linux & Windows | All 5 shared JSON specs (`weekly_coverage`, `plan_engine`, `loosening`, `timer_and_delay`, `clock_consistency`), 10,080-minute brute-force oracle, IEEE CRC32 tamper detection, 6-hour delayed loosening lifecycle |
| `hyperfocus-storage` unit tests | Linux & Windows | Atomic write + CRC32 bit-flip corruption detection + automatic backup restore + runtime/timer reload + 50-entry bounded diagnostic ring |
| `tsc` + `svelte-check` + `vitest` | Linux | TypeScript types, Svelte 5 templates, Persian formatters, `Asia/Tehran` clock/span helpers, preview mock adapter |
| Production mock exclusion | Linux & Windows | Verifies `__HYPERFOCUS_PREVIEW_MOCK_ONLY__` is absent from `desktop/ui/dist/` |
| Playwright RTL screenshots | Linux (Chromium) | Captures 6 Persian RTL screenshots across Overview, Plans + Plan Editor, Timer, Settings (Light Theme), Performance (Dark Theme), and Reports |

## 2. Real Windows Device Verification Checklist (`v0.1.0`)

1. Launch `hyper-focus.exe --background`; verify Tray starts with 0 `msedgewebview2.exe` processes and tooltip updates.
2. Create a strict overnight plan (e.g., `23:00–05:00`, guard 30m) + an app plan (`discord.exe`); exit cleanly via «خروج کامل», relaunch, and confirm plans reload from `%LOCALAPPDATA%\HyperFocus\policy_state.json`.
3. Modify a character in `policy_state.json` (after saving a second plan so backup exists); relaunch and confirm CRC32 detects corruption and restores automatically from `policy_state.backup.json` with a diagnostic banner.
4. Request disabling/deleting a strict plan while master is enabled; confirm a 6-hour pending request appears and «لغو درخواست» cancels it immediately.
5. Start a 1–5 minute one-shot timer; close the dashboard (verifying WebView2 exits), wait, reopen, and verify the countdown persisted across close/reopen and across full exit/relaunch.
6. Toggle Dark ↔ Light theme and Reduced Motion; confirm persistence across dashboard destroy/recreate.
7. Trigger Native Win32 Focus Overlay and dismiss via `Esc`, Close Button, `Alt+F4`, and 5s timeout.
