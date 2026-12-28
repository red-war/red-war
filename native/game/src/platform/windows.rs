//! A window, WASAPI, and the times at which its monitor shows another picture.

mod audio;

pub use audio::Audio;

use crate::vsync::Plan;
use std::num::NonZeroIsize;
use std::path::Path;
use std::sync::OnceLock;
use std::thread;
use std::time::{Duration, Instant};
use wgpu::Backends;
use wgpu::rwh::{RawDisplayHandle, RawWindowHandle, Win32WindowHandle, WindowsDisplayHandle};
use windows::Win32::Foundation::{HWND, RECT};
use windows::Win32::Graphics::Dwm::DwmFlush;
use windows::Win32::Graphics::Dxgi::{CreateDXGIFactory1, IDXGIFactory1, IDXGIOutput};
use windows::Win32::Graphics::Gdi::{
    DEVMODEW, ENUM_CURRENT_SETTINGS, EnumDisplaySettingsW, GetMonitorInfoW, HMONITOR, MONITOR_DEFAULTTONEAREST, MONITORINFOEXW, MonitorFromWindow,
};
use windows::Win32::Media::timeBeginPeriod;
use windows::Win32::UI::WindowsAndMessaging::{GWLP_HINSTANCE, GetClientRect, GetWindowLongPtrW};
use windows::core::PCWSTR;

/// What the player wants to have tried first.
static PREFERRED: OnceLock<Backends> = OnceLock::new();

/// Has games use `vulkan`, `dx12` or `gl` if they can. Has to be called before there are any.
pub fn prefer_graphics(name: &str) {
    let backend = match name {
        "vulkan" => Backends::VULKAN,
        "dx12" => Backends::DX12,
        "gl" => Backends::GL,
        _ => return,
    };
    let _ = PREFERRED.set(backend);
}

/// The ways to draw, the best one first. Vulkan makes for the least work, but old graphics processors don't have it. Direct3D 12 takes
/// gigabytes, since it has at least 64 KB for each of the many small buffers of a game.
pub fn backends() -> Vec<Backends> {
    let mut backends = vec![Backends::VULKAN, Backends::GL, Backends::DX12];
    if let Some(preferred) = PREFERRED.get() {
        backends.sort_by_key(|backend| backend != preferred);
    }
    backends
}

/// With several games open, nobody can move the mouse in all of them.
pub const STAYS_CONNECTED: bool = true;

/// A frame can take longer than a picture of the screen. What the user moves would stand still for that long otherwise.
pub const SHOWS_DRAGS_BEFORE_FRAMES: bool = true;

/// Has waits take as long as they should. Windows only looks every 16 ms otherwise whether they are over.
pub fn set_up() {
    // SAFETY: This is for as long as the program runs.
    unsafe { timeBeginPeriod(1) };
}

/// The drivers have a cache of their own.
pub fn set_pipeline_folder(_data_folder: &Path) {}

/// Windows does well enough at finding the right core on its own.
pub fn raise_priority() {}

/// See `raise_priority`.
pub struct FastCores;

impl FastCores {
    pub fn find() -> Option<Self> {
        None
    }

    pub fn use_them(&self) {}
}

/// Time spent on the processor, not waiting for the drawing thread or the system.
pub fn thread_cpu() -> Option<Duration> {
    use windows::Win32::Foundation::FILETIME;
    use windows::Win32::System::Threading::{GetCurrentThread, GetThreadTimes};
    let [mut start, mut end, mut kernel, mut user] = [FILETIME::default(); 4];
    // SAFETY: The handle is for this thread and all four destinations are valid.
    unsafe { GetThreadTimes(GetCurrentThread(), &mut start, &mut end, &mut kernel, &mut user) }.ok()?;
    let ticks = |t: FILETIME| (u64::from(t.dwHighDateTime) << 32) | u64::from(t.dwLowDateTime);
    Some(Duration::from_micros((ticks(kernel) + ticks(user)) / 10))
}

/// Sampling native instruction addresses only exists for phones so far.
pub struct Samples;

impl Samples {
    pub fn start() -> Option<Self> {
        None
    }

    pub fn report(&mut self) -> String {
        String::new()
    }
}

/// What the game is drawn on, given by its handle. The program has to call `Host::set_window` before it goes away.
pub struct Window(pub NonZeroIsize);

/// What `Screen` has to know about a window.
#[derive(Clone, Copy)]
pub struct WindowId(NonZeroIsize);

impl Window {
    pub fn id(&self) -> WindowId {
        WindowId(self.0)
    }

    /// The width and height in pixels, unless it's minimized.
    pub fn size(&self) -> Option<(u32, u32)> {
        let mut area = RECT::default();
        // SAFETY: The call only fills in the area.
        unsafe { GetClientRect(HWND(self.0.get() as *mut _), &mut area) }.ok()?;
        (area.right > 0 && area.bottom > 0).then_some((area.right as u32, area.bottom as u32))
    }

