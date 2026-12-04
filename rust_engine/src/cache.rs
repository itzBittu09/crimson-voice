use std::collections::{BTreeMap, HashMap};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, RwLock};
use std::time::{Duration, Instant};

use crate::g2p::G2pRegistry;
use crate::score::{tick_to_sample, VocalProject, VocalTrack};
use crate::voicebank::{synthesize_note_pcm, LoadedVoicebank, VoicebankLibrary};

pub const PAGE_SIZE_BYTES: usize = 4096;
pub const DEFAULT_CHUNK_SAMPLES: usize = PAGE_SIZE_BYTES / std::mem::size_of::<f32>(); // 1024 f32s = 4 KB
pub const DIRTY_DEBOUNCE_MS: u64 = 500;
const BATCH_LOAD_CHUNKS: usize = 4;
const MAX_SYNTH_THREADS: usize = 2; // Low-RAM mobile friendly

pub fn coerce_chunk_size_bytes(bytes: usize) -> usize {
    let clamped = bytes.clamp(PAGE_SIZE_BYTES, 65536);
    let pages = clamped.div_ceil(PAGE_SIZE_BYTES).max(1);
    pages * PAGE_SIZE_BYTES
}

#[derive(Debug, Clone)]
pub struct BufferingConfig {
    pub enable_use_multichunk_buffer: bool,
    pub enable_load_multichunk_buffer: bool,
    pub chunk_size_bytes: usize,
}

impl Default for BufferingConfig {
    fn default() -> Self {
        Self {
            enable_use_multichunk_buffer: true,
            enable_load_multichunk_buffer: true,
            chunk_size_bytes: PAGE_SIZE_BYTES,
        }
    }
}

#[derive(Debug, Clone)]
pub struct TrackMixerState {
    pub volume: f32,
    pub pan: f32,
    pub mute: bool,
    pub solo: bool,
}

impl Default for TrackMixerState {
    fn default() -> Self {
        Self {
            volume: 1.0,
            pan: 0.0,
            mute: false,
            solo: false,
        }
    }
}

#[derive(Debug, Clone)]
pub struct TrackChunkCache {
    pub track_id: String,
    pub samples_per_chunk: usize,
    pub mixer: TrackMixerState,
    pub chunks: BTreeMap<usize, Vec<f32>>,
}

impl TrackChunkCache {
    pub fn new(track_id: String, samples_per_chunk: usize, mixer: TrackMixerState) -> Self {
        Self {
            track_id,
            samples_per_chunk: samples_per_chunk.max(DEFAULT_CHUNK_SAMPLES),
            mixer,
            chunks: BTreeMap::new(),
        }
    }

    pub fn read_sample(&self, sample_idx: usize) -> f32 {
        let chunk_idx = sample_idx / self.samples_per_chunk;
        let offset = sample_idx % self.samples_per_chunk;
        self.chunks
            .get(&chunk_idx)
            .and_then(|c| c.get(offset))
            .copied()
            .unwrap_or(0.0)
    }

    pub fn extract_chunk_range(&self, start_chunk: usize, end_chunk: usize) -> Vec<(usize, Vec<f32>)> {
        self.chunks
            .range(start_chunk..=end_chunk)
            .map(|(&idx, buf)| (idx, buf.clone()))
            .collect()
    }

    pub fn apply_chunk_range(
        &mut self,
        start_chunk: usize,
        end_chunk: usize,
        saved: &[(usize, Vec<f32>)],
    ) {
        let keys_to_remove: Vec<usize> = self
            .chunks
            .range(start_chunk..=end_chunk)
            .map(|(&k, _)| k)
            .collect();
        for k in keys_to_remove {
            self.chunks.remove(&k);
        }
        for (idx, buf) in saved {
            self.chunks.insert(*idx, buf.clone());
        }
    }
}

