//! When the screen shows another picture, as far as Android tells.

use super::WindowId;
use crate::vsync::Plan;
use ndk::looper::ThreadLooper;
use std::ffi::{c_long, c_void};
use std::thread;
use std::time::{Duration, Instant};

/// In case Android doesn't tell.
const USUAL_INTERVAL: Duration = Duration::from_micros(16_667);

/// Android calls back while the thread waits here.
pub struct Screen(ThreadLooper);

impl Screen {
    /// For the current thread.
    pub fn open(_: WindowId) -> Self {
        Self(ThreadLooper::prepare())
    }

    /// Android takes pictures whenever they are ready.
    pub fn plan(&mut self, _preparing_time: Duration, _drawing_time: Duration) -> Plan {
        Plan { tell_game: Duration::ZERO, draw: Duration::ZERO, patience: Duration::ZERO }
    }

    /// Waits until it's time for the next picture.
    pub fn next_picture(&mut self) -> Instant {
        unsafe extern "C" fn on_frame(time: c_long, data: *mut c_void) {
            // SAFETY: This is the variable below.
            unsafe { *data.cast::<Option<c_long>>() = Some(time) };
        }

        // SAFETY: The thread has a looper.
        let choreographer = unsafe { ndk_sys::AChoreographer_getInstance() };
        if choreographer.is_null() {
            thread::sleep(USUAL_INTERVAL);
            return Instant::now();
        }
        let mut frame_time: Option<c_long> = None;
        let data = &raw mut frame_time;
        // SAFETY: This thread is the only one that `on_frame` can be called on, which happens during the calls to `poll_once`.
        // Until then, the variable stays where it is.
        unsafe { ndk_sys::AChoreographer_postFrameCallback(choreographer, Some(on_frame), data.cast()) };
        loop {
            // SAFETY: See above.
            if let Some(time) = unsafe { data.read() } {
                // Android's times are those of this clock, but those of `Instant` don't have to be.
                let mut now = libc::timespec { tv_sec: 0, tv_nsec: 0 };
                // SAFETY: The call only fills in the time.
                unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut now) };
                let passed = now.tv_sec * 1_000_000_000 + now.tv_nsec - time;
                let passed = Duration::from_nanos(passed.max(0) as u64);
                return Instant::now().checked_sub(passed).unwrap_or_else(Instant::now);
            }
            if self.0.poll_once().is_err() {
                thread::sleep(USUAL_INTERVAL);
                return Instant::now();
            }
        }
    }
}