    pub fn target(&self) -> wgpu::SurfaceTargetUnsafe {
        let mut handle = Win32WindowHandle::new(self.0);
        // Vulkan wants to know what the window belongs to
        // SAFETY: This only asks for it.
        handle.hinstance = NonZeroIsize::new(unsafe { GetWindowLongPtrW(HWND(self.0.get() as *mut _), GWLP_HINSTANCE) });
        wgpu::SurfaceTargetUnsafe::RawHandle {
            raw_display_handle: Some(RawDisplayHandle::Windows(WindowsDisplayHandle::new())),
            raw_window_handle: RawWindowHandle::Win32(handle),
        }
    }
}

/// In case Windows doesn't tell.
const USUAL_INTERVAL: Duration = Duration::from_micros(16_667);

/// No monitor is as fast as this. Those that are switched off don't take any time at all.
const MIN_INTERVAL: Duration = Duration::from_millis(1);

/// Windows puts together what a monitor shows next as soon as that shows the last one, and only takes pictures that are done. Those that get
/// ready at about that time are sometimes a part of it and sometimes not, which would look uneven. So they shouldn't be done within this time
/// before and after that, with some more time before because they don't always take the same.
const TIME_BEFORE: Duration = Duration::from_micros(1_500);
const TIME_AFTER: Duration = Duration::from_millis(2);

/// If there's more time than that, it's better to begin later, with a newer place of the mouse. This is how long before that to be done.
const EARLY_ENOUGH: Duration = Duration::from_millis(4);

/// How much longer than usual the game can take.
const PATIENCE: Duration = Duration::from_millis(1);

/// Everything has to be over by this time before the next picture, or by a fifth of the time between two of them, so that it isn't missed.
const WAKING_TIME: Duration = Duration::from_micros(1_200);

/// After how many pictures at other times than expected to look again at the rate of the monitor. The player can have changed it.
const MAX_STRANGE_TIMES: u32 = 50;

struct Monitor {
    handle: HMONITOR,

    /// There's none if somebody uses the computer from elsewhere, for example.
    output: Option<IDXGIOutput>,

    /// The time from one picture to the next.
    interval: Duration,
}

/// Follows the monitor that a window is on. They can have different rates, and Windows itself follows the fastest one.
pub struct Screen {
    window: WindowId,
    monitor: Option<Monitor>,
    last_picture: Instant,
    strange_times: u32,

    /// Whether pictures aren't done in time for the next one of the monitor, but for the one after that.
    is_late: bool,
}

impl Screen {
    pub fn open(window: WindowId) -> Self {
        Self { window, monitor: None, last_picture: Instant::now(), strange_times: 0, is_late: false }
    }

    fn interval(&self) -> Duration {
        self.monitor.as_ref().map_or(USUAL_INTERVAL, |monitor| monitor.interval)
    }

    /// Waits until it's time for the next picture.
    pub fn next_picture(&mut self) -> Instant {
        // SAFETY: Windows only looks where the window is, and also has an answer if it's gone.
        let handle = unsafe { MonitorFromWindow(HWND(self.window.0.get() as *mut _), MONITOR_DEFAULTTONEAREST) };
        if self.monitor.as_ref().is_none_or(|known| known.handle != handle) {
            self.monitor = Some(Monitor { handle, output: output_of(handle), interval: interval_of(handle).unwrap_or(USUAL_INTERVAL) });
            self.strange_times = 0;
        }
        let output = self.monitor.as_ref().and_then(|monitor| monitor.output.as_ref());
        // SAFETY: Both of these can be called at any time.
        let result = unsafe { output.map_or_else(|| DwmFlush(), |output| output.WaitForVBlank()) };
        if result.is_err() {
            // Maybe it's another one now
            self.monitor = None;
        }
        if result.is_err() || self.last_picture.elapsed() < MIN_INTERVAL {
            thread::sleep(USUAL_INTERVAL);
        }
        let now = Instant::now();
        let time = now.duration_since(self.last_picture).as_secs_f64() / self.interval().as_secs_f64();
        self.last_picture = now;
        self.strange_times = if (0.9..1.1).contains(&time) { 0 } else { self.strange_times + 1 };
        if self.strange_times > MAX_STRANGE_TIMES {
            self.monitor = None;
        }
        now
    }

    /// Decides when to do what for the next one, by how long the game and the drawing take.
    pub fn plan(&mut self, preparing_time: Duration, drawing_time: Duration) -> Plan {
        let interval = self.interval();
        let last_end = interval.saturating_sub(TIME_BEFORE);
        let best_end = ((last_end + TIME_AFTER) / 2).max(interval.saturating_sub(EARLY_ENOUGH));

        // It shouldn't change all the time
        let limit = if self.is_late { last_end.mul_f64(0.8) } else { last_end };
        self.is_late = drawing_time > limit;
        let draw = if self.is_late { before(best_end, drawing_time, interval) } else { best_end.saturating_sub(drawing_time) };
        let last_start = interval - WAKING_TIME.min(interval / 5);
        let draw = if draw <= last_start {
            draw
        } else if draw - last_start < interval - draw {
            last_start
        } else {
            // As soon as the next one is there
            Duration::ZERO
        };
        let tell_game = before(draw, preparing_time + PATIENCE / 2, interval).min(last_start);
        Plan { tell_game, draw, patience: PATIENCE }
    }
}

