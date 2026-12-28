//! Finds out what the player can see of a window. Windows only tells whether it's minimized.

use windows::Win32::Foundation::{HWND, RECT};
use windows::Win32::Graphics::Dwm::{DWMWA_CLOAKED, DWMWA_EXTENDED_FRAME_BOUNDS, DWMWINDOWATTRIBUTE, DwmGetWindowAttribute};
use windows::Win32::Graphics::Gdi::{CombineRgn, CreateRectRgnIndirect, DeleteObject, GetWindowRgnBox, NULLREGION, RGN_DIFF, RGN_ERROR};
use windows::Win32::UI::WindowsAndMessaging::{
    GW_HWNDPREV, GWL_EXSTYLE, GetForegroundWindow, GetWindow, GetWindowLongW, IsIconic, IsWindowVisible, WINDOW_EX_STYLE, WS_EX_LAYERED,
    WS_EX_NOREDIRECTIONBITMAP, WS_EX_TRANSPARENT,
};

/// Nobody has that many windows, but their order can change while this goes through them.
const MOST_WINDOWS: usize = 2_000;

/// Whether this is the window that the player uses at the moment. It can have the focus within its own program even if it isn't.
pub fn is_in_front(window: HWND) -> bool {
    // SAFETY: This only asks for it.
    unsafe { GetForegroundWindow() == window }
}

/// Whether there's any part of the window that isn't covered by others.
pub fn is_in_sight(window: HWND) -> bool {
    let Some(area) = area_of(window) else { return false };
    let covering = windows_above(window).filter(|above| is_opaque(*above)).filter_map(area_of);
    !is_covered(&area, covering)
}

fn windows_above(window: HWND) -> impl Iterator<Item = HWND> {
    // SAFETY: It doesn't matter if one of them is gone in the meantime. There's no next one then.
    let next = |window: &HWND| unsafe { GetWindow(*window, GW_HWNDPREV) }.ok();
    std::iter::successors(next(&window), next).take(MOST_WINDOWS)
}

fn attribute<T: Default>(window: HWND, attribute: DWMWINDOWATTRIBUTE) -> Option<T> {
    let mut value = T::default();
    // SAFETY: The call only fills in the value, which has the type that belongs to the attribute.
    unsafe { DwmGetWindowAttribute(window, attribute, (&raw mut value).cast(), size_of::<T>() as u32) }.ok()?;
    Some(value)
}

/// Where a window is on the screen, without its shadow. There's nothing of those that are minimized or on another desktop.
fn area_of(window: HWND) -> Option<RECT> {
    // SAFETY: These only ask for it.
    let is_shown = unsafe { IsWindowVisible(window).as_bool() && !IsIconic(window).as_bool() };
    let is_cloaked = || attribute::<u32>(window, DWMWA_CLOAKED).is_some_and(|reason| reason != 0);
    if !is_shown || is_cloaked() {
        return None;
    }
    attribute(window, DWMWA_EXTENDED_FRAME_BOUNDS)
}

/// Whether nothing can be seen through a window. If that isn't certain, it isn't.
fn is_opaque(window: HWND) -> bool {
    // SAFETY: These only ask for it.
    let (style, shape) = unsafe { (GetWindowLongW(window, GWL_EXSTYLE), GetWindowRgnBox(window, &mut RECT::default())) };
    let style = WINDOW_EX_STYLE(style as u32);
    shape == RGN_ERROR && !style.contains(WS_EX_LAYERED) && !style.contains(WS_EX_TRANSPARENT) && !style.contains(WS_EX_NOREDIRECTIONBITMAP)
}

fn is_covered(area: &RECT, covering: impl Iterator<Item = RECT>) -> bool {
    // SAFETY: Everything that's made here is also deleted.
    unsafe {
        let rest = CreateRectRgnIndirect(area);
        let mut is_covered = false;
        for other in covering {
            let part = CreateRectRgnIndirect(&other);
            is_covered = CombineRgn(Some(rest), Some(rest), Some(part), RGN_DIFF) == NULLREGION;
            let _ = DeleteObject(part.into());
            if is_covered {
                break;
            }
        }
        let _ = DeleteObject(rest.into());
        is_covered
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rect(left: i32, top: i32, right: i32, bottom: i32) -> RECT {
        RECT { left, top, right, bottom }
    }

    #[test]
    fn several_windows_can_cover_one_together() {
        let area = rect(100, 100, 300, 200);
        let covers = |others: &[RECT]| is_covered(&area, others.iter().copied());
        assert!(!covers(&[]));
        assert!(!covers(&[rect(0, 0, 100, 400), rect(101, 100, 300, 200)]));
        assert!(covers(&[rect(0, 0, 1_000, 1_000)]));
        assert!(covers(&[rect(100, 100, 210, 200), rect(400, 0, 500, 50), rect(200, 50, 300, 250)]));
    }
}
