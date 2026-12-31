#[cfg(windows)]
use hyperfocus_core::is_protected_windows_executable;
use hyperfocus_core::{AppCandidateSource, DesktopAppCandidate};
use std::collections::BTreeMap;

fn humanize_exe(exe_lower: &str) -> String {
    let stem = exe_lower.strip_suffix(".exe").unwrap_or(exe_lower);
    let mut chars = stem.chars();
    match chars.next() {
        Some(first) => format!("{}{}", first.to_uppercase(), chars.as_str()),
        None => exe_lower.to_string(),
    }
}

#[cfg(windows)]
fn is_installer_or_helper(exe_lower: &str) -> bool {
    exe_lower.starts_with("unins")
        || exe_lower.starts_with("setup")
        || exe_lower.starts_with("update")
        || exe_lower.contains("updater")
        || exe_lower.contains("crashpad")
        || exe_lower.contains("crashhandler")
        || exe_lower.contains("squirrel")
        || exe_lower.contains("elevat")
        || exe_lower.contains("helper")
        || exe_lower.contains("service")
}

fn suggested_common_apps() -> [(&'static str, &'static str); 12] {
    [
        ("discord.exe", "Discord"),
        ("telegram.exe", "Telegram"),
        ("steam.exe", "Steam"),
        ("chrome.exe", "Google Chrome"),
        ("msedge.exe", "Microsoft Edge"),
        ("firefox.exe", "Firefox"),
        ("brave.exe", "Brave Browser"),
        ("spotify.exe", "Spotify"),
        ("whatsapp.exe", "WhatsApp"),
        ("epicgameslauncher.exe", "Epic Games"),
        ("vlc.exe", "VLC Media Player"),
        ("obs64.exe", "OBS Studio"),
    ]
}

#[cfg(windows)]
fn collect_running_desktop_apps() -> Vec<String> {
    use hyperfocus_core::sanitize_executable_name;
    use std::collections::BTreeSet;
    use windows::core::{BOOL, PWSTR};
    use windows::Win32::Foundation::{CloseHandle, HANDLE, HWND, LPARAM};
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows::Win32::UI::WindowsAndMessaging::{
        EnumWindows, GetWindowThreadProcessId, IsWindowVisible,
    };

    struct OwnedHandle(HANDLE);
    impl Drop for OwnedHandle {
        fn drop(&mut self) {
            if !self.0.is_invalid() {
                // SAFETY: Owned exclusively by this guard.
                let _ = unsafe { CloseHandle(self.0) };
            }
        }
    }

    unsafe extern "system" fn enum_proc(hwnd: HWND, lparam: LPARAM) -> BOOL {
        if !IsWindowVisible(hwnd).as_bool() {
            return BOOL(1);
        }
        let pids = &mut *(lparam.0 as *mut BTreeSet<u32>);
        let mut pid = 0u32;
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid != 0 {
            pids.insert(pid);
        }
        BOOL(1)
    }

    let mut pids = BTreeSet::<u32>::new();
    // SAFETY: Synchronous EnumWindows over top-level visible windows (no window titles read).
    let _ = unsafe {
        EnumWindows(
            Some(enum_proc),
            LPARAM(&mut pids as *mut BTreeSet<u32> as isize),
        )
    };

    let mut found = BTreeSet::<String>::new();
    for pid in pids {
        // SAFETY: Read-only limited query access.
        let h = match unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) } {
            Ok(handle) => handle,
            Err(_) => continue,
        };
        let _guard = OwnedHandle(h);
        let mut buf = vec![0u16; 512];
        let mut len = buf.len() as u32;
        // SAFETY: Valid writable UTF-16 buffer.
        if unsafe {
            QueryFullProcessImageNameW(h, PROCESS_NAME_WIN32, PWSTR(buf.as_mut_ptr()), &mut len)
        }
        .is_ok()
        {
            let raw = String::from_utf16_lossy(&buf[..len as usize]);
            let exe = sanitize_executable_name(&raw).to_ascii_lowercase();
            if exe.ends_with(".exe")
                && !is_protected_windows_executable(&exe)
                && !is_installer_or_helper(&exe)
            {
                found.insert(exe);
            }
        }
    }
    found.into_iter().collect()
}

