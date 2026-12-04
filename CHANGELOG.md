# Changelog

All notable changes to **Crimson Voice** are documented in this file.

## [Unreleased] - 2026-12-04

### Added
- **UTAU/Arpasing DSP Synthesis Upgrade (`rust_engine/src/voicebank.rs`)**:
  - **Recorded Pitch Normalization**: Added `base_midi_hint` inference from pitch subfolders/filenames (`infer_midi_from_rel_path`, e.g., `G3`, `C#4`, `F4`) and `.frq` header average F0 parsing (`read_utau_frq_avg_hz` reading `FREQ0003` at byte offset 12) via `resolve_source_f0_hz`.
  - **Formant-Preserving TD-PSOLA Pitch Shifting**: Replaced raw playback-rate resampling in `synthesize_from_utau_sample` with time-domain pitch-synchronous overlap-add (`extract_pitch_marks` + Hann-windowed OLA grains normalized by window weight sum) to preserve vocal formants across octaves without chipmunk distortion.
  - **`oto.ini` Timing Anchors & Equal-Power Crossfades**: Kept `offset` to `offset + consonant` unstretched at 1.0x speed, ping-ponged only the steady vowel region (`consonant_end..cutoff`) via phase-locked TD-PSOLA, aligned `preutterance_ms` and `overlap_ms` in `synthesize_concatenated_utau_segments`, and switched segment crossfades to equal-power sine/cosine ramps.
  - **Smooth Note Envelopes & Pitch Continuity**: Added smooth cosine attack/release de-click ramps at note boundaries, continuous note-level pitch/vibrato evaluation (`evaluate_target_hz_at_sample`) across concatenated segments, and one-pole portamento smoothing.
  - **Unit Tests**: Added `infers_subfolder_pitch_and_parses_frq_header` and `td_psola_preserves_consonant_and_shifts_pitch_cleanly`.
- **Rust G2P (`rust_engine/src/g2p.rs`)**: Expanded Japanese kana mapping (small `ya`/`yu`/`yo` palatalization, `sokuon`) and English G2P mapping (common words, onset/vowel/coda clusters).
- **Shift-JIS `oto.ini` Normalization (`app/src/main/kotlin/com/example/crimsonvoice/data/VoicebankRepository.kt`)**: Added `normalizeOtoIniToUtf8` to automatically convert non-UTF-8 (Shift-JIS / CP932) `oto.ini` files to UTF-8 during voicebank inspection/import.

### Changed
- **Lazy Voicebank Loading & Alias Matching (`rust_engine/src/voicebank.rs`, `rust_engine/src/lib.rs`)**:
  - Replaced eager loading of all `.wav` files in `LoadedVoicebank::load_from_dir` with case-insensitive path indexing and an on-demand bounded WAV cache (`MAX_CACHED_WAVS_PER_VB = 64`).
  - Wrapped `LoadedVoicebank` in `Arc<LoadedVoicebank>` in `VoicebankLibrary` to eliminate deep cloning during synthesis and live preview.
  - Added VCV/prefix fallback matching in `LoadedVoicebank::find_entry`.
- **Chunked Synthesis Optimization (`rust_engine/src/cache.rs`, `rust_engine/src/jni_bridge.rs`)**:
  - Updated `ChunkCacheManager::resynthesize_span` to synthesize each overlapping note once per span and slice into 4 KB chunks (`slice_notes_into_chunk`), avoiding redundant per-chunk synthesis.
  - Updated `ChunkCacheManager::configure` and `nativeConfigureBuffering` to re-mark dirty spans when `chunk_size_bytes` changes.
- **Playback & Live Playback (`rust_engine/src/audio_out.rs`, `app/src/main/kotlin/com/example/crimsonvoice/state/ProjectSessionState.kt`)**:
  - Rescaled `playhead_sample`, `loop_start_sample`, `loop_end_sample`, and `playhead_sample_atomic` in `open_and_start_stream` if AAudio opens at a different sample rate.
  - Dispatched `triggerLiveNotePreview` and `triggerMidiKeyPreview` off the UI thread via `Dispatchers.Default`.
  - Synced `startPlaybackTicker` with `engineBridge.getPlayheadTick()` when the native Rust engine is loaded.
- **UI & Navigation (`app/src/main/AndroidManifest.xml`, `MainActivity.kt`, `ProjectComposerActivity.kt`, `PianoRollActivity.kt`)**:
  - Added `android:launchMode="singleTop"` to `SettingsActivity`, `ProjectComposerActivity`, and `PianoRollActivity` to prevent duplicate stacked activities on rapid taps.
  - Moved project and voicebank directory listing in `MainActivity` and `ProjectComposerActivity` to `Dispatchers.IO`.
  - Added `onResume` voicebank refresh in `ProjectComposerActivity` so changes made in `SettingsActivity` appear immediately.
  - Replaced per-recomposition disk `walkTopDown()` checks in `ProjectComposerScreen` with in-memory `voicebanks` matching and preserved `deferredVoicebankTrackIds` with `rememberSaveable`.
  - Paused playback when leaving `ProjectComposerActivity` and removed redundant `onStop()` saves in `ProjectComposerActivity` and `PianoRollActivity`.
- **Native Binary (`app/src/main/jniLibs/arm64-v8a/libvocal_engine.so`)**: Recompiled `vocal_engine` for `aarch64-linux-android` and updated the packaged `.so` (3,176,208 -> 3,430,192 bytes).
