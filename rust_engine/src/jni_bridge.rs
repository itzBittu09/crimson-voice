use std::ffi::{c_char, c_void, CStr};
use std::sync::atomic::Ordering;

use crate::VocalEngine;

pub type JNIEnv = *const *const *const c_void;
pub type JObject = *mut c_void;
pub type JString = *mut c_void;
pub type JBoolean = u8;
pub type JInt = i32;
pub type JLong = i64;
pub type JFloat = f32;
pub type JDouble = f64;

const IDX_GET_STRING_UTF_CHARS: usize = 169;
const IDX_RELEASE_STRING_UTF_CHARS: usize = 170;

type GetStringUtfCharsFn =
    unsafe extern "C" fn(env: JNIEnv, str_obj: JString, is_copy: *mut JBoolean) -> *const c_char;
type ReleaseStringUtfCharsFn =
    unsafe extern "C" fn(env: JNIEnv, str_obj: JString, utf: *const c_char);

unsafe fn jstring_to_string(env: JNIEnv, s: JString) -> String {
    if env.is_null() || s.is_null() {
        return String::new();
    }
    let vtable = *env;
    if vtable.is_null() {
        return String::new();
    }
    let get_fn: GetStringUtfCharsFn =
        std::mem::transmute(*vtable.add(IDX_GET_STRING_UTF_CHARS));
    let rel_fn: ReleaseStringUtfCharsFn =
        std::mem::transmute(*vtable.add(IDX_RELEASE_STRING_UTF_CHARS));

    let ptr = get_fn(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return String::new();
    }
    let out = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    rel_fn(env, s, ptr);
    out
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeConfigureBuffering(
    _env: JNIEnv,
    _thiz: JObject,
    enable_use_multichunk_buffer: JBoolean,
    enable_load_multichunk_buffer: JBoolean,
    chunk_size_bytes: JInt,
) {
    let engine = VocalEngine::global();
    let changed_chunk_size = engine.cache.configure(
        enable_use_multichunk_buffer != 0,
        enable_load_multichunk_buffer != 0,
        chunk_size_bytes.max(4096) as usize,
    );
    if changed_chunk_size {
        if let Ok(proj) = engine.project.read() {
            for track in &proj.tracks {
                let max_tick = track
                    .notes
                    .iter()
                    .map(|n| n.start_tick.saturating_add(n.duration_ticks))
                    .max()
                    .unwrap_or(0);
                if max_tick > 0 {
                    engine.debounce_worker.mark_dirty(&track.track_id, 0, max_tick);
                }
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeNotifyDirtySpan(
    env: JNIEnv,
    _thiz: JObject,
    _project_id: JString,
    track_id: JString,
    start_tick: JLong,
    end_tick: JLong,
) {
    let tid = jstring_to_string(env, track_id);
    if tid.is_empty() {
        return;
    }
    let start = start_tick.max(0) as u64;
    let end = end_tick.max(start_tick).max(0) as u64;
    VocalEngine::global()
        .debounce_worker
        .mark_dirty(&tid, start, end);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativePreviewNote(
    env: JNIEnv,
    _thiz: JObject,
    _track_id: JString,
    midi_note: JInt,
    lyric: JString,
    phonemes_csv: JString,
    voicebank_path: JString,
) {
    let lyric_s = jstring_to_string(env, lyric);
    let phonemes_s = jstring_to_string(env, phonemes_csv);
    let vb_path = jstring_to_string(env, voicebank_path);
    let phonemes: Vec<String> = phonemes_s
        .split(',')
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    let midi = midi_note.clamp(0, 127) as u8;
    VocalEngine::global().preview_note(midi, &lyric_s, &phonemes, &vb_path);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeSetTransport(
    _env: JNIEnv,
    _thiz: JObject,
    is_playing: JBoolean,
    playhead_tick: JLong,
    loop_enabled: JBoolean,
    loop_start_tick: JLong,
    loop_end_tick: JLong,
    tempo_bpm: JDouble,
    ppq: JInt,
) {
    let engine = VocalEngine::global();
    let playing = is_playing != 0;
    if playing {
        engine.audio_out.ensure_started();
    }
    engine.audio_out.ctx.set_transport(
        playing,
        playhead_tick.max(0) as u64,
        loop_enabled != 0,
        loop_start_tick.max(0) as u64,
        loop_end_tick.max(0) as u64,
        tempo_bpm,
        ppq.max(96) as u32,
    );
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeSyncMixerChannel(
    env: JNIEnv,
    _thiz: JObject,
    track_id: JString,
    volume: JFloat,
    pan: JFloat,
    mute: JBoolean,
    solo: JBoolean,
) {
    let tid = jstring_to_string(env, track_id);
    if tid.is_empty() {
        return;
    }
    VocalEngine::global()
        .cache
        .update_mixer(&tid, volume, pan, mute != 0, solo != 0);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeCaptureAudioSnapshot(
    env: JNIEnv,
    _thiz: JObject,
    snapshot_id: JString,
    track_id: JString,
    start_tick: JLong,
    end_tick: JLong,
    _multichunk_mode: JBoolean,
) {
    let sid = jstring_to_string(env, snapshot_id);
    let tid = jstring_to_string(env, track_id);
    if sid.is_empty() || tid.is_empty() {
        return;
    }
    let engine = VocalEngine::global();
    let (ppq, tempo_bpm) = engine
        .project
        .read()
        .map(|p| (p.ppq, p.tempo_bpm))
        .unwrap_or((480, 120.0));
    if let Ok(mut h) = engine.history.lock() {
        h.capture_snapshot_by_id(
            &sid,
            &tid,
            start_tick.max(0) as u64,
            end_tick.max(start_tick).max(0) as u64,
            ppq,
            tempo_bpm,
            &engine.cache,
        );
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeRestoreAudioSnapshot(
    env: JNIEnv,
    _thiz: JObject,
    snapshot_id: JString,
) -> JBoolean {
    let sid = jstring_to_string(env, snapshot_id);
    if sid.is_empty() {
        return 0;
    }
    let engine = VocalEngine::global();
    let ok = engine
        .history
        .lock()
        .map(|mut h| h.restore_snapshot_by_id(&sid, &engine.cache))
        .unwrap_or(false);
    if ok {
        1
    } else {
        0
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeReleaseAudioSnapshot(
    env: JNIEnv,
    _thiz: JObject,
    snapshot_id: JString,
) {
    let sid = jstring_to_string(env, snapshot_id);
    if sid.is_empty() {
        return;
    }
    if let Ok(mut h) = VocalEngine::global().history.lock() {
        h.release_snapshot_by_id(&sid);
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeLoadProjectJson(
    env: JNIEnv,
    _thiz: JObject,
    _project_id: JString,
    project_json: JString,
) -> JBoolean {
    let json = jstring_to_string(env, project_json);
    if json.is_empty() {
        return 0;
    }
    if VocalEngine::global()
        .load_project_json(&json, true)
        .is_ok()
    {
        1
    } else {
        0
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeUpdateProjectJson(
    env: JNIEnv,
    _thiz: JObject,
    _project_id: JString,
    project_json: JString,
) -> JBoolean {
    let json = jstring_to_string(env, project_json);
    if json.is_empty() {
        return 0;
    }
    if VocalEngine::global()
        .load_project_json(&json, false)
        .is_ok()
    {
        1
    } else {
        0
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeSetAndroidPauseRequested(
    _env: JNIEnv,
    _thiz: JObject,
    paused: JBoolean,
) {
    VocalEngine::global()
        .audio_out
        .ctx
        .android_pause_requested
        .store(paused != 0, Ordering::Release);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_example_crimsonvoice_engine_VocalEngineBridge_nativeGetPlayheadTick(
    _env: JNIEnv,
    _thiz: JObject,
) -> JLong {
    VocalEngine::global()
        .audio_out
        .ctx
        .current_playhead_tick() as JLong
}
