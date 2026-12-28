//! A surface of an app, AAudio, and what's known about the processor of the phone.

mod audio;
mod cores;
mod samples;
mod screen;

pub use audio::Audio;
pub use cores::{FastCores, raise_priority};
pub use samples::Samples;
pub use screen::Screen;

use ndk::native_window::NativeWindow;
use ruffle_render_wgpu::pipeline_cache;
use std::path::Path;
use wgpu::Backends;
use wgpu::rwh::{AndroidDisplayHandle, HasWindowHandle, RawDisplayHandle};

/// The ways to draw, the best one first. Vulkan makes for the least work, but isn't there on all phones.
pub fn backends() -> Vec<Backends> {
    vec![Backends::VULKAN, Backends::GL]
}

/// The calling thread's time on the processor, without any waits.
pub fn thread_cpu() -> Option<std::time::Duration> {
    let mut time = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: The call only writes to the given timespec.
    let status = unsafe { libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, &mut time) };
    (status == 0).then(|| std::time::Duration::new(time.tv_sec as u64, time.tv_nsec as u32))
}

/// Phones have enough to do without another picture in between.
pub const SHOWS_DRAGS_BEFORE_FRAMES: bool = false;

/// There's nothing to prepare.
pub fn set_up() {}

/// Whether the game doesn't notice either that somebody looks at it but does nothing.
pub const STAYS_CONNECTED: bool = false;

/// The drivers of phones leave it to the app to keep what they have compiled.
pub fn set_pipeline_folder(data_folder: &Path) {
    pipeline_cache::set_folder(data_folder.with_file_name("pipelines"));
}

/// What `Screen` has to know about a window. Here, that's nothing, since Android knows by itself which screen the app is on.
#[derive(Clone, Copy)]
pub struct WindowId;

/// What the game is drawn on. The surface is there for as long as this is.
pub struct Window(pub NativeWindow);

impl Window {
    /// The width and height in pixels, as long as there's anything of it.
    pub fn size(&self) -> Option<(u32, u32)> {
        let (width, height) = (self.0.width(), self.0.height());
        (width > 0 && height > 0).then_some((width as u32, height as u32))
    }

    pub fn id(&self) -> WindowId {
        WindowId
    }

    pub fn target(&self) -> wgpu::SurfaceTargetUnsafe {
        wgpu::SurfaceTargetUnsafe::RawHandle {
            raw_display_handle: Some(RawDisplayHandle::Android(AndroidDisplayHandle::new())),
            raw_window_handle: self.0.window_handle().expect("a window always has a handle").as_raw(),
        }
    }
}
