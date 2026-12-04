use std::collections::{HashMap, VecDeque};

use crate::cache::ChunkCacheManager;
use crate::score::VocalProject;

pub const MAX_SCORE_HISTORY: usize = 50;
pub const MAX_AUDIO_SNAPSHOTS: usize = 3;

#[derive(Debug, Clone)]
pub struct ScoreStep {
    pub project: VocalProject,
    pub track_id: String,
    pub start_tick: u64,
    pub end_tick: u64,
}

#[derive(Debug, Clone)]
pub struct AudioSnapshot {
    pub snapshot_id: String,
    pub track_id: String,
    pub start_chunk: usize,
    pub end_chunk: usize,
    pub chunks: Vec<(usize, Vec<f32>)>,
}

#[derive(Default)]
pub struct HistoryManager {
    pub undo_stack: VecDeque<ScoreStep>,
    pub redo_stack: VecDeque<ScoreStep>,
    pub undo_audio: VecDeque<AudioSnapshot>,
    pub redo_audio: VecDeque<AudioSnapshot>,
    /// Keyed snapshots mapped to Kotlin's AudioSnapshotHandle IDs (capped in RAM).
    keyed_snapshots: HashMap<String, AudioSnapshot>,
    keyed_order: VecDeque<String>,
}

impl HistoryManager {
    pub fn clear_all(&mut self) {
        self.undo_stack.clear();
        self.redo_stack.clear();
        self.undo_audio.clear();
        self.redo_audio.clear();
        self.keyed_snapshots.clear();
        self.keyed_order.clear();
    }

    pub fn push_edit(
        &mut self,
        pre_edit_project: VocalProject,
        track_id: &str,
        start_tick: u64,
        end_tick: u64,
        cache: &ChunkCacheManager,
    ) {
        if self.undo_stack.len() >= MAX_SCORE_HISTORY {
            self.undo_stack.pop_front();
        }
        self.undo_stack.push_back(ScoreStep {
            project: pre_edit_project.clone(),
            track_id: track_id.to_string(),
            start_tick,
            end_tick,
        });

        let snap = capture_track_span_snapshot(
            format!("undo-{}", self.undo_stack.len()),
            track_id,
            start_tick,
            end_tick,
            pre_edit_project.ppq,
            pre_edit_project.tempo_bpm,
            cache,
        );
        push_audio_capped(&mut self.undo_audio, snap);

        // Any new edit after an undo wipes redo score stack + redo audio snapshots.
        self.redo_stack.clear();
        self.redo_audio.clear();
    }

    pub fn undo(
        &mut self,
        current_project: &VocalProject,
        cache: &ChunkCacheManager,
    ) -> Option<(ScoreStep, bool)> {
        let prev = self.undo_stack.pop_back()?;

        if self.redo_stack.len() >= MAX_SCORE_HISTORY {
            self.redo_stack.pop_front();
        }
        self.redo_stack.push_back(ScoreStep {
            project: current_project.clone(),
            track_id: prev.track_id.clone(),
            start_tick: prev.start_tick,
            end_tick: prev.end_tick,
        });

        let mut restored_audio = false;
        if let Some(prev_audio) = self.undo_audio.pop_back() {
            let redo_snap = capture_track_span_snapshot(
                format!("redo-{}", self.redo_stack.len()),
                &prev_audio.track_id,
                prev.start_tick,
                prev.end_tick,
                current_project.ppq,
                current_project.tempo_bpm,
                cache,
            );
            push_audio_capped(&mut self.redo_audio, redo_snap);
            restored_audio = apply_snapshot_to_cache(&prev_audio, cache);
        }

        Some((prev, restored_audio))
    }

    pub fn redo(
        &mut self,
        current_project: &VocalProject,
        cache: &ChunkCacheManager,
    ) -> Option<(ScoreStep, bool)> {
        let next = self.redo_stack.pop_back()?;

        if self.undo_stack.len() >= MAX_SCORE_HISTORY {
            self.undo_stack.pop_front();
        }
        self.undo_stack.push_back(ScoreStep {
            project: current_project.clone(),
            track_id: next.track_id.clone(),
            start_tick: next.start_tick,
            end_tick: next.end_tick,
        });

        let mut restored_audio = false;
        if let Some(next_audio) = self.redo_audio.pop_back() {
            let undo_snap = capture_track_span_snapshot(
                format!("undo-{}", self.undo_stack.len()),
                &next_audio.track_id,
                next.start_tick,
                next.end_tick,
                current_project.ppq,
                current_project.tempo_bpm,
                cache,
            );
            push_audio_capped(&mut self.undo_audio, undo_snap);
            restored_audio = apply_snapshot_to_cache(&next_audio, cache);
        }

        Some((next, restored_audio))
    }