pub struct ChunkCacheManager {
    pub sample_rate: u32,
    config: RwLock<BufferingConfig>,
    tracks: RwLock<HashMap<String, Arc<RwLock<TrackChunkCache>>>>,
    last_render_count: AtomicUsize,
}

impl ChunkCacheManager {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            sample_rate: sample_rate.max(8000),
            config: RwLock::new(BufferingConfig::default()),
            tracks: RwLock::new(HashMap::new()),
            last_render_count: AtomicUsize::new(0),
        }
    }

    pub fn samples_per_chunk(&self) -> usize {
        let cfg = self.config.read().expect("config lock");
        (coerce_chunk_size_bytes(cfg.chunk_size_bytes) / std::mem::size_of::<f32>())
            .max(DEFAULT_CHUNK_SAMPLES)
    }

    pub fn configure(&self, use_multichunk: bool, load_multichunk: bool, chunk_size_bytes: usize) {
        let aligned_bytes = coerce_chunk_size_bytes(chunk_size_bytes);
        let new_samples = aligned_bytes / std::mem::size_of::<f32>();
        let mut changed_chunk_size = false;
        {
            let mut cfg = self.config.write().expect("config write lock");
            if cfg.chunk_size_bytes != aligned_bytes {
                changed_chunk_size = true;
            }
            cfg.enable_use_multichunk_buffer = use_multichunk;
            cfg.enable_load_multichunk_buffer = load_multichunk;
            cfg.chunk_size_bytes = aligned_bytes;
        }
        if changed_chunk_size {
            let map = self.tracks.read().expect("tracks read");
            for cache_arc in map.values() {
                if let Ok(mut guard) = cache_arc.write() {
                    guard.samples_per_chunk = new_samples;
                    guard.chunks.clear();
                }
            }
        }
    }

    pub fn get_config(&self) -> BufferingConfig {
        self.config.read().expect("config lock").clone()
    }

    pub fn sync_project_tracks(&self, project: &VocalProject) {
        let spc = self.samples_per_chunk();
        let mut map = self.tracks.write().expect("tracks write");
        let valid_ids: HashMap<&str, &VocalTrack> = project
            .tracks
            .iter()
            .map(|t| (t.track_id.as_str(), t))
            .collect();
        map.retain(|k, _| valid_ids.contains_key(k.as_str()));

        for track in &project.tracks {
            let mixer = TrackMixerState {
                volume: track.volume,
                pan: track.pan,
                mute: track.mute,
                solo: track.solo,
            };
            if let Some(existing) = map.get(&track.track_id) {
                if let Ok(mut guard) = existing.write() {
                    guard.mixer = mixer;
                }
            } else {
                map.insert(
                    track.track_id.clone(),
                    Arc::new(RwLock::new(TrackChunkCache::new(
                        track.track_id.clone(),
                        spc,
                        mixer,
                    ))),
                );
            }
        }
    }

    pub fn update_mixer(&self, track_id: &str, volume: f32, pan: f32, mute: bool, solo: bool) {
        let map = self.tracks.read().expect("tracks read");
        if let Some(arc) = map.get(track_id) {
            if let Ok(mut guard) = arc.write() {
                guard.mixer = TrackMixerState {
                    volume: volume.clamp(0.0, 1.5),
                    pan: pan.clamp(-1.0, 1.0),
                    mute,
                    solo,
                };
            }
        }
    }

    pub fn track_arc(&self, track_id: &str) -> Option<Arc<RwLock<TrackChunkCache>>> {
        self.tracks.read().ok()?.get(track_id).cloned()
    }

    pub fn snapshot_track_arcs(&self) -> Vec<Arc<RwLock<TrackChunkCache>>> {
        self.tracks
            .read()
            .map(|m| m.values().cloned().collect())
            .unwrap_or_default()
    }

    pub fn tick_to_chunk_range(&self, start_tick: u64, end_tick: u64, ppq: u32, tempo_bpm: f64) -> (usize, usize) {
        let spc = self.samples_per_chunk();
        let start_sample = tick_to_sample(start_tick, ppq, tempo_bpm, self.sample_rate) as usize;
        let end_sample = tick_to_sample(end_tick.max(start_tick), ppq, tempo_bpm, self.sample_rate) as usize;
        let start_chunk = start_sample / spc;
        let end_chunk = end_sample / spc;
        (start_chunk, end_chunk)
    }

    pub fn resynthesize_span(
        &self,
        project: &VocalProject,
        track_id: &str,
        start_tick: u64,
        end_tick: u64,
        voicebank_lib: &Mutex<VoicebankLibrary>,
        g2p: &G2pRegistry,
    ) {
        let Some(track) = project.tracks.iter().find(|t| t.track_id == track_id) else {
            return;
        };
        let Some(cache_arc) = self.track_arc(track_id) else {
            return;
        };

        let cfg = self.get_config();
        let spc = (coerce_chunk_size_bytes(cfg.chunk_size_bytes) / std::mem::size_of::<f32>())
            .max(DEFAULT_CHUNK_SAMPLES);
        let (start_chunk, end_chunk) =
            self.tick_to_chunk_range(start_tick, end_tick, project.ppq, project.tempo_bpm);
        let chunk_indices: Vec<usize> = (start_chunk..=end_chunk).collect();
        if chunk_indices.is_empty() {
            return;
        }

        // Resolve voicebank once if load_multichunk_buffer is enabled (batch preparation),
        // or per-batch when disabled.
        let preloaded_vb: Option<LoadedVoicebank> = if cfg.enable_load_multichunk_buffer {
            track.voicebank_link.as_ref().and_then(|link| {
                let mut lib = voicebank_lib.lock().ok()?;
                lib.get_or_load(&link.internal_path, self.sample_rate).cloned()
            })
        } else {
            None
        };

        // Pre-render overlapping notes in span into chunk buffers
        let rendered_chunks: Vec<(usize, Option<Vec<f32>>)> = if cfg.enable_use_multichunk_buffer
            && chunk_indices.len() > 1
        {
            let batch_size = if cfg.enable_load_multichunk_buffer {
                BATCH_LOAD_CHUNKS
            } else {
                1
            };
            let batches: Vec<&[usize]> = chunk_indices.chunks(batch_size).collect();
            let worker_count = batches.len().min(MAX_SYNTH_THREADS).max(1);
            let mut results: Vec<(usize, Option<Vec<f32>>)> = Vec::with_capacity(chunk_indices.len());

            let next_batch = AtomicUsize::new(0);
            let collected = Mutex::new(Vec::with_capacity(chunk_indices.len()));
            std::thread::scope(|scope| {
                for _ in 0..worker_count {
                    scope.spawn(|| {
                        let vb_local = if preloaded_vb.is_some() {
                            preloaded_vb.clone()
                        } else {
                            track.voicebank_link.as_ref().and_then(|link| {
                                let mut lib = voicebank_lib.lock().ok()?;
                                lib.get_or_load(&link.internal_path, self.sample_rate).cloned()
                            })
                        };
                        loop {
                            let idx = next_batch.fetch_add(1, Ordering::Relaxed);
                            if idx >= batches.len() {
                                break;
                            }
                            let mut local_out = Vec::with_capacity(batches[idx].len());
                            for &chunk_idx in batches[idx] {
                                let pcm = render_single_chunk(
                                    track,
                                    project.ppq,
                                    project.tempo_bpm,
                                    self.sample_rate,
                                    chunk_idx,
                                    spc,
                                    vb_local.as_ref(),
                                    g2p,
                                );
                                local_out.push((chunk_idx, pcm));
                            }
                            if let Ok(mut guard) = collected.lock() {
                                guard.extend(local_out);
                            }
                        }
                    });
                }
            });
            results.extend(collected.into_inner().unwrap_or_default());
            results
        } else {
            let vb_local = if preloaded_vb.is_some() {
                preloaded_vb
            } else {
                track.voicebank_link.as_ref().and_then(|link| {
                    let mut lib = voicebank_lib.lock().ok()?;
                    lib.get_or_load(&link.internal_path, self.sample_rate).cloned()
                })
            };
            chunk_indices
                .iter()
                .map(|&chunk_idx| {
                    let pcm = render_single_chunk(
                        track,
                        project.ppq,
                        project.tempo_bpm,
                        self.sample_rate,
                        chunk_idx,
                        spc,
                        vb_local.as_ref(),
                        g2p,
                    );
                    (chunk_idx, pcm)
                })
                .collect()
        };

        if let Ok(mut guard) = cache_arc.write() {
            for (chunk_idx, maybe_pcm) in rendered_chunks {
                match maybe_pcm {
                    Some(buf) => {
                        guard.chunks.insert(chunk_idx, buf);
                    }
                    None => {
                        guard.chunks.remove(&chunk_idx);
                    }
                }
            }
        }
        self.last_render_count.fetch_add(1, Ordering::Relaxed);
    }

    pub fn render_count(&self) -> usize {
        self.last_render_count.load(Ordering::Relaxed)
    }
}

