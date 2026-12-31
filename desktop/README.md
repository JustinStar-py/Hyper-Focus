# Hyper Focus Desktop (`v0.1.0`)

Windows x64 desktop companion for **Hyper Focus**, built on the verified **Hybrid B+** architecture (**Rust + Tauri v2 + `windows-rs` + Svelte 5 + TypeScript + Native Win32 Focus Overlay**) with **zero local SDK requirements** (all builds, tests, lockfiles, and NSIS/Portable packages execute on GitHub Actions).

## Workspace Layout

- `desktop/crates/hyperfocus-core/` — Pure Rust (`#![forbid(unsafe_code)]`) domain engine with exact parity to Android (`WeeklyCoverage`, `PlanEngine`, `Loosening`, `OneShotTimer`, `DelayDeadline`, `ClockState`, `PolicyEnvelope` CRC32, `PolicyCoordinator`) plus diagnostics & benchmark analytics.
- `desktop/crates/hyperfocus-storage/` — Offline per-user atomic JSON persistence (`%LOCALAPPDATA%\HyperFocus`) with IEEE CRC32 verification, automatic backup restore (`policy_state.backup.json`), runtime state recovery, and bounded 50-entry diagnostic ring buffer.
- `desktop/crates/hyperfocus-win32/` — Isolated Win32 integrations (`GetTickCount64`, `SetWinEventHook`, `GetGuiResources`, isolated `--internal-save-dialog` helper, multi-monitor DPI-aware Persian RTL Native Win32 Focus Overlay).
- `desktop/src-tauri/` — Tauri v2 host, event-driven `Condvar` boundary scheduler (`0%` idle CPU), dynamic tray status, and WebView2 teardown-on-close lifecycle.
- `desktop/ui/` — Persian RTL Svelte 5 interface with Dark & Light themes, Reduced-Motion toggle, inline Plan Editor, persistent One-Shot Timer, Settings, and Diagnostics.
- `spec/vectors/` — Language-independent JSON conformance vectors shared with Android's domain rules.

## Running Locally (Zero SDK Needed)

Download artifacts from the latest green **Build Hyper Focus Desktop** workflow run on GitHub Actions:

1. **Windows App (`HyperFocus-Desktop-Portable-x64` or `HyperFocus-Desktop-Setup-x64`):**
   - Normal launch: `hyper-focus.exe`
   - Tray-only background launch (0 WebView2 processes at startup): `hyper-focus.exe --background`
   - Always verify `SHA256SUMS.txt` from `HyperFocus-Desktop-Checksums`.
2. **Browser UI Preview (`HyperFocus-Desktop-UI-Preview`):**
   - Run `node preview-server.mjs` and open `http://127.0.0.1:4173`.
   - Demonstration data only; mock adapter is strictly excluded from production Tauri bundles (enforced by CI).
