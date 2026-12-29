//! The window for logging in. It shows the game on QQ Games, which opens the game with a link once the player has logged in. That link is all
//! that the main program needs.

use crate::password::{self, Passwords};
use crate::{link, page::Page, with_icon};
use serde_json::{Value, json};
use std::path::PathBuf;
use std::rc::Rc;
use webview2_com::Microsoft::Web::WebView2::Win32::ICoreWebView2NavigationStartingEventArgs;
use webview2_com::{NavigationStartingEventHandler, take_pwstr};
use windows::core::PWSTR;
use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::WindowEvent;
use winit::event_loop::{ActiveEventLoop, EventLoop, EventLoopProxy};
use winit::window::{Window, WindowId};
use wry::WebViewExtWindows;

enum Event {
    /// The page is about to open this.
    Address(String),

    /// The main program doesn't need this any more.
    Close,
}

struct Login {
    title: String,
    url: String,

    /// Runs in each page before anything of its own.
    script: String,
    folder: PathBuf,

    /// Only links to this place can be the one.
    host: String,
    passwords: Passwords,
    proxy: EventLoopProxy<Event>,
    page: Option<Page>,
    window: Option<Window>,
}

pub fn run(task: &Value) {
    let text = |key: &str| task[key].as_str().unwrap_or_default().to_owned();
    let events = EventLoop::with_user_event().build().expect("this is the main thread");
    let proxy = events.create_proxy();
    let reader = proxy.clone();
    std::thread::spawn(move || {
        while link::read().is_some() {}
        let _ = reader.send_event(Event::Close);
    });
    let mut login = Login {
        title: text("title"),
        url: text("url"),
        script: text("script"),
        folder: text("folder").into(),
        host: text("host"),
        passwords: Passwords::new(task["remembers"] == true, &text("secret")),
        proxy,
        page: None,
        window: None,
    };
    let _ = events.run_app(&mut login);
}

impl Login {
    /// The game is opened somewhere within the page, but it could also take the place of all of it.
    fn watch(&self, page: &Page) -> windows::core::Result<()> {
        let proxy = Rc::new(self.proxy.clone());
        let handler = || {
            let proxy = proxy.clone();
            NavigationStartingEventHandler::create(Box::new(move |_, args: Option<ICoreWebView2NavigationStartingEventArgs>| {
                let mut url = PWSTR::null();
                if let Some(args) = args {
                    // SAFETY: The text is given back by `take_pwstr`.
                    unsafe { args.Uri(&mut url)? };
                    let _ = proxy.send_event(Event::Address(take_pwstr(url)));
                }
                Ok(())
            }))
        };
        let view = page.view.webview();
        let mut token = 0;
        // SAFETY: The handlers are there for as long as the page.
        unsafe {
            view.add_NavigationStarting(&handler(), &mut token)?;
            view.add_FrameNavigationStarting(&handler(), &mut token)
        }
    }

    /// The number that the player has logged in with, as far as the page has kept it.
    fn player(&self) -> Option<String> {
        let cookies = self.page.as_ref()?.view.cookies_for_url(&self.url).ok()?;
        let number = cookies.iter().find(|cookie| cookie.name() == "uin")?.value().trim_start_matches(['o', '0']).to_owned();
        (number.len() >= 5 && number.bytes().all(|c| c.is_ascii_digit())).then_some(number)
    }
}

impl ApplicationHandler<Event> for Login {
    fn resumed(&mut self, events: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let attributes = with_icon(Window::default_attributes()).with_title(&self.title).with_inner_size(LogicalSize::new(1060, 700));
        let opened = events.create_window(attributes).map_err(|e| e.to_string()).and_then(|window| {
            let page = Page::open(&window, &self.folder, &self.url, |builder| {
                builder
                    .with_initialization_script_for_main_only(&self.script, false)
                    .with_initialization_script_for_main_only(password::SCRIPT, false)
            });
            let page = page.map_err(|e| e.to_string())?;
            self.watch(&page).map_err(|e| e.to_string())?;
            if let Err(e) = self.passwords.watch(&page.view.webview()) {
                log::warn!("Passwords can't be remembered: {e}");
            }
            Ok((window, page))
        });
        match opened {
            Ok((window, page)) => {
                self.window = Some(window);
                self.page = Some(page);
            }
            Err(e) => {
                link::send(json!({ "type": "ended", "error": e }));
                events.exit();
            }
        }
    }

    fn window_event(&mut self, events: &ActiveEventLoop, _: WindowId, event: WindowEvent) {
        match event {
            WindowEvent::Resized(size) => {
                if let Some(page) = &self.page {
                    page.on_resized(size);
                }
            }
            WindowEvent::CloseRequested => events.exit(),
            _ => {}
        }
    }

    fn user_event(&mut self, events: &ActiveEventLoop, event: Event) {
        match event {
            Event::Address(url) => {
                let is_game = url::Url::parse(&url).is_ok_and(|url| {
                    url.host_str() == Some(&self.host) && url.query_pairs().any(|(name, value)| name == "openkey" && !value.is_empty())
                });
                if is_game {
                    link::send(json!({ "type": "link", "url": url, "player": self.player(), "secret": self.passwords.secret() }));
                    events.exit();
                }
            }
            Event::Close => events.exit(),
        }
    }
}
