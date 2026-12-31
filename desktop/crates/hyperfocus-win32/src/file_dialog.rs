#[cfg(windows)]
mod imp {
    use hyperfocus_core::ExportFormat;
    use std::mem::size_of;
    use std::os::windows::process::CommandExt;
    use std::path::PathBuf;
    use std::process::Command;
    use windows::core::{PCWSTR, PWSTR};
    use windows::Win32::UI::Controls::Dialogs::{
        GetOpenFileNameW, GetSaveFileNameW, OFN_FILEMUSTEXIST, OFN_NOCHANGEDIR,
        OFN_OVERWRITEPROMPT, OFN_PATHMUSTEXIST, OPENFILENAMEW,
    };

    const CREATE_NO_WINDOW: u32 = 0x0800_0000;

    /// Opens the native Windows Save File dialog directly inside the current process.
    /// Intended to be called ONLY from the short-lived `--internal-save-dialog` child helper
    /// so Windows Explorer/OneDrive shell extensions never bloat the long-lived tray host.
    pub fn pick_save_report_path_in_process(
        format: ExportFormat,
        default_filename: &str,
    ) -> Result<Option<PathBuf>, String> {
        let mut file_buf = vec![0u16; 1024];
        for (i, ch) in default_filename
            .encode_utf16()
            .take(file_buf.len() - 1)
            .enumerate()
        {
            file_buf[i] = ch;
        }

        let (filter_str, def_ext_str) = match format {
            ExportFormat::Csv => (
                "CSV Report (*.csv)\0*.csv\0All Files (*.*)\0*.*\0\0",
                "csv\0",
            ),
            ExportFormat::Json => (
                "JSON Report (*.json)\0*.json\0All Files (*.*)\0*.*\0\0",
                "json\0",
            ),
        };
        let filter_wide: Vec<u16> = filter_str.encode_utf16().collect();
        let ext_wide: Vec<u16> = def_ext_str.encode_utf16().collect();
        let title_wide: Vec<u16> = "ذخیره گزارش آزمایشی هایپرفوکوس\0".encode_utf16().collect();

        let mut ofn = OPENFILENAMEW {
            lStructSize: size_of::<OPENFILENAMEW>() as u32,
            lpstrFilter: PCWSTR(filter_wide.as_ptr()),
            nFilterIndex: 1,
            lpstrFile: PWSTR(file_buf.as_mut_ptr()),
            nMaxFile: file_buf.len() as u32,
            lpstrTitle: PCWSTR(title_wide.as_ptr()),
            lpstrDefExt: PCWSTR(ext_wide.as_ptr()),
            Flags: OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR,
            ..Default::default()
        };

        // SAFETY: All pointers in `ofn` remain valid for the entire synchronous GetSaveFileNameW call.
        let accepted = unsafe { GetSaveFileNameW(&mut ofn).as_bool() };
        if !accepted {
            return Ok(None);
        }

        let len = file_buf
            .iter()
            .position(|&c| c == 0)
            .unwrap_or(file_buf.len());
        let selected = String::from_utf16_lossy(&file_buf[..len]);
        if selected.trim().is_empty() {
            Ok(None)
        } else {
            Ok(Some(PathBuf::from(selected)))
        }
    }

    /// Runs the native Windows Save File dialog in an isolated short-lived self-reexec child process.
    /// When the dialog closes, the OS reclaims 100% of shell32/OneDrive/Explorer COM memory and handles.
    pub fn pick_save_report_path(
        format: ExportFormat,
        default_filename: &str,
    ) -> Result<Option<PathBuf>, String> {
        let exe = std::env::current_exe()
            .map_err(|e| format!("تشخیص مسیر فایل اجرایی برای دیالوگ ذخیره ناموفق بود: {e}"))?;
        let fmt_arg = match format {
            ExportFormat::Csv => "csv",
            ExportFormat::Json => "json",
        };

        let output = Command::new(exe)
            .args(["--internal-save-dialog", fmt_arg, default_filename])
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .map_err(|e| format!("اجرای پروسه کمکی دیالوگ ذخیره ناموفق بود: {e}"))?;

        if !output.status.success() {
            return Err("پروسه کمکی دیالوگ ذخیره با خطا متوقف شد.".to_string());
        }

        let chosen = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if chosen.is_empty() {
            Ok(None)
        } else {
            Ok(Some(PathBuf::from(chosen)))
        }
    }

