//! Plays sounds with AAudio, like Ruffle's own app for Android does (https://github.com/ruffle-rs/ruffle-android).

use ndk::audio::{
    AudioCallbackResult, AudioDirection, AudioError, AudioFormat, AudioPerformanceMode, AudioStream, AudioStreamBuilder,
    AudioStreamState,
};
use ruffle_core::backend::audio::{
    AudioBackend, AudioMixer, DecodeError, RegisterError, SoundHandle, SoundInstanceHandle, SoundStreamInfo,
    SoundTransform, swf,
};
use ruffle_core::impl_audio_mixer_backend;
use std::time::{Duration, Instant};

const CHANNELS: u8 = 2;
const SAMPLE_RATE: u32 = 44_100;

/// How long to wait after there was no sound before trying again.
const RETRY_INTERVAL: Duration = Duration::from_secs(5);

pub struct Audio {
    mixer: AudioMixer,
    stream: Option<AudioStream>,
    playing: bool,
    next_try: Instant,
}

impl Audio {
    pub fn new() -> Self {
        Self {
            mixer: AudioMixer::new(CHANNELS, SAMPLE_RATE),
            stream: None,
            playing: false,
            next_try: Instant::now(),
        }
    }

    fn open(&self) -> Result<AudioStream, AudioError> {
        let mixer = self.mixer.proxy();
        let callback = move |_: &AudioStream, data: *mut std::ffi::c_void, frames: i32| {
            // SAFETY: AAudio passes on room for this many frames in the format that is set below.
            let samples = unsafe { std::slice::from_raw_parts_mut(data.cast::<f32>(), frames as usize * CHANNELS as usize) };
            mixer.mix(samples);
            AudioCallbackResult::Continue
        };
        let stream = AudioStreamBuilder::new()?
            .direction(AudioDirection::Output)
            .format(AudioFormat::PCM_Float)
            .channel_count(CHANNELS.into())
            .sample_rate(SAMPLE_RATE as i32)
            .performance_mode(AudioPerformanceMode::None)
            .data_callback(Box::new(callback))
            .open_stream()?;
        stream.request_start()?;
        Ok(stream)
    }

    /// Streams end when the sound goes to another device, such as headphones. Has to be called every now and then.
    pub fn keep_alive(&mut self) {
        let is_gone = self.stream.as_ref().is_none_or(|stream| stream.state() == AudioStreamState::Disconnected);
        if self.playing && is_gone && Instant::now() >= self.next_try {
            self.next_try = Instant::now() + RETRY_INTERVAL;
            self.stream = self.open().inspect_err(|e| log::warn!("No sound: {e}")).ok();
        }
    }
}

impl AudioBackend for Audio {
    impl_audio_mixer_backend!(mixer);

    fn play(&mut self) {
        self.playing = true;
        if let Some(stream) = &self.stream {
            let _ = stream.request_start();
        }
        self.keep_alive();
    }

    fn pause(&mut self) {
        self.playing = false;
        if let Some(stream) = &self.stream {
            let _ = stream.request_pause();
        }
    }
}
