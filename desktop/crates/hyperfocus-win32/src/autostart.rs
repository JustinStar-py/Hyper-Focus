#[cfg(windows)]
mod imp {
    use std::fs;
    use std::path::PathBuf;
    use windows::core::{w, Interface, HSTRING};
    use windows::Win32::Foundation::{RPC_E_CHANGED_MODE, S_FALSE, S_OK};
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, IPersistFile, CLSCTX_INPROC_SERVER,
        COINIT_APARTMENTTHREADED,
    };
    use windows::Win32::UI::Shell::{IShellLinkW, ShellLink};

    const SHORTCUT_FILE_NAME: &str = "HyperFocus.lnk";

    fn startup_shortcut_path() -> Result<PathBuf, String> {
        let appdata = std::env::var("APPDATA")
            .map_err(|_| "مسیر پوشه Startup کاربر (APPDATA) در دسترس نیست.".to_string())?;
        Ok(PathBuf::from(appdata)
            .join("Microsoft")
            .join("Windows")
            .join("Start Menu")
            .join("Programs")
            .join("Startup")
            .join(SHORTCUT_FILE_NAME))
    }

    pub fn is_autostart_enabled() -> bool {
        startup_shortcut_path()
            .map(|p| p.is_file())
            .unwrap_or(false)
    }

    /// Configures per-user login auto-start using a standard `.lnk` shortcut in the user's
    /// Windows Startup folder (`--background`), requiring zero admin rights and zero Registry edits.
    pub fn set_autostart_enabled(enabled: bool) -> Result<bool, String> {
        let link_path = startup_shortcut_path()?;
        if !enabled {
            if link_path.exists() {
                fs::remove_file(&link_path)
                    .map_err(|e| format!("حذف میانبر راه‌اندازی خودکار ناموفق بود: {e}"))?;
            }
            return Ok(false);
        }

        if let Some(parent) = link_path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("ایجاد پوشه Startup کاربر ناموفق بود: {e}"))?;
        }

        let exe_path = std::env::current_exe()
            .map_err(|e| format!("تشخیص مسیر فایل اجرایی ناموفق بود: {e}"))?;
        let exe_str = exe_path.to_string_lossy().to_string();
        let work_dir = exe_path
            .parent()
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or_default();
        let link_str = link_path.to_string_lossy().to_string();

        // SAFETY: Standard per-thread COM initialization for ShellLink shortcut creation.
        let init_hr = unsafe { CoInitializeEx(None, COINIT_APARTMENTTHREADED) };
        let should_uninit = init_hr == S_OK || init_hr == S_FALSE;
        if !should_uninit && init_hr != RPC_E_CHANGED_MODE {
            return Err(format!(
                "راه‌اندازی COM برای ساخت میانبر ناموفق بود: {init_hr:?}"
            ));
        }

        struct ComGuard(bool);
        impl Drop for ComGuard {
            fn drop(&mut self) {
                if self.0 {
                    // SAFETY: Paired with successful CoInitializeEx on this thread.
                    unsafe {
                        CoUninitialize();
                    }
                }
            }
        }
        let _com_guard = ComGuard(should_uninit);

        // SAFETY: Creating standard Windows ShellLink COM object and saving `.lnk` via IPersistFile.
        unsafe {
            let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)
                .map_err(|e| format!("ساخت شیء میانبر ویندوز ناموفق بود: {e}"))?;
            link.SetPath(&HSTRING::from(exe_str.as_str()))
                .map_err(|e| format!("تنظیم مسیر میانبر ناموفق بود: {e}"))?;
            link.SetArguments(w!("--background"))
                .map_err(|e| format!("تنظیم آرگومان پس‌زمینه میانبر ناموفق بود: {e}"))?;
            if !work_dir.is_empty() {
                let _ = link.SetWorkingDirectory(&HSTRING::from(work_dir.as_str()));
            }
            let _ = link.SetDescription(w!("Hyper Focus Desktop — Background Focus Guard"));
            let _ = link.SetIconLocation(&HSTRING::from(exe_str.as_str()), 0);

            let persist: IPersistFile = link
                .cast()
                .map_err(|e| format!("دریافت IPersistFile ناموفق بود: {e}"))?;
            persist
                .Save(&HSTRING::from(link_str.as_str()), true)
                .map_err(|e| format!("ذخیره میانبر در پوشه Startup ناموفق بود: {e}"))?;
        }

        Ok(true)
    }
}

#[cfg(not(windows))]
mod imp {
    use std::sync::atomic::{AtomicBool, Ordering};

    static MOCK_AUTOSTART: AtomicBool = AtomicBool::new(false);

    pub fn is_autostart_enabled() -> bool {
        MOCK_AUTOSTART.load(Ordering::Relaxed)
    }

    pub fn set_autostart_enabled(enabled: bool) -> Result<bool, String> {
        MOCK_AUTOSTART.store(enabled, Ordering::Relaxed);
        Ok(enabled)
    }
}

pub use imp::{is_autostart_enabled, set_autostart_enabled};
