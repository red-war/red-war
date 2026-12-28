//! Pages in WebView2, which is a part of Windows. Each player has a folder for theirs, so that the browser knows who is logged in there.

use std::path::Path;
use webview2_com::Microsoft::Web::WebView2::Win32::ICoreWebView2Settings4;
use windows::core::Interface;
use winit::dpi::{PhysicalPosition, PhysicalSize};
use winit::window::Window;
use wry::{NewWindowResponse, Rect, WebContext, WebView, WebViewBuilder, WebViewBuilderExtWindows, WebViewExtWindows};

/// The game calls functions of its page all the time, also while nobody looks at the window. Browsers usually have pages wait then. The
/// first features in the list and the sounds are what `wry` has there by itself.
const BROWSER_ARGUMENTS: &str = "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection,CalculateNativeWinOcclusion,IntensiveWakeUpThrottling     --disable-background-timer-throttling --disable-backgrounding-occluded-windows --disable-renderer-backgrounding     --autoplay-policy=no-user-gesture-required";

pub struct Page {
    pub view: WebView,

    /// Has to be there for as long as the view.
    _context: WebContext,
}

impl Page {
    /// The lambda adds what's special about it. Everything that changes how the browser itself runs has to be the same for all pages, since
    /// there can only be one for each folder.
    pub fn open(
        window: &Window,
        folder: &Path,
        url: &str,
        configure: impl FnOnce(WebViewBuilder<'_>) -> WebViewBuilder<'_>,
    ) -> wry::Result<Self> {
        let mut context = WebContext::new(Some(folder.to_owned()));
        let builder = WebViewBuilder::new_with_web_context(&mut context)
            .with_url(url)
            .with_bounds(area(window.inner_size()))
            .with_devtools(false)
            .with_additional_browser_args(BROWSER_ARGUMENTS)
            .with_general_autofill_enabled(true)
            .with_new_window_req_handler(|_, _| NewWindowResponse::Allow);
        let view = configure(builder).build_as_child(window)?;

        // Has the browser offer to save passwords. They are encrypted for the user of the computer, and nothing here gets to know them.
        // SAFETY: These are plain settings.
        let result = unsafe {
            view.webview().Settings().and_then(|settings| {
                settings.cast::<ICoreWebView2Settings4>()?.SetIsPasswordAutosaveEnabled(true)
            })
        };
        if let Err(e) = result {
            log::warn!("Passwords can't be saved: {e}");
        }
        Ok(Self { view, _context: context })
    }

    pub fn on_resized(&self, size: PhysicalSize<u32>) {
        if let Err(e) = self.view.set_bounds(area(size)) {
            log::warn!("The page has the wrong size: {e}");
        }
    }
}

fn area(size: PhysicalSize<u32>) -> Rect {
    Rect { position: PhysicalPosition::new(0, 0).into(), size: size.into() }
}