    /// Opens the native Windows Open File dialog directly inside the short-lived
    /// `--internal-open-dialog` child helper for importing CRC32 policy bundles.
    pub fn pick_open_json_path_in_process() -> Result<Option<PathBuf>, String> {
        let mut file_buf = vec![0u16; 1024];
        let filter_wide: Vec<u16> = "Hyper Focus Policy (*.json)\0*.json\0All Files (*.*)\0*.*\0\0"
            .encode_utf16()
            .collect();
        let title_wide: Vec<u16> = "انتخاب فایل بسته طرح‌های هایپرفوکوس\0"
            .encode_utf16()
            .collect();

        let mut ofn = OPENFILENAMEW {
            lStructSize: size_of::<OPENFILENAMEW>() as u32,
            lpstrFilter: PCWSTR(filter_wide.as_ptr()),
            nFilterIndex: 1,
            lpstrFile: PWSTR(file_buf.as_mut_ptr()),
            nMaxFile: file_buf.len() as u32,
            lpstrTitle: PCWSTR(title_wide.as_ptr()),
            Flags: OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR,
            ..Default::default()
        };

        // SAFETY: All pointers in `ofn` stay alive for the synchronous GetOpenFileNameW call.
        let accepted = unsafe { GetOpenFileNameW(&mut ofn).as_bool() };
        if !accepted {
            return Ok(None);
        }

        let len = file_buf
            .iter()
            .position(|&c| c == 0)
            .unwrap_or(file_buf.len());
        let selected = String::from_utf16_lossy(&file_buf[..len]);
        if selected.trim().is_empty() {
            Ok(None)
        } else {
            Ok(Some(PathBuf::from(selected)))
        }
    }

    /// Runs the native Windows Open File dialog in an isolated short-lived child helper so
    /// shell extensions never load into the long-lived tray host.
    pub fn pick_open_json_path() -> Result<Option<PathBuf>, String> {
        let exe = std::env::current_exe()
            .map_err(|e| format!("تشخیص مسیر فایل اجرایی برای دیالوگ بازکردن ناموفق بود: {e}"))?;

        let output = Command::new(exe)
            .args(["--internal-open-dialog"])
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .map_err(|e| format!("اجرای پروسه کمکی دیالوگ بازکردن ناموفق بود: {e}"))?;

        if !output.status.success() {
            return Err("پروسه کمکی دیالوگ بازکردن با خطا متوقف شد.".to_string());
        }

        let chosen = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if chosen.is_empty() {
            Ok(None)
        } else {
            Ok(Some(PathBuf::from(chosen)))
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use hyperfocus_core::ExportFormat;
    use std::path::PathBuf;

    pub fn pick_save_report_path_in_process(
        _format: ExportFormat,
        _default_filename: &str,
    ) -> Result<Option<PathBuf>, String> {
        Err("دیالوگ ذخیره بومی فقط در ویندوز پشتیبانی می‌شود.".to_string())
    }

    pub fn pick_save_report_path(
        _format: ExportFormat,
        _default_filename: &str,
    ) -> Result<Option<PathBuf>, String> {
        Err("دیالوگ ذخیره بومی فقط در ویندوز پشتیبانی می‌شود.".to_string())
    }

    pub fn pick_open_json_path_in_process() -> Result<Option<PathBuf>, String> {
        Err("دیالوگ بازکردن بومی فقط در ویندوز پشتیبانی می‌شود.".to_string())
    }

    pub fn pick_open_json_path() -> Result<Option<PathBuf>, String> {
        Err("دیالوگ بازکردن بومی فقط در ویندوز پشتیبانی می‌شود.".to_string())
    }
}

pub use imp::{
    pick_open_json_path, pick_open_json_path_in_process, pick_save_report_path,
    pick_save_report_path_in_process,
};