fn render_single_chunk(
    track: &VocalTrack,
    ppq: u32,
    tempo_bpm: f64,
    sample_rate: u32,
    chunk_idx: usize,
    samples_per_chunk: usize,
    voicebank: Option<&LoadedVoicebank>,
    g2p: &G2pRegistry,
) -> Option<Vec<f32>> {
    let chunk_start_sample = (chunk_idx * samples_per_chunk) as u64;
    let chunk_end_sample = chunk_start_sample + samples_per_chunk as u64;

    let mut buffer: Option<Vec<f32>> = None;

    for note in &track.notes {
        let note_start = tick_to_sample(note.start_tick, ppq, tempo_bpm, sample_rate);
        let note_end = tick_to_sample(
            note.start_tick.saturating_add(note.duration_ticks),
            ppq,
            tempo_bpm,
            sample_rate,
        );
        if note_end <= chunk_start_sample || note_start >= chunk_end_sample {
            continue;
        }

        let note_pcm = synthesize_note_pcm(note, ppq, tempo_bpm, sample_rate, voicebank, g2p);
        let out = buffer.get_or_insert_with(|| vec![0.0f32; samples_per_chunk]);

        let overlap_start = chunk_start_sample.max(note_start);
        let overlap_end = chunk_end_sample.min(note_start + note_pcm.len() as u64);
        for s in overlap_start..overlap_end {
            let dst_i = (s - chunk_start_sample) as usize;
            let src_i = (s - note_start) as usize;
            if dst_i < out.len() && src_i < note_pcm.len() {
                out[dst_i] += note_pcm[src_i];
            }
        }
    }

    buffer
}

