//! Plays sounds with WASAPI, on a thread of its own.

use ruffle_core::backend::audio::{
    AudioBackend, AudioMixer, AudioMixerProxy, DecodeError, RegisterError, SoundHandle, SoundInstanceHandle, SoundStreamInfo,
    SoundTransform, swf,
};
use ruffle_core::impl_audio_mixer_backend;
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};
use windows::Win32::Foundation::{CloseHandle, HANDLE};
use windows::Win32::Media::Audio::{
    AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM, AUDCLNT_STREAMFLAGS_EVENTCALLBACK,
    AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY, IAudioClient, IAudioRenderClient, IMMDevice, IMMDeviceEnumerator, MMDeviceEnumerator,
    WAVEFORMATEX, eConsole, eRender,
};
use windows::Win32::System::Com::{CLSCTX_ALL, COINIT_MULTITHREADED, CoCreateInstance, CoInitializeEx, CoTaskMemFree};
use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject};
use windows::core::Result as WindowsResult;

const CHANNELS: u8 = 2;
const SAMPLE_RATE: u32 = 44_100;

/// `WAVE_FORMAT_IEEE_FLOAT`
const FLOATS: u16 = 3;

/// How much sound to have ready, in units of 100 nanoseconds.
const BUFFER_TIME: i64 = 600_000;

/// How long to wait after there was no sound before trying again.
const RETRY_INTERVAL: Duration = Duration::from_secs(5);

/// How often to look whether the sound goes to another device now, such as headphones.
const DEVICE_INTERVAL: Duration = Duration::from_secs(3);

#[derive(Clone, Copy, PartialEq)]
enum Mode {
    Playing,
    Paused,
    Ended,
}

type Control = Arc<(Mutex<Mode>, Condvar)>;

pub struct Audio {
    mixer: AudioMixer,
    control: Control,
}

impl Audio {
    pub fn new() -> Self {
        let mixer = AudioMixer::new(CHANNELS, SAMPLE_RATE);
        let control = Control::new((Mutex::new(Mode::Paused), Condvar::new()));
        let (proxy, thread_control) = (mixer.proxy(), control.clone());
        if let Err(e) = thread::Builder::new().name("sound".into()).spawn(move || run(&proxy, &thread_control)) {
            log::warn!("No sound: {e}");
        }
        Self { mixer, control }
    }

    fn switch_to(&self, mode: Mode) {
        *self.control.0.lock().unwrap() = mode;
        self.control.1.notify_all();
    }

    /// The thread takes care of that itself.
    pub fn keep_alive(&mut self) {}
}

impl Drop for Audio {
    fn drop(&mut self) {
        self.switch_to(Mode::Ended);
    }
}

impl AudioBackend for Audio {
    impl_audio_mixer_backend!(mixer);

    fn play(&mut self) {
        self.switch_to(Mode::Playing);
    }

    fn pause(&mut self) {
        self.switch_to(Mode::Paused);
    }
}

fn run(mixer: &AudioMixerProxy, control: &Control) {
    // SAFETY: Nothing else on this thread has to do with COM.
    if let Err(e) = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.ok() {
        return log::warn!("No sound: {e}");
    }
    loop {
        let mode = control.0.lock().unwrap();
        if *control.1.wait_while(mode, |mode| *mode == Mode::Paused).unwrap() == Mode::Ended {
            return;
        }
        if let Err(e) = play(mixer, control) {
            log::warn!("No sound: {e}");
            let mode = control.0.lock().unwrap();
            let _ = control.1.wait_timeout_while(mode, RETRY_INTERVAL, |mode| *mode == Mode::Playing);
        }
    }
}

/// An event that Windows tells when it's ready for more.
struct Event(HANDLE);

impl Drop for Event {
    fn drop(&mut self) {
        // SAFETY: Nobody else has this.
        let _ = unsafe { CloseHandle(self.0) };
    }
}

/// What tells a device apart from others.
fn id_of(device: &IMMDevice) -> WindowsResult<String> {
    // SAFETY: The text is only used until it's given back.
    unsafe {
        let id = device.GetId()?;
        let text = id.to_string().unwrap_or_default();
        CoTaskMemFree(Some(id.0.cast_const().cast()));
        Ok(text)
    }
}

/// Plays on the usual device, until there's another one or no sound any more.
fn play(mixer: &AudioMixerProxy, control: &Control) -> WindowsResult<()> {
    let format = WAVEFORMATEX {
        wFormatTag: FLOATS,
        nChannels: CHANNELS.into(),
        nSamplesPerSec: SAMPLE_RATE,
        nAvgBytesPerSec: SAMPLE_RATE * u32::from(CHANNELS) * 4,
        nBlockAlign: u16::from(CHANNELS) * 4,
        wBitsPerSample: 32,
        cbSize: 0,
    };
    // Devices can have any other format
    let flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;

    // SAFETY: Everything lives until the end of this, and `samples` is as large as the buffer that it stands for.
    unsafe {
        let devices: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)?;
        let device = devices.GetDefaultAudioEndpoint(eRender, eConsole)?;
        let id = id_of(&device)?;
        let client: IAudioClient = device.Activate(CLSCTX_ALL, None)?;
        client.Initialize(AUDCLNT_SHAREMODE_SHARED, flags, BUFFER_TIME, 0, &format, None)?;
        let event = Event(CreateEventW(None, false, false, None)?);
        client.SetEventHandle(event.0)?;
        let output: IAudioRenderClient = client.GetService()?;
        let size = client.GetBufferSize()?;
        client.Start()?;

        let mut checked_at = Instant::now();
        while *control.0.lock().unwrap() == Mode::Playing {
            WaitForSingleObject(event.0, 200);
            let frames = size - client.GetCurrentPadding()?;
            if frames > 0 {
                let buffer = output.GetBuffer(frames)?;
                let samples = std::slice::from_raw_parts_mut(buffer.cast::<f32>(), frames as usize * usize::from(CHANNELS));
                mixer.mix(samples);
                output.ReleaseBuffer(frames, 0)?;
            }
            if checked_at.elapsed() > DEVICE_INTERVAL {
                checked_at = Instant::now();
                if id_of(&devices.GetDefaultAudioEndpoint(eRender, eConsole)?)? != id {
                    break;
                }
            }
        }
        client.Stop()
    }
}
