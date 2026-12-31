# Hyper Focus Desktop (`v1.0.0`)

Complete, offline-first Windows x64 digital wellbeing & strict focus application for **Hyper Focus**, built on the verified **Hybrid B+** architecture (**Rust + Tauri v2 + `windows-rs` + Svelte 5 + TypeScript + Native Win32 Strict Overlay + Manifest V3 Companion Browser Extension**) with **zero local SDK requirements** (all builds, tests, lockfiles, and packages execute on GitHub Actions).

## Workspace Layout

- `desktop/crates/hyperfocus-core/` — Pure Rust (`#![forbid(unsafe_code)]`) domain engine with exact parity to Android (`WeeklyCoverage`, `PlanEngine`, `Loosening`, `OneShotTimer`, `DelayDeadline`, `ClockState`, `PolicyEnvelope` CRC32, `PolicyCoordinator`), strict website-domain normalization & coverage rules, local 90-day `FocusAnalytics`, enforcement contracts, and diagnostics.
- `desktop/crates/hyperfocus-storage/` — Offline per-user atomic JSON persistence (`%LOCALAPPDATA%\HyperFocus`) with IEEE CRC32 verification, automatic backup restore (`policy_state.backup.json`), runtime/UI state recovery (`runtime_state.json`), 90-day local focus stats (`focus_stats.json`), and bounded 50-entry diagnostic ring buffer (`diag_ring.json`).
- `desktop/crates/hyperfocus-win32/` — Isolated Win32 integrations:
  - `enforcement_overlay.rs`: Persistent multi-monitor DPI-aware Persian RTL Win32 strict focus overlay (no close button, ignores `Esc`/`Alt+F4`, 500ms `HWND_TOPMOST` + exact monitor bounds re-assertion, auto-releases at deadline, always honors Windows shutdown/restart `WM_QUERYENDSESSION`).
  - `enforcement_hook.rs`: Dedicated always-on event-driven `SetWinEventHook` (`EVENT_SYSTEM_FOREGROUND` + `EVENT_SYSTEM_MINIMIZEEND`, `0%` idle CPU) + initial visible-window sweep minimizing all open windows of blocked executables.
  - `system_events.rs`: Hidden top-level `WS_OVERLAPPED` listener for `WM_TIMECHANGE` & `WM_POWERBROADCAST`.
  - `autostart.rs`: Per-user login Auto-Start via `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\HyperFocus.lnk` (`IShellLinkW` + `IPersistFile`, zero Registry edits, zero Admin privileges, locked against disabling during strict sessions).
  - `app_catalog.rs`: Zero-admin, zero-registry desktop app discovery (never reads window titles).
  - `file_dialog.rs`: Isolated out-of-process `--internal-save-dialog` and `--internal-open-dialog` helpers.
- `desktop/src-tauri/` — Tauri v2 host, `EnforcementEngine`, read-only localhost `BrowserBridgeServer` (`127.0.0.1:47921`, `0%` idle CPU), event-driven `Condvar` boundary scheduler, Tray quick strict timers (15/45/60m), strict Tray Exit lock, Android↔Windows CRC32 Policy Bundle Export/Import, and WebView2 teardown-on-close lifecycle.
- `desktop/browser-extension/` — Offline Manifest V3 companion extension for Chrome, Edge, and Brave (`declarativeNetRequest` dynamic redirect/block + Persian RTL nocturnal block page + manual offline fallback).
- `desktop/ui/` — Persian RTL Svelte 5 interface with Dark & Light themes, Reduced Motion, live App Picker, Website Blocking editor, 7-day Focus Analytics SVG chart, Auto-Start, Browser Bridge, Android↔Windows Policy Sync, and Diagnostics.
- `spec/vectors/` — Language-independent JSON conformance vectors shared with Android.

## Running Locally (Zero SDK Needed)

Download artifacts from the latest green **Build Hyper Focus Desktop** workflow run on GitHub Actions:

1. **Windows App (`HyperFocus-Desktop-Setup-x64` or `HyperFocus-Desktop-Portable-x64`):**
   - Normal launch: `hyper-focus.exe`
   - Tray-only background launch (0 WebView2 at startup): `hyper-focus.exe --background`
2. **Browser Extension (`HyperFocus-Browser-Extension-MV3`):**
   - Unzip and load unpacked via `chrome://extensions` (or `edge://extensions`) with Developer Mode enabled.
3. **Browser UI Preview (`HyperFocus-Desktop-UI-Preview`):**
   - Run `node preview-server.mjs` and open `http://127.0.0.1:4173`.
4. **Always verify `SHA256SUMS.txt` from `HyperFocus-Desktop-Checksums`.**
