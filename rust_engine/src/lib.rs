pub mod audio_out;
pub mod cache;
pub mod g2p;
pub mod history;
pub mod jni_bridge;
pub mod score;
pub mod voicebank;

use std::sync::{Arc, Mutex, OnceLock, RwLock};

use audio_out::{AudioOutEngine, DEFAULT_SAMPLE_RATE};
use cache::{ChunkCacheManager, DirtyDebounceWorker};
use g2p::G2pRegistry;
use history::HistoryManager;
use score::VocalProject;
use voicebank::{synthesize_live_preview_pcm, VoicebankLibrary};

pub struct VocalEngine {
    pub project: Arc<RwLock<VocalProject>>,
    pub cache: Arc<ChunkCacheManager>,
    pub voicebanks: Arc<Mutex<VoicebankLibrary>>,
    pub g2p: Arc<G2pRegistry>,
    pub history: Mutex<HistoryManager>,
    pub audio_out: AudioOutEngine,
    pub debounce_worker: DirtyDebounceWorker,
}

static ENGINE: OnceLock<VocalEngine> = OnceLock::new();

impl VocalEngine {
    pub fn global() -> &'static Self {
        ENGINE.get_or_init(Self::new)
    }

    fn new() -> Self {
        let project = Arc::new(RwLock::new(VocalProject::default()));
        let cache = Arc::new(ChunkCacheManager::new(DEFAULT_SAMPLE_RATE));
        let voicebanks = Arc::new(Mutex::new(VoicebankLibrary::default()));
        let g2p = Arc::new(G2pRegistry::default());
        let history = Mutex::new(HistoryManager::default());
        let audio_out = AudioOutEngine::new(Arc::clone(&cache));

        let w_project = Arc::clone(&project);
        let w_cache = Arc::clone(&cache);
        let w_voicebanks = Arc::clone(&voicebanks);
        let w_g2p = Arc::clone(&g2p);

        let debounce_worker = DirtyDebounceWorker::start(move |track_id, start_tick, end_tick| {
            let proj_snapshot = match w_project.read() {
                Ok(p) => p.clone(),
                Err(_) => return,
            };
            w_cache.resynthesize_span(
                &proj_snapshot,
                &track_id,
                start_tick,
                end_tick,
                &w_voicebanks,
                &w_g2p,
            );
        });

        Self {
            project,
            cache,
            voicebanks,
            g2p,
            history,
            audio_out,
            debounce_worker,
        }
    }

    pub fn load_project_json(&self, project_json: &str, clear_history: bool) -> Result<(), String> {
        let parsed = VocalProject::from_json_str(project_json)?;
        if clear_history {
            if let Ok(mut h) = self.history.lock() {
                h.clear_all();
            }
        }
        self.cache.sync_project_tracks(&parsed);
        let track_spans: Vec<(String, u64)> = parsed
            .tracks
            .iter()
            .map(|t| {
                let max_tick = t
                    .notes
                    .iter()
                    .map(|n| n.start_tick.saturating_add(n.duration_ticks))
                    .max()
                    .unwrap_or(0);
                (t.track_id.clone(), max_tick)
            })
            .collect();

        if let Ok(mut proj_guard) = self.project.write() {
            *proj_guard = parsed;
        }

        if clear_history {
            for (track_id, max_tick) in track_spans {
                if max_tick > 0 {
                    self.debounce_worker.mark_dirty(&track_id, 0, max_tick);
                }
            }
        }
        Ok(())
    }

    pub fn preview_note(
        &self,
        midi_note: u8,
        lyric: &str,
        phonemes: &[String],
        voicebank_path: &str,
    ) {
        self.audio_out.ensure_started();
        let vb = if voicebank_path.trim().is_empty() {
            None
        } else if let Ok(mut lib) = self.voicebanks.lock() {
            lib.get_or_load(voicebank_path, self.cache.sample_rate)
                .cloned()
        } else {
            None
        };
        let pcm = synthesize_live_preview_pcm(
            midi_note,
            lyric,
            phonemes,
            vb.as_ref(),
            &self.g2p,
            self.cache.sample_rate,
        );
        self.audio_out.ctx.push_live_preview(pcm, 0.85);
    }
}
