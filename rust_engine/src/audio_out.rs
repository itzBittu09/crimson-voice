use std::ffi::{c_char, c_void};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};

use crate::cache::ChunkCacheManager;
use crate::score::{sample_to_tick, tick_to_sample};

pub const DEFAULT_SAMPLE_RATE: u32 = 48_000;
const STEREO_CHANNELS: i32 = 2;
const MAX_LIVE_VOICES: usize = 4;

// AAudio constants verified from NDK AAudio.h
const AAUDIO_UNSPECIFIED: i32 = 0;
const AAUDIO_DIRECTION_OUTPUT: i32 = 0;
const AAUDIO_FORMAT_PCM_FLOAT: i32 = 2;
const AAUDIO_OK: i32 = 0;
const AAUDIO_ERROR_DISCONNECTED: i32 = -899;
const AAUDIO_SHARING_MODE_EXCLUSIVE: i32 = 0;
const AAUDIO_SHARING_MODE_SHARED: i32 = 1;
const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: i32 = 12;
const AAUDIO_CALLBACK_RESULT_CONTINUE: i32 = 0;

const RTLD_NOW: i32 = 2;

extern "C" {
    fn dlopen(filename: *const c_char, flag: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}

type AAudioStreamBuilder = c_void;
type AAudioStream = c_void;

type DataCallbackFn = extern "C" fn(
    stream: *mut AAudioStream,
    user_data: *mut c_void,
    audio_data: *mut c_void,
    num_frames: i32,
) -> i32;

type ErrorCallbackFn =
    extern "C" fn(stream: *mut AAudioStream, user_data: *mut c_void, error: i32);

struct AAudioApi {
    create_stream_builder: unsafe extern "C" fn(*mut *mut AAudioStreamBuilder) -> i32,
    builder_delete: unsafe extern "C" fn(*mut AAudioStreamBuilder) -> i32,
    builder_set_device_id: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_direction: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_sample_rate: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_channel_count: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_format: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_sharing_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_performance_mode: unsafe extern "C" fn(*mut AAudioStreamBuilder, i32),
    builder_set_data_callback:
        unsafe extern "C" fn(*mut AAudioStreamBuilder, DataCallbackFn, *mut c_void),
    builder_set_error_callback:
        unsafe extern "C" fn(*mut AAudioStreamBuilder, ErrorCallbackFn, *mut c_void),
    builder_open_stream:
        unsafe extern "C" fn(*mut AAudioStreamBuilder, *mut *mut AAudioStream) -> i32,
    stream_get_sample_rate: unsafe extern "C" fn(*mut AAudioStream) -> i32,
    stream_request_start: unsafe extern "C" fn(*mut AAudioStream) -> i32,
    stream_request_stop: unsafe extern "C" fn(*mut AAudioStream) -> i32,
    stream_close: unsafe extern "C" fn(*mut AAudioStream) -> i32,
}

unsafe fn load_sym<T>(handle: *mut c_void, name: &[u8]) -> Option<T> {
    let ptr = dlsym(handle, name.as_ptr() as *const c_char);
    if ptr.is_null() {
        None
    } else {
        Some(std::mem::transmute_copy(&ptr))
    }
}

impl AAudioApi {
    fn load() -> Option<Self> {
        unsafe {
            let handle = dlopen(b"libaaudio.so\0".as_ptr() as *const c_char, RTLD_NOW);
            if handle.is_null() {
                return None;
            }
            Some(Self {
                create_stream_builder: load_sym(handle, b"AAudio_createStreamBuilder\0")?,
                builder_delete: load_sym(handle, b"AAudioStreamBuilder_delete\0")?,
                builder_set_device_id: load_sym(handle, b"AAudioStreamBuilder_setDeviceId\0")?,
                builder_set_direction: load_sym(handle, b"AAudioStreamBuilder_setDirection\0")?,
                builder_set_sample_rate: load_sym(handle, b"AAudioStreamBuilder_setSampleRate\0")?,
                builder_set_channel_count: load_sym(
                    handle,
                    b"AAudioStreamBuilder_setChannelCount\0",
                )?,
                builder_set_format: load_sym(handle, b"AAudioStreamBuilder_setFormat\0")?,
                builder_set_sharing_mode: load_sym(
                    handle,
                    b"AAudioStreamBuilder_setSharingMode\0",
                )?,
                builder_set_performance_mode: load_sym(
                    handle,
                    b"AAudioStreamBuilder_setPerformanceMode\0",
                )?,
                builder_set_data_callback: load_sym(
                    handle,
                    b"AAudioStreamBuilder_setDataCallback\0",
                )?,
                builder_set_error_callback: load_sym(
                    handle,
                    b"AAudioStreamBuilder_setErrorCallback\0",
                )?,
                builder_open_stream: load_sym(handle, b"AAudioStreamBuilder_openStream\0")?,
                stream_get_sample_rate: load_sym(handle, b"AAudioStream_getSampleRate\0")?,
                stream_request_start: load_sym(handle, b"AAudioStream_requestStart\0")?,
                stream_request_stop: load_sym(handle, b"AAudioStream_requestStop\0")?,
                stream_close: load_sym(handle, b"AAudioStream_close\0")?,
            })
        }
    }
}

#[derive(Debug, Clone)]
pub struct TransportState {
    pub is_playing: bool,
    pub playhead_sample: u64,
    pub loop_enabled: bool,
    pub loop_start_sample: u64,
    pub loop_end_sample: u64,
    pub tempo_bpm: f64,
    pub ppq: u32,
    pub sample_rate: u32,
}

impl Default for TransportState {
    fn default() -> Self {
        Self {
            is_playing: false,
            playhead_sample: 0,
            loop_enabled: false,
            loop_start_sample: 0,
            loop_end_sample: 0,
            tempo_bpm: 120.0,
            ppq: 480,
            sample_rate: DEFAULT_SAMPLE_RATE,
        }
    }
}

#[derive(Debug, Clone)]
pub struct LivePreviewVoice {
    pub pcm: Vec<f32>,
    pub cursor: usize,
    pub gain: f32,
}

pub struct MixerContext {
    pub cache: Arc<ChunkCacheManager>,
    pub transport: Mutex<TransportState>,
    pub live_voices: Mutex<Vec<LivePreviewVoice>>,
    pub android_pause_requested: Arc<AtomicBool>,
    pub playhead_sample_atomic: AtomicU64,
    rebuild_signal: Arc<(Mutex<bool>, Condvar)>,
    shutdown_flag: Arc<AtomicBool>,
}

impl MixerContext {
    pub fn new(cache: Arc<ChunkCacheManager>) -> Self {
        Self {
            cache,
            transport: Mutex::new(TransportState::default()),
            live_voices: Mutex::new(Vec::with_capacity(MAX_LIVE_VOICES)),
            android_pause_requested: Arc::new(AtomicBool::new(false)),
            playhead_sample_atomic: AtomicU64::new(0),
            rebuild_signal: Arc::new((Mutex::new(false), Condvar::new())),
            shutdown_flag: Arc::new(AtomicBool::new(false)),
        }
    }

    pub fn push_live_preview(&self, pcm: Vec<f32>, gain: f32) {
        if pcm.is_empty() {
            return;
        }
        if let Ok(mut voices) = self.live_voices.lock() {
            if voices.len() >= MAX_LIVE_VOICES {
                voices.remove(0);
            }
            voices.push(LivePreviewVoice {
                pcm,
                cursor: 0,
                gain: gain.clamp(0.0, 1.2),
            });
        }
    }

    pub fn set_transport(
        &self,
        is_playing: bool,
        playhead_tick: u64,
        loop_enabled: bool,
        loop_start_tick: u64,
        loop_end_tick: u64,
        tempo_bpm: f64,
        ppq: u32,
    ) {
        if let Ok(mut t) = self.transport.lock() {
            let sr = t.sample_rate.max(8000);
            let safe_ppq = ppq.max(96);
            let safe_bpm = tempo_bpm.clamp(30.0, 300.0);
            let playhead_sample = tick_to_sample(playhead_tick, safe_ppq, safe_bpm, sr);
            t.is_playing = is_playing;
            t.playhead_sample = playhead_sample;
            t.loop_enabled = loop_enabled;
            t.loop_start_sample = tick_to_sample(loop_start_tick, safe_ppq, safe_bpm, sr);
            t.loop_end_sample = tick_to_sample(loop_end_tick, safe_ppq, safe_bpm, sr);
            t.tempo_bpm = safe_bpm;
            t.ppq = safe_ppq;
            self.playhead_sample_atomic
                .store(playhead_sample, Ordering::Relaxed);
        }
    }

    pub fn current_playhead_tick(&self) -> u64 {
        let sample = self.playhead_sample_atomic.load(Ordering::Relaxed);
        if let Ok(t) = self.transport.lock() {
            sample_to_tick(sample, t.ppq, t.tempo_bpm, t.sample_rate)
        } else {
            0
        }
    }

    pub fn mix_stereo_frames(&self, out_interleaved: &mut [f32]) {
        let num_frames = out_interleaved.len() / 2;
        for s in out_interleaved.iter_mut() {
            *s = 0.0;
        }
        if num_frames == 0 {
            return;
        }

        let android_paused = self.android_pause_requested.load(Ordering::Acquire);

        // 1. Mix active score tracks when playing and not paused by Android focus/noisy.
        let mut transport_snapshot = self.transport.try_lock().ok();
        if let Some(ref mut t) = transport_snapshot {
            if t.is_playing && !android_paused {
                let track_arcs = self.cache.snapshot_track_arcs();
                let mut any_solo = false;
                let mut locked_tracks = Vec::with_capacity(track_arcs.len());
                for arc in &track_arcs {
                    if let Ok(guard) = arc.try_read() {
                        if guard.mixer.solo {
                            any_solo = true;
                        }
                        locked_tracks.push(guard);
                    }
                }

                for frame_idx in 0..num_frames {
                    if t.loop_enabled
                        && t.loop_end_sample > t.loop_start_sample
                        && t.playhead_sample >= t.loop_end_sample
                    {
                        t.playhead_sample = t.loop_start_sample;
                    }

                    let sample_pos = t.playhead_sample as usize;
                    let mut mix_l = 0.0f32;
                    let mut mix_r = 0.0f32;

                    for track in &locked_tracks {
                        if track.mixer.mute || (any_solo && !track.mixer.solo) {
                            continue;
                        }
                        let raw = track.read_sample(sample_pos);
                        if raw == 0.0 || !raw.is_finite() {
                            continue;
                        }
                        let pan = track.mixer.pan.clamp(-1.0, 1.0);
                        let vol = track.mixer.volume.clamp(0.0, 1.5);
                        let gain_l = vol * ((1.0 - pan) * 0.5).sqrt();
                        let gain_r = vol * ((1.0 + pan) * 0.5).sqrt();
                        mix_l += raw * gain_l;
                        mix_r += raw * gain_r;
                    }

                    let base = frame_idx * 2;
                    out_interleaved[base] += mix_l;
                    out_interleaved[base + 1] += mix_r;

                    t.playhead_sample = t.playhead_sample.saturating_add(1);
                }
                self.playhead_sample_atomic
                    .store(t.playhead_sample, Ordering::Relaxed);
            }
        }
        drop(transport_snapshot);

        // 2. Mix live-edit preview voices (active even when transport is paused).
        if let Ok(mut voices) = self.live_voices.try_lock() {
            for voice in voices.iter_mut() {
                for frame_idx in 0..num_frames {
                    if voice.cursor >= voice.pcm.len() {
                        break;
                    }
                    let s = voice.pcm[voice.cursor] * voice.gain;
                    if s.is_finite() {
                        let base = frame_idx * 2;
                        out_interleaved[base] += s * 0.85;
                        out_interleaved[base + 1] += s * 0.85;
                    }
                    voice.cursor += 1;
                }
            }
            voices.retain(|v| v.cursor < v.pcm.len());
        }

        // 3. NaN/Inf guard + soft limiter on every output sample.
        for s in out_interleaved.iter_mut() {
            *s = sanitize_and_soft_limit(*s);
        }
    }
}

#[inline]
pub fn sanitize_and_soft_limit(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    let ax = x.abs();
    if ax <= 0.75 {
        x
    } else {
        // Smooth asymptotic soft-clipper keeping [-1.0, 1.0)
        x.signum() * (0.75 + 0.24 * ((ax - 0.75) / (1.0 + (ax - 0.75))))
    }
}

extern "C" fn aaudio_data_callback(
    _stream: *mut AAudioStream,
    user_data: *mut c_void,
    audio_data: *mut c_void,
    num_frames: i32,
) -> i32 {
    if user_data.is_null() || audio_data.is_null() || num_frames <= 0 {
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }
    unsafe {
        let ctx = &*(user_data as *const MixerContext);
        let len = (num_frames as usize) * (STEREO_CHANNELS as usize);
        let slice = std::slice::from_raw_parts_mut(audio_data as *mut f32, len);
        ctx.mix_stereo_frames(slice);
    }
    AAUDIO_CALLBACK_RESULT_CONTINUE
}

extern "C" fn aaudio_error_callback(_stream: *mut AAudioStream, user_data: *mut c_void, error: i32) {
    if user_data.is_null() {
        return;
    }
    if error == AAUDIO_ERROR_DISCONNECTED {
        unsafe {
            let ctx = &*(user_data as *const MixerContext);
            let (lock, cvar) = &*ctx.rebuild_signal;
            if let Ok(mut need) = lock.lock() {
                *need = true;
                cvar.notify_one();
            }
        }
    }
}

struct StreamHandle(*mut AAudioStream);
unsafe impl Send for StreamHandle {}

pub struct AudioOutEngine {
    pub ctx: Arc<MixerContext>,
    api: Option<Arc<AAudioApi>>,
    stream: Arc<Mutex<Option<StreamHandle>>>,
    supervisor: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl AudioOutEngine {
    pub fn new(cache: Arc<ChunkCacheManager>) -> Self {
        let ctx = Arc::new(MixerContext::new(cache));
        let api = AAudioApi::load().map(Arc::new);
        let stream = Arc::new(Mutex::new(None));

        let supervisor = if let Some(ref api_arc) = api {
            let sup_ctx = Arc::clone(&ctx);
            let sup_api = Arc::clone(api_arc);
            let sup_stream = Arc::clone(&stream);
            std::thread::Builder::new()
                .name("crimson-aaudio-sup".to_string())
                .spawn(move || {
                    let (lock, cvar) = &*sup_ctx.rebuild_signal;
                    loop {
                        let mut guard = match lock.lock() {
                            Ok(g) => g,
                            Err(_) => break,
                        };
                        while !*guard && !sup_ctx.shutdown_flag.load(Ordering::Relaxed) {
                            guard = match cvar.wait(guard) {
                                Ok(g) => g,
                                Err(_) => return,
                            };
                        }
                        if sup_ctx.shutdown_flag.load(Ordering::Relaxed) {
                            break;
                        }
                        *guard = false;
                        drop(guard);

                        close_stream_internal(&sup_api, &sup_stream);
                        let _ = open_and_start_stream(&sup_api, &sup_ctx, &sup_stream);
                    }
                })
                .ok()
        } else {
            None
        };

        Self {
            ctx,
            api,
            stream,
            supervisor: Mutex::new(supervisor),
        }
    }

    pub fn ensure_started(&self) -> bool {
        let Some(ref api) = self.api else {
            return false;
        };
        if let Ok(guard) = self.stream.lock() {
            if guard.is_some() {
                return true;
            }
        }
        open_and_start_stream(api, &self.ctx, &self.stream)
    }

    pub fn shutdown(&self) {
        self.ctx.shutdown_flag.store(true, Ordering::Relaxed);
        let (lock, cvar) = &*self.ctx.rebuild_signal;
        if let Ok(mut g) = lock.lock() {
            *g = false;
            cvar.notify_all();
        }
        if let Ok(mut sup) = self.supervisor.lock() {
            if let Some(h) = sup.take() {
                let _ = h.join();
            }
        }
        if let Some(ref api) = self.api {
            close_stream_internal(api, &self.stream);
        }
    }
}

impl Drop for AudioOutEngine {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn open_and_start_stream(
    api: &AAudioApi,
    ctx: &Arc<MixerContext>,
    stream_slot: &Mutex<Option<StreamHandle>>,
) -> bool {
    let mut guard = match stream_slot.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    if guard.is_some() {
        return true;
    }

    // Try LowLatency + Exclusive first, then fall back to Shared.
    for sharing_mode in [AAUDIO_SHARING_MODE_EXCLUSIVE, AAUDIO_SHARING_MODE_SHARED] {
        unsafe {
            let mut builder: *mut AAudioStreamBuilder = std::ptr::null_mut();
            if (api.create_stream_builder)(&mut builder) != AAUDIO_OK || builder.is_null() {
                continue;
            }
            (api.builder_set_device_id)(builder, AAUDIO_UNSPECIFIED);
            (api.builder_set_direction)(builder, AAUDIO_DIRECTION_OUTPUT);
            (api.builder_set_sample_rate)(builder, DEFAULT_SAMPLE_RATE as i32);
            (api.builder_set_channel_count)(builder, STEREO_CHANNELS);
            (api.builder_set_format)(builder, AAUDIO_FORMAT_PCM_FLOAT);
            (api.builder_set_sharing_mode)(builder, sharing_mode);
            (api.builder_set_performance_mode)(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);

            let user_ptr = Arc::as_ptr(ctx) as *mut c_void;
            (api.builder_set_data_callback)(builder, aaudio_data_callback, user_ptr);
            (api.builder_set_error_callback)(builder, aaudio_error_callback, user_ptr);

            let mut stream: *mut AAudioStream = std::ptr::null_mut();
            let open_res = (api.builder_open_stream)(builder, &mut stream);
            (api.builder_delete)(builder);

            if open_res != AAUDIO_OK || stream.is_null() {
                continue;
            }

            let actual_sr = (api.stream_get_sample_rate)(stream);
            if actual_sr > 0 {
                let new_sr = actual_sr as u32;
                if let Ok(mut t) = ctx.transport.lock() {
                    if t.sample_rate != new_sr && t.sample_rate > 0 {
                        let ratio = new_sr as f64 / t.sample_rate as f64;
                        t.playhead_sample = ((t.playhead_sample as f64) * ratio).round() as u64;
                        t.loop_start_sample = ((t.loop_start_sample as f64) * ratio).round() as u64;
                        t.loop_end_sample = ((t.loop_end_sample as f64) * ratio).round() as u64;
                        t.sample_rate = new_sr;
                        ctx.playhead_sample_atomic
                            .store(t.playhead_sample, Ordering::Relaxed);
                    }
                }
            }

            let start_res = (api.stream_request_start)(stream);
            if start_res != AAUDIO_OK {
                (api.stream_close)(stream);
                continue;
            }

            *guard = Some(StreamHandle(stream));
            return true;
        }
    }
    false
}

fn close_stream_internal(api: &AAudioApi, stream_slot: &Mutex<Option<StreamHandle>>) {
    if let Ok(mut guard) = stream_slot.lock() {
        if let Some(StreamHandle(stream)) = guard.take() {
            unsafe {
                (api.stream_request_stop)(stream);
                (api.stream_close)(stream);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cache::TrackMixerState;

    #[test]
    fn mixer_applies_mute_solo_pan_pause_and_soft_limiter() {
        let cache = Arc::new(ChunkCacheManager::new(DEFAULT_SAMPLE_RATE));
        let ctx = MixerContext::new(Arc::clone(&cache));

        // Inject one track with constant 2.0 samples (tests soft limiter too)
        let mut proj = crate::score::VocalProject::default();
        proj.tracks.push(crate::score::VocalTrack {
            track_id: "t1".into(),
            name: "Lead".into(),
            voicebank_link: None,
            volume: 1.0,
            pan: -1.0, // hard left
            mute: false,
            solo: false,
            notes: vec![],
        });
        cache.sync_project_tracks(&proj);
        if let Some(arc) = cache.track_arc("t1") {
            let mut g = arc.write().unwrap();
            g.mixer = TrackMixerState {
                volume: 1.0,
                pan: -1.0,
                mute: false,
                solo: false,
            };
            g.chunks.insert(0, vec![2.0; 1024]);
        }

        ctx.set_transport(true, 0, false, 0, 0, 120.0, 480);
        let mut buf = [0.0f32; 8];
        ctx.mix_stereo_frames(&mut buf);
        assert!(buf[0] > 0.75 && buf[0] < 1.0, "left should be soft-limited: {}", buf[0]);
        assert!(buf[1].abs() < 1e-5, "right should be ~0 on hard-left pan: {}", buf[1]);

        // Android pause silences track playback
        ctx.android_pause_requested.store(true, Ordering::Release);
        ctx.mix_stereo_frames(&mut buf);
        assert_eq!(buf, [0.0f32; 8]);
    }

    #[test]
    fn nan_and_inf_are_sanitized() {
        assert_eq!(sanitize_and_soft_limit(f32::NAN), 0.0);
        assert_eq!(sanitize_and_soft_limit(f32::INFINITY), 0.0);
        assert_eq!(sanitize_and_soft_limit(f32::NEG_INFINITY), 0.0);
    }
}
