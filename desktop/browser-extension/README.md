# Hyper Focus — Companion Browser Extension (Manifest V3)

Offline Manifest V3 companion extension for **Google Chrome**, **Microsoft Edge**, and **Brave** that syncs locally with **Hyper Focus Desktop (`127.0.0.1:47921`)** to block distracting websites during focus plans using Chrome's native `declarativeNetRequest` API.

## Privacy Guarantees

- **Zero external network requests** (communicates strictly with `http://127.0.0.1:47921/v1/status` on localhost).
- **Zero browsing history collection, zero tab URL telemetry, zero remote scripts.**

## How to Install (Unpacked)

1. Open `chrome://extensions` (or `edge://extensions` / `brave://extensions`).
2. Enable **Developer mode** (حالت توسعه‌دهنده).
3. Click **Load unpacked** (بارگذاری بسته بازشده) and select this folder (`HyperFocus-Browser-Extension-MV3`).
4. Ensure **پل محلی افزونه مرورگر (`127.0.0.1:47921`)** is enabled inside Hyper Focus Desktop → Settings.