/// When to begin with something that has to be done at the given time after a picture. It can be so long before that that it's after another
/// picture, since they come at regular times.
fn before(end: Duration, time: Duration, interval: Duration) -> Duration {
    let mut end = end;
    while end < time {
        end += interval.max(MIN_INTERVAL);
    }
    end - time
}

fn output_of(monitor: HMONITOR) -> Option<IDXGIOutput> {
    // SAFETY: This only looks at what there is.
    unsafe {
        let factory: IDXGIFactory1 = CreateDXGIFactory1().ok()?;
        let adapters = (0..).map_while(|i| factory.EnumAdapters1(i).ok());
        let mut outputs = adapters.flat_map(|adapter| (0..).map_while(move |i| adapter.EnumOutputs(i).ok()));
        outputs.find(|output| output.GetDesc().is_ok_and(|output| output.Monitor == monitor))
    }
}

fn interval_of(monitor: HMONITOR) -> Option<Duration> {
    let mut info = MONITORINFOEXW::default();
    info.monitorInfo.cbSize = size_of::<MONITORINFOEXW>() as u32;
    let mut mode = DEVMODEW { dmSize: size_of::<DEVMODEW>() as u16, ..Default::default() };
    // SAFETY: Both calls only fill in what they are given, which has room for it.
    let is_known = unsafe {
        GetMonitorInfoW(monitor, (&raw mut info).cast()).as_bool()
            && EnumDisplaySettingsW(PCWSTR(info.szDevice.as_ptr()), ENUM_CURRENT_SETTINGS, &mut mode).as_bool()
    };
    // Lower numbers stand for whatever is usual
    (is_known && mode.dmDisplayFrequency > 1).then(|| Duration::from_secs(1) / mode.dmDisplayFrequency)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn monitor(rate: u64) -> Monitor {
        Monitor { handle: HMONITOR::default(), output: None, interval: Duration::from_micros(1_000_000 / rate) }
    }

    /// Returns when the game is told, and when the drawing begins and ends, in microseconds after a picture of the monitor.
    fn plan(rate: u64, preparing: u64, drawing: u64) -> (u64, u64, u64) {
        let mut screen = Screen::open(WindowId(NonZeroIsize::MIN));
        screen.monitor = Some(monitor(rate));
        let plan = screen.plan(Duration::from_micros(preparing), Duration::from_micros(drawing));
        let us = |time: Duration| time.as_micros() as u64;
        (us(plan.tell_game), us(plan.draw), us(plan.draw) + drawing)
    }

    #[test]
    fn pictures_are_never_done_when_windows_takes_them() {
        for rate in [30, 50, 60, 75, 90, 120, 144, 165, 240] {
            let interval = 1_000_000 / rate;
            for drawing in (0..40_000).step_by(100) {
                let (_, begin, end) = plan(rate, 500, drawing);
                assert!(begin < interval, "{rate} Hz, {drawing} us: begins {begin} us after the last one");
                let end = end % interval;
                // At 240 Hz, there's hardly any time in between
                let (first, last) = if rate < 200 { (1_900, interval - 1_400) } else { (1_800, interval - 1_000) };
                assert!((first..=last).contains(&end), "{rate} Hz, {drawing} us: done {end} us after the last one");
            }
        }
    }

    #[test]
    fn the_game_is_ready_when_the_drawing_begins() {
        for rate in [60, 144] {
            let interval = 1_000_000 / rate;
            for (preparing, drawing) in [(100, 700), (2_000, 700), (300, 4_500), (3_000, 4_500), (8_000, 6_700), (20_000, 9_000)] {
                let (told, begin, _) = plan(rate, preparing, drawing);
                assert!(told < interval - 1_000, "{rate} Hz, {preparing} us: told {told} us after the last one");
                // It gets more time if it would have to be told right before the next one
                let spare = (begin + 3 * interval - told - preparing - 500) % interval;
                assert!(spare < 1_300, "{rate} Hz, {preparing} us: ready {spare} us too early");
            }
        }
    }

    #[test]
    fn small_changes_do_not_matter() {
        let mut screen = Screen::open(WindowId(NonZeroIsize::MIN));
        screen.monitor = Some(monitor(144));
        let mut draw = |time| screen.plan(Duration::ZERO, Duration::from_micros(time)).draw.as_micros();
        assert_eq!(draw(5_300), 0);
        let late = draw(5_600);
        assert!(late > 4_000);
        assert!(draw(5_200).abs_diff(late) < 500);
        assert_eq!(draw(4_000), 0);
    }
}