#[cfg(not(windows))]
fn collect_running_desktop_apps() -> Vec<String> {
    Vec::new()
}

#[cfg(windows)]
fn collect_local_installed_apps() -> Vec<String> {
    use std::collections::BTreeSet;
    use std::fs;
    use std::path::PathBuf;

    let mut roots = Vec::new();
    if let Ok(local) = std::env::var("LOCALAPPDATA") {
        let p = PathBuf::from(&local).join("Programs");
        if p.is_dir() {
            roots.push(p);
        }
        let discord = PathBuf::from(&local).join("Discord");
        if discord.is_dir() {
            roots.push(discord);
        }
    }
    if let Ok(roaming) = std::env::var("APPDATA") {
        let tg = PathBuf::from(&roaming).join("Telegram Desktop");
        if tg.is_dir() {
            roots.push(tg);
        }
    }

    let mut found = BTreeSet::<String>::new();
    for root in roots {
        let Ok(level1) = fs::read_dir(&root) else {
            continue;
        };
        for entry in level1.flatten().take(80) {
            let path = entry.path();
            if path.is_file() {
                if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
                    let lower = name.to_ascii_lowercase();
                    if lower.ends_with(".exe")
                        && !is_protected_windows_executable(&lower)
                        && !is_installer_or_helper(&lower)
                    {
                        found.insert(lower);
                    }
                }
            } else if path.is_dir() {
                if let Ok(level2) = fs::read_dir(&path) {
                    for sub in level2.flatten().take(40) {
                        let sp = sub.path();
                        if sp.is_file() {
                            if let Some(name) = sp.file_name().and_then(|n| n.to_str()) {
                                let lower = name.to_ascii_lowercase();
                                if lower.ends_with(".exe")
                                    && !is_protected_windows_executable(&lower)
                                    && !is_installer_or_helper(&lower)
                                {
                                    found.insert(lower);
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    found.into_iter().collect()
}

#[cfg(not(windows))]
fn collect_local_installed_apps() -> Vec<String> {
    Vec::new()
}

/// Discovers blockable desktop applications without admin rights, registry access, or window titles.
/// Ordered: currently running desktop apps first, then per-user installed apps, then common presets.
pub fn discover_desktop_apps() -> Vec<DesktopAppCandidate> {
    let mut map: BTreeMap<String, DesktopAppCandidate> = BTreeMap::new();

    for (exe, label) in suggested_common_apps() {
        map.insert(
            exe.to_string(),
            DesktopAppCandidate {
                executable_name: exe.to_string(),
                display_label: label.to_string(),
                source: AppCandidateSource::Suggested,
            },
        );
    }

    for exe in collect_local_installed_apps() {
        map.entry(exe.clone())
            .and_modify(|item| item.source = AppCandidateSource::Installed)
            .or_insert_with(|| DesktopAppCandidate {
                display_label: humanize_exe(&exe),
                executable_name: exe,
                source: AppCandidateSource::Installed,
            });
    }

    for exe in collect_running_desktop_apps() {
        map.entry(exe.clone())
            .and_modify(|item| item.source = AppCandidateSource::Running)
            .or_insert_with(|| DesktopAppCandidate {
                display_label: humanize_exe(&exe),
                executable_name: exe,
                source: AppCandidateSource::Running,
            });
    }

    let mut list: Vec<DesktopAppCandidate> = map.into_values().collect();
    list.sort_by(|a, b| {
        let rank = |s: AppCandidateSource| match s {
            AppCandidateSource::Running => 0,
            AppCandidateSource::Installed => 1,
            AppCandidateSource::Suggested => 2,
        };
        rank(a.source)
            .cmp(&rank(b.source))
            .then_with(|| a.executable_name.cmp(&b.executable_name))
    });
    list
}
