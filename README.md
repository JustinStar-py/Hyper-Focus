# Hyper Focus

![Build](https://github.com/JustinStar-py/Hyper-Focus/actions/workflows/night-guard-build.yml/badge.svg)

**Hyper Focus** is an Android self-control app: lock your phone or selected apps on a schedule, with strict mode, guard windows and a 6-hour loosening delay. No Device Owner, no root — it works through Android's accessibility service, notification policy and exact alarms.

[Download the latest release](https://github.com/JustinStar-py/Hyper-Focus/releases/latest)

## How it works

Create a plan under **Plans**. Each plan has its own days, hours, guard window, message muting and strictness. Times use Asia/Tehran. A Saturday 23:00–05:00 plan keeps running until 05:00 on Sunday.

### Setup

1. In **Settings**, check the accessibility connection, exact-alarm permission, notifications and battery status. The service only reads the package names of active windows (including floating windows and split screen) to detect open apps — it never reads or stores any on-screen text or content.
2. After reviewing the preview, turn on **Master protection**. Strict plans have a guard of at least 30 minutes. Tightening the rules applies immediately; any change that loosens strict coverage (compared exactly over the weekly intervals in the union of all strict plans) files a request that is applied after 6 hours, at the first moment outside guard, lock hours or execution — and can be cancelled until then.
3. A normal phone lock shows the focus screen. A strict phone lock re-locks the display when you open a non-essential app. App-lock plans only affect the apps you select. While sensitive protection is active (a strict plan is on, a timer is running, lock hours or the 30-minute guard before them, or a suspect clock), system Settings, Play Store and package installers are blocked on a best-effort basis (HOME first, then lock), while runtime permission and call-screening role dialogs requested by Hyper Focus itself remain usable.
4. The **Timer** is a one-shot strict lock for 1–120 minutes. It starts independently of master protection and has no in-app cancel button. A timer ending does not stop active plans. An emergency SMS goes through the default SMS app without needing the `SEND_SMS` permission.
5. Call rejection (with an optional allowance for a repeated call within 3 minutes) and muting message notifications are optional. Checking callers against contacts needs contacts permission. Muting messages needs Do-Not-Disturb access and Android 15+, and applies during lock hours, the timer and plans with muting on.

## Storage & troubleshooting

Plans, settings and pending requests are stored in an atomic file (`AtomicFile`) with a `CRC32` checksum and a backup in device-protected storage (Direct Boot). The last 50 diagnostic events are kept in a ring buffer and can be copied from Settings.

## Build

Built with JDK 17, Android SDK 36 and Gradle 8.13. GitHub Actions publishes the debug APK as the `night-guard-debug-apk` artifact (and `night-guard-release-apk` when the signing key is configured), plus a lint report. Application ID: `io.github.justinstar_py.focus`.

```sh
gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

The test APK is at `app/build/outputs/apk/debug/app-debug.apk`. Before daily use on a POCO C75, run the [device test scenarios](docs/TEST_MATRIX.md).
