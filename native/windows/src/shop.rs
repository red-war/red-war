//! The window where players pay for what the game sells. It shows a page of Tencent's that takes care of everything itself, so nobody here gets
//! to know how they pay.

use crate::{page::Page, with_icon};
use std::error::Error;
use std::path::Path;
use webview2_com::WindowCloseRequestedEventHandler;
use winit::dpi::{LogicalSize, PhysicalPosition, PhysicalSize};
use winit::event::WindowEvent;
use winit::event_loop::ActiveEventLoop;
use winit::platform::windows::WindowAttributesExtWindows;
use winit::window::{Window, WindowId};
use wry::WebViewExtWindows;

pub struct Shop {
    // The page goes before the window that it's in
    page: Page,
    window: Window,
}

impl Shop {
    /// Opens it in the middle of the game's window, as far as it stays on the screen there. It's always in front of that one. The size is what
    /// the page needs, and the lambda is called when the page wants to be closed.
    pub fn open(
        events: &ActiveEventLoop,
        (game, handle): (&Window, isize),
        folder: &Path,
        url: &str,
        size: LogicalSize<f64>,
        on_close: impl Fn() + 'static,
    ) -> Result<Self, Box<dyn Error>> {
        let mut size: PhysicalSize<i32> = size.to_physical(game.scale_factor());
        let (corner, around) = (game.outer_position().unwrap_or_default(), game.outer_size());
        let mut place = PhysicalPosition::new(corner.x + (around.width as i32 - size.width) / 2, corner.y + (around.height as i32 - size.height) / 2);
        if let Some(screen) = game.current_monitor() {
            let (corner, room) = (screen.position(), screen.size());
            // The title and the taskbar need some room as well
            let bars = LogicalSize::new(0.0, 80.0).to_physical::<i32>(game.scale_factor()).height;
            size.width = size.width.min(room.width as i32);
            size.height = size.height.min(room.height as i32 - bars);
            place.x = place.x.min(corner.x + room.width as i32 - size.width).max(corner.x);
            place.y = place.y.min(corner.y + room.height as i32 - bars - size.height).max(corner.y);
        }
        let attributes = with_icon(Window::default_attributes())
            .with_title("腾讯充值")
            .with_owner_window(handle)
            .with_position(place)
            .with_inner_size(size);
        let window = events.create_window(attributes)?;
        let page = Page::open(&window, folder, url, |builder| builder)?;
        let handler = WindowCloseRequestedEventHandler::create(Box::new(move |_, _| {
            on_close();
            Ok(())
        }));
        // SAFETY: The handler is there for as long as the page.
        unsafe { page.view.webview().add_WindowCloseRequested(&handler, &mut 0)? };
        Ok(Self { page, window })
    }

    /// Returns whether the window stays open.
    pub fn on_event(&self, window: WindowId, event: &WindowEvent) -> bool {
        match event {
            _ if window != self.window.id() => {}
            WindowEvent::Resized(size) => self.page.on_resized(*size),
            WindowEvent::CloseRequested => return false,
            _ => {}
        }
        true
    }
}