// --- 500 ms Debounced Dirty-Span Worker ---

#[derive(Default)]
struct DebounceQueue {
    pending: BTreeMap<String, (u64, u64)>,
    last_touch: Option<Instant>,
    stop: bool,
}

pub struct DirtyDebounceWorker {
    state: Arc<(Mutex<DebounceQueue>, Condvar)>,
    stopped: Arc<AtomicBool>,
    handle: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl DirtyDebounceWorker {
    pub fn start<F>(on_flush: F) -> Self
    where
        F: Fn(String, u64, u64) + Send + Sync + 'static,
    {
        let state = Arc::new((Mutex::new(DebounceQueue::default()), Condvar::new()));
        let stopped = Arc::new(AtomicBool::new(false));
        let worker_state = Arc::clone(&state);
        let worker_stopped = Arc::clone(&stopped);

        let handle = std::thread::Builder::new()
            .name("crimson-debounce".to_string())
            .spawn(move || {
                let (lock, cvar) = &*worker_state;
                let debounce = Duration::from_millis(DIRTY_DEBOUNCE_MS);
                loop {
                    let drained: Vec<(String, (u64, u64))> = {
                        let mut guard = match lock.lock() {
                            Ok(g) => g,
                            Err(_) => break,
                        };
                        while !guard.stop {
                            if let Some(touched) = guard.last_touch {
                                let elapsed = touched.elapsed();
                                if elapsed >= debounce {
                                    break;
                                }
                                let remaining = debounce - elapsed;
                                let (g, _) = match cvar.wait_timeout(guard, remaining) {
                                    Ok(res) => res,
                                    Err(_) => return,
                                };
                                guard = g;
                            } else {
                                guard = match cvar.wait(guard) {
                                    Ok(g) => g,
                                    Err(_) => return,
                                };
                            }
                        }
                        if guard.stop {
                            break;
                        }
                        guard.last_touch = None;
                        let keys: Vec<String> = guard.pending.keys().cloned().collect();
                        keys.into_iter()
                            .filter_map(|k| guard.pending.remove(&k).map(|v| (k, v)))
                            .collect()
                    };

                    for (track_id, (start_tick, end_tick)) in drained {
                        if worker_stopped.load(Ordering::Relaxed) {
                            break;
                        }
                        on_flush(track_id, start_tick, end_tick);
                    }
                }
            })
            .ok();

        Self {
            state,
            stopped,
            handle: Mutex::new(handle),
        }
    }

    pub fn mark_dirty(&self, track_id: &str, start_tick: u64, end_tick: u64) {
        let (lock, cvar) = &*self.state;
        if let Ok(mut guard) = lock.lock() {
            let entry = guard
                .pending
                .entry(track_id.to_string())
                .or_insert((start_tick, end_tick.max(start_tick)));
            entry.0 = entry.0.min(start_tick);
            entry.1 = entry.1.max(end_tick.max(start_tick));
            guard.last_touch = Some(Instant::now());
            cvar.notify_one();
        }
    }

    pub fn shutdown(&self) {
        self.stopped.store(true, Ordering::Relaxed);
        let (lock, cvar) = &*self.state;
        if let Ok(mut guard) = lock.lock() {
            guard.stop = true;
            cvar.notify_all();
        }
        if let Ok(mut h) = self.handle.lock() {
            if let Some(join) = h.take() {
                let _ = join.join();
            }
        }
    }
}

impl Drop for DirtyDebounceWorker {
    fn drop(&mut self) {
        self.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::score::{TimeSignature, VocalNote};

    #[test]
    fn page_aligned_chunking_and_parallel_render() {
        assert_eq!(coerce_chunk_size_bytes(4096), 4096);
        assert_eq!(coerce_chunk_size_bytes(5000), 8192);

        let proj = VocalProject {
            schema_version: 1,
            project_name: "Test".to_string(),
            ppq: 480,
            tempo_bpm: 120.0,
            time_signature: TimeSignature::default(),
            tracks: vec![VocalTrack {
                track_id: "t1".to_string(),
                name: "Lead".to_string(),
                volume: 1.0,
                pan: 0.0,
                mute: false,
                solo: false,
                voicebank_link: None,
                notes: vec![VocalNote {
                    id: "n1".to_string(),
                    start_tick: 0,
                    duration_ticks: 960,
                    midi_note: 60,
                    lyric: "a".to_string(),
                    phonemes: vec!["a".to_string()],
                    pitch_points: Vec::new(),
                }],
            }],
        };

        let mgr = ChunkCacheManager::new(48000);
        mgr.sync_project_tracks(&proj);
        let vb = Mutex::new(VoicebankLibrary::default());
        let g2p = G2pRegistry::default();
        mgr.resynthesize_span(&proj, "t1", 0, 960, &vb, &g2p);

        let arc = mgr.track_arc("t1").expect("track arc");
        let guard = arc.read().expect("read cache");
        assert!(!guard.chunks.is_empty());
        assert!(guard.chunks.values().all(|c| c.len() == DEFAULT_CHUNK_SAMPLES));
    }
}