    // --- Bridge helpers for Kotlin's handle-based top-3/top-3 AudioSnapshotSlots ---

    pub fn capture_snapshot_by_id(
        &mut self,
        snapshot_id: &str,
        track_id: &str,
        start_tick: u64,
        end_tick: u64,
        ppq: u32,
        tempo_bpm: f64,
        cache: &ChunkCacheManager,
    ) {
        let snap = capture_track_span_snapshot(
            snapshot_id.to_string(),
            track_id,
            start_tick,
            end_tick,
            ppq,
            tempo_bpm,
            cache,
        );
        // Keep at most 6 active handles (3 undo + 3 redo) in Rust RAM
        while self.keyed_order.len() >= MAX_AUDIO_SNAPSHOTS * 2 {
            if let Some(oldest) = self.keyed_order.pop_front() {
                self.keyed_snapshots.remove(&oldest);
            }
        }
        self.keyed_order.push_back(snapshot_id.to_string());
        self.keyed_snapshots.insert(snapshot_id.to_string(), snap);
    }

    pub fn restore_snapshot_by_id(
        &mut self,
        snapshot_id: &str,
        cache: &ChunkCacheManager,
    ) -> bool {
        if let Some(snap) = self.keyed_snapshots.get(snapshot_id) {
            apply_snapshot_to_cache(snap, cache)
        } else {
            false
        }
    }

    pub fn release_snapshot_by_id(&mut self, snapshot_id: &str) {
        self.keyed_snapshots.remove(snapshot_id);
        self.keyed_order.retain(|id| id != snapshot_id);
    }
}

fn push_audio_capped(deque: &mut VecDeque<AudioSnapshot>, snap: AudioSnapshot) {
    while deque.len() >= MAX_AUDIO_SNAPSHOTS {
        deque.pop_front();
    }
    deque.push_back(snap);
}

fn capture_track_span_snapshot(
    snapshot_id: String,
    track_id: &str,
    start_tick: u64,
    end_tick: u64,
    ppq: u32,
    tempo_bpm: f64,
    cache: &ChunkCacheManager,
) -> AudioSnapshot {
    let (start_chunk, end_chunk) = cache.tick_to_chunk_range(start_tick, end_tick, ppq, tempo_bpm);
    let chunks = cache
        .track_arc(track_id)
        .and_then(|arc| {
            arc.read()
                .ok()
                .map(|guard| guard.extract_chunk_range(start_chunk, end_chunk))
        })
        .unwrap_or_default();

    AudioSnapshot {
        snapshot_id,
        track_id: track_id.to_string(),
        start_chunk,
        end_chunk,
        chunks,
    }
}

fn apply_snapshot_to_cache(snap: &AudioSnapshot, cache: &ChunkCacheManager) -> bool {
    let Some(arc) = cache.track_arc(&snap.track_id) else {
        return false;
    };
    let Ok(mut guard) = arc.write() else {
        return false;
    };
    guard.apply_chunk_range(snap.start_chunk, snap.end_chunk, &snap.chunks);
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::score::{TimeSignature, VocalTrack};

    fn dummy_project(name: &str) -> VocalProject {
        VocalProject {
            schema_version: 1,
            project_name: name.to_string(),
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
                notes: Vec::new(),
            }],
        }
    }

    #[test]
    fn enforces_50_score_steps_and_3_audio_snapshots() {
        let cache = ChunkCacheManager::new(48000);
        let mut hist = HistoryManager::default();
        let base = dummy_project("Base");
        cache.sync_project_tracks(&base);

        for i in 0..60 {
            let p = dummy_project(&format!("Step {i}"));
            hist.push_edit(p, "t1", 0, 480, &cache);
        }
        assert_eq!(hist.undo_stack.len(), MAX_SCORE_HISTORY);
        assert_eq!(hist.undo_audio.len(), MAX_AUDIO_SNAPSHOTS);

        // Undo 4 steps: first 3 have cached audio snapshots, 4th does not
        for step in 0..4 {
            let (_, has_audio) = hist.undo(&base, &cache).expect("undo");
            assert_eq!(has_audio, step < 3);
        }
        assert_eq!(hist.redo_stack.len(), 4);
        assert_eq!(hist.redo_audio.len(), MAX_AUDIO_SNAPSHOTS);

        // New edit wipes redo stack and redo audio snapshots
        hist.push_edit(dummy_project("New Branch"), "t1", 0, 480, &cache);
        assert!(hist.redo_stack.is_empty());
        assert!(hist.redo_audio.is_empty());

        // Clear all resets everything
        hist.clear_all();
        assert!(hist.undo_stack.is_empty());
        assert!(hist.undo_audio.is_empty());
    }
}
