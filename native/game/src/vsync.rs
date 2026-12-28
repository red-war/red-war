//! Tells when the screen shows another picture.

use crate::Message;
use crate::platform::{self, Screen, WindowId};
use ruffle_render_wgpu::target::SwapChainTarget;
use ruffle_render_wgpu::threaded::{Refresher, UsualTime};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, PartialEq)]
enum Mode {
    Running,
    Paused,
    Ended,
}

#[derive(Clone)]
struct Control(Arc<(Mutex<Mode>, Condvar)>);

impl Control {
    fn set(&self, mode: Mode) {
        *self.0.0.lock().unwrap_or_else(|e| e.into_inner()) = mode;
        self.0.1.notify_all();
    }

    /// Returns whether to go on, once this isn't paused.
    fn wait(&self) -> bool {
        let mode = self.0.0.lock().unwrap();
        *self.0.1.wait_while(mode, |mode| *mode == Mode::Paused).unwrap() == Mode::Running
    }
}

/// How the thread of the game and the one that follows the screen know about each other.
#[derive(Default)]
pub struct Pictures {
    state: Mutex<State>,
    has_news: Condvar,

    /// How long the game takes for that.
    preparing_time: UsualTime,
}

#[derive(Default)]
struct State {
    /// How many pictures there have been so far.
    count: u64,

    /// Whether the game wants to hear about the next one.
    is_awaited: bool,

    /// Since when the game has known about the current one, until it has got something new for it.
    preparing_since: Option<Instant>,
}

impl Pictures {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().expect("never locked for long")
    }

    /// It's time for what the next one is going to show. Returns whether the game has to be told.
    fn advance(&self) -> bool {
        let mut state = self.lock();
        state.count += 1;
        state.preparing_since = std::mem::take(&mut state.is_awaited).then(Instant::now);
        state.preparing_since.is_some()
    }

    /// Gives the game time until then for what it has been told about.
    fn wait_for_game(&self, end: Instant) {
        let mut state = self.lock();
        while state.preparing_since.is_some() {
            let Some(rest) = end.checked_duration_since(Instant::now()).filter(|rest| !rest.is_zero()) else { return };
            state = self.has_news.wait_timeout(state, rest).expect("never locked for long").0;
        }
    }

    /// The game has done what it could for the current one.
    pub fn finish(&self) {
        if let Some(start) = self.lock().preparing_since.take() {
            self.preparing_time.add(start.elapsed());
            self.has_news.notify_all();
        }
    }

    pub fn current(&self) -> u64 {
        self.lock().count
    }

    /// Whether there has been another one since then. If not, the game is going to be told about it.
    pub fn has_next(&self, last: u64) -> bool {
        let mut state = self.lock();
        state.is_awaited = true;
        state.count != last
    }
}

/// When to do what for the next picture, from the time at which the screen has shown the last one.
pub struct Plan {
    /// When the game has to look where the mouse is.
    pub tell_game: Duration,
    pub draw: Duration,

    /// How long the drawing can wait if the game isn't ready yet.
    pub patience: Duration,
}

/// Runs a thread that follows the screen, for as long as this exists.
pub struct Vsync(Control);

impl Vsync {
    /// Follows the screen that the window is on. This is paused at first.
    pub fn start(
        window: WindowId,
        sender: Sender<Message>,
        pictures: Arc<Pictures>,
        refresher: Arc<Refresher<SwapChainTarget>>,
    ) -> Self {
        let control = Control(Arc::new((Mutex::new(Mode::Paused), Condvar::new())));
        let thread_control = control.clone();
        let run = move || {
            platform::raise_priority();
            let mut screen = Screen::open(window);
            let tell_game = || {
                if pictures.advance() {
                    let _ = sender.send(Message::Picture);
                }
            };
            while thread_control.wait() {
                let time = screen.next_picture();
                let plan = screen.plan(pictures.preparing_time.get(), refresher.drawing_time());
                let is_told_first = plan.tell_game <= plan.draw;
                if is_told_first {
                    sleep_until(time + plan.tell_game);
                    tell_game();
                }
                sleep_until(time + plan.draw);
                pictures.wait_for_game(time + plan.draw + plan.patience);
                if !refresher.refresh(time) {
                    break;
                }
                if !is_told_first {
                    // That's for the picture after this one
                    sleep_until(time + plan.tell_game);
                    tell_game();
                }
            }
        };
        if let Err(e) = thread::Builder::new().name("vsync".into()).spawn(run) {
            log::error!("Can't follow the screen: {e}");
        }
        Self(control)
    }

    pub fn set_running(&self, running: bool) {
        self.0.set(if running { Mode::Running } else { Mode::Paused });
    }
}

fn sleep_until(time: Instant) {
    let rest = time.saturating_duration_since(Instant::now());
    if !rest.is_zero() {
        thread::sleep(rest);
    }
}

impl Drop for Vsync {
    fn drop(&mut self) {
        self.0.set(Mode::Ended);
    }
}
