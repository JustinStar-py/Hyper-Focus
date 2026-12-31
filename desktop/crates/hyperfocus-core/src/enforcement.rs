use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AppCandidateSource {
    Running,
    Installed,
    Suggested,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopAppCandidate {
    /// Lowercase sanitized executable filename (e.g. `discord.exe`).
    pub executable_name: String,
    /// Human-friendly display label derived from filename (never window titles).
    pub display_label: String,
    pub source: AppCandidateSource,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EnforcementMode {
    #[default]
    None,
    AppBlock,
    NormalFocus,
    StrictFocus,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnforcementStatus {
    pub active_mode: EnforcementMode,
    pub strict_lock_active: bool,
    pub overlay_visible: bool,
    pub enforcement_hook_active: bool,
    pub system_events_listening: bool,
    pub enforced_apps: Vec<String>,
    pub active_blocked_domains: Vec<String>,
    pub blocked_attempts_count: u64,
    pub last_blocked_app: Option<String>,
    pub tray_exit_locked: bool,
    pub auto_start_enabled: bool,
    pub auto_start_locked: bool,
    pub browser_bridge_enabled: bool,
    pub browser_bridge_port: u16,
    pub browser_bridge_connected: bool,
}

/// Core Windows shell and safety executables that must never be minimized or offered for blocking.
pub fn is_protected_windows_executable(exe_lower: &str) -> bool {
    matches!(
        exe_lower,
        "hyper-focus.exe"
            | "explorer.exe"
            | "shellexperiencehost.exe"
            | "startmenuexperiencehost.exe"
            | "searchhost.exe"
            | "searchapp.exe"
            | "lockapp.exe"
            | "logonui.exe"
            | "dwm.exe"
            | "csrss.exe"
            | "winlogon.exe"
            | "svchost.exe"
            | "sihost.exe"
            | "ctfmon.exe"
            | "taskmgr.exe"
            | "consent.exe"
            | "credentialuibroker.exe"
            | "applicationframehost.exe"
            | "textinputhost.exe"
            | "systemsettings.exe"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn protected_executables_cover_shell_and_self() {
        assert!(is_protected_windows_executable("hyper-focus.exe"));
        assert!(is_protected_windows_executable("explorer.exe"));
        assert!(is_protected_windows_executable("taskmgr.exe"));
        assert!(!is_protected_windows_executable("discord.exe"));
        assert!(!is_protected_windows_executable("chrome.exe"));
    }
}
