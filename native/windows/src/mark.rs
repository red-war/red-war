//! Frames things in the game. This is a window in front of that of the game, which only has the shape of the frames.

use std::time::{Duration, Instant};
use windows::Win32::Foundation::{COLORREF, HWND, LPARAM, LRESULT, POINT, WPARAM};
use windows::Win32::Graphics::Gdi::{ClientToScreen, CombineRgn, CreateRectRgn, CreateSolidBrush, HRGN, RGN_DIFF, RGN_ERROR, RGN_OR, SetWindowRgn};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, GetClassInfoW, LWA_ALPHA, RegisterClassW, SW_SHOWNOACTIVATE, SetLayeredWindowAttributes,
    ShowWindow, WNDCLASSW, WS_EX_LAYERED, WS_EX_NOACTIVATE, WS_EX_TOOLWINDOW, WS_EX_TRANSPARENT, WS_POPUP,
};
use windows::core::{Error, Owned, Result, w};

/// How long the frames stay.
const TIME: Duration = Duration::from_secs(5);

/// In pixels.
const LINE: i32 = 3;
const COLOR: COLORREF = COLORREF(0x0076_E600);

pub struct Mark {
    window: HWND,
    pub end: Instant,
}

unsafe extern "system" fn handle(window: HWND, message: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    // SAFETY: These are what Windows has passed on.
    unsafe { DefWindowProcW(window, message, wparam, lparam) }
}

impl Mark {
    /// Each place has its left and upper edge, width and height, in pixels of the game's window, which has this size.
    pub fn show(owner: HWND, size: (u32, u32), places: &[[i32; 4]]) -> Result<Self> {
        let class = w!("GameMark");
        // SAFETY: Only the window thread makes marks. Windows takes ownership of the brush and region on success only.
        unsafe {
            let instance = GetModuleHandleW(None)?.into();
            if GetClassInfoW(Some(instance), class, &mut WNDCLASSW::default()).is_err() {
                let brush = Owned::new(CreateSolidBrush(COLOR));
                if brush.is_invalid() {
                    return Err(Error::from_thread());
                }
                let info = WNDCLASSW { lpfnWndProc: Some(handle), hInstance: instance, hbrBackground: *brush, lpszClassName: class, ..Default::default() };
                if RegisterClassW(&info) == 0 {
                    return Err(Error::from_thread());
                }
                std::mem::forget(brush);
            }
            let mut corner = POINT::default();
            let _ = ClientToScreen(owner, &mut corner);
            let style = WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW;
            let (width, height) = (size.0 as i32, size.1 as i32);
            let window = CreateWindowExW(style, class, None, WS_POPUP, corner.x, corner.y, width, height, Some(owner), None, Some(instance), None)?;
            let mark = Self { window, end: Instant::now() + TIME };
            SetLayeredWindowAttributes(window, COLORREF(0), 255, LWA_ALPHA)?;
            let shape = shape_of(places)?;
            if SetWindowRgn(window, Some(*shape), false) == 0 {
                return Err(Error::from_thread());
            }
            std::mem::forget(shape);
            let _ = ShowWindow(window, SW_SHOWNOACTIVATE);
            Ok(mark)
        }
    }
}

fn shape_of(places: &[[i32; 4]]) -> Result<Owned<HRGN>> {
    // SAFETY: Each region is ours until it goes to the window.
    unsafe {
        let rect = |x, y, right, bottom| {
            let region = Owned::new(CreateRectRgn(x, y, right, bottom));
            if region.is_invalid() { Err(Error::from_thread()) } else { Ok(region) }
        };
        let shape = rect(0, 0, 0, 0)?;
        for &[left, top, width, height] in places {
            let (right, bottom) = (left + width.max(1), top + height.max(1));
            let outer = rect(left - LINE, top - LINE, right + LINE, bottom + LINE)?;
            let inner = rect(left, top, right, bottom)?;
            if CombineRgn(Some(*outer), Some(*outer), Some(*inner), RGN_DIFF) == RGN_ERROR
                || CombineRgn(Some(*shape), Some(*shape), Some(*outer), RGN_OR) == RGN_ERROR
            {
                return Err(Error::from_thread());
            }
        }
        Ok(shape)
    }
}

impl Drop for Mark {
    fn drop(&mut self) {
        // SAFETY: Nobody else has this window. It could be gone already along with that of the game.
        let _ = unsafe { DestroyWindow(self.window) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::System::Threading::{GR_GDIOBJECTS, GetCurrentProcess, GetGuiResources};

    #[test]
    fn replacing_marks_does_not_keep_brushes() {
        // An empty region shows nothing. Allow the first window to register its class.
        let draw = || drop(Mark::show(HWND::default(), (1, 1), &[]).unwrap());
        // SAFETY: This only counts our own process's handles.
        let handles = || unsafe { GetGuiResources(GetCurrentProcess(), GR_GDIOBJECTS) };
        draw();
        let before = handles();
        for _ in 0..256 {
            draw();
        }
        let after = handles();
        println!("GDI objects: {before} -> {after}");
        assert!(after <= before + 1);
    }
}
