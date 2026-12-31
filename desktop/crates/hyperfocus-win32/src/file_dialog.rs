use hyperfocus_core::ExportFormat;
use std::path::PathBuf;

#[cfg(windows)]
mod imp {
    use hyperfocus_core::ExportFormat;
    use std::mem::size_of;
    use std::path::PathBuf;
    use windows::core::{PCWSTR, PWSTR};
    use windows::Win32::UI::Controls::Dialogs::{
        GetSaveFileNameW, OFN_NOCHANGEDIR, OFN_OVERWRITEPROMPT, OFN_PATHMUSTEXIST, OPENFILENAMEW,
    };

    /// Opens the native Windows Save File dialog so the user explicitly chooses
    /// where to write the benchmark report (without exposing filesystem capabilities to WebView).
    pub fn pick_save_report_path(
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
}

#[cfg(not(windows))]
mod imp {
    use hyperfocus_core::ExportFormat;
    use std::path::PathBuf;

    pub fn pick_save_report_path(
        _format: ExportFormat,
        _default_filename: &str,
    ) -> Result<Option<PathBuf>, String> {
        Err("دیالوگ ذخیره بومی فقط در ویندوز پشتیبانی می‌شود.".to_string())
    }
}

pub use imp::pick_save_report_path;
