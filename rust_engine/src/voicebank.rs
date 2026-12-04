use std::collections::{HashMap, VecDeque};
use std::f32::consts::PI;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::g2p::G2pRegistry;
use crate::score::{evaluate_pitch_cents, tick_to_sample, VocalNote};

const MAX_CACHED_WAVS_PER_VB: usize = 64;

#[derive(Debug, Clone)]
pub struct OtoEntry {
    pub wav_rel_path: String,
    pub alias: String,
    pub offset_ms: f32,
    pub consonant_ms: f32,
    pub cutoff_ms: f32,
    pub preutterance_ms: f32,
    pub overlap_ms: f32,
    pub base_midi_hint: Option<u8>,
}

#[derive(Debug, Clone)]
pub struct LoadedWav {
    pub sample_rate: u32,
    pub samples: Vec<f32>,
    pub estimated_f0_hz: f32,
    pub frq_f0_hz: Option<f32>,
}

struct LazyWavCache {
    map: HashMap<String, Arc<LoadedWav>>,
    order: VecDeque<String>,
}

impl LazyWavCache {
    fn new() -> Self {
        Self {
            map: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn get(&mut self, key: &str) -> Option<Arc<LoadedWav>> {
        self.map.get(key).cloned()
    }

    fn insert(&mut self, key: String, wav: Arc<LoadedWav>) {
        if self.map.contains_key(&key) {
            self.map.insert(key, wav);
            return;
        }
        while self.order.len() >= MAX_CACHED_WAVS_PER_VB {
            if let Some(oldest) = self.order.pop_front() {
                self.map.remove(&oldest);
            }
        }
        self.order.push_back(key.clone());
        self.map.insert(key, wav);
    }
}

pub struct LoadedVoicebank {
    pub root_dir: PathBuf,
    pub target_sample_rate: u32,
    pub entries: Vec<OtoEntry>,
    pub alias_index: HashMap<String, usize>,
    pub prefix_map: HashMap<u8, (String, String)>,
    wav_paths: HashMap<String, PathBuf>,
    wav_cache: Mutex<LazyWavCache>,
}

impl LoadedVoicebank {
    pub fn load_from_dir(path: &Path, target_sample_rate: u32) -> Result<Self, String> {
        if !path.is_dir() {
            return Err(format!("Voicebank directory not found: {}", path.display()));
        }
        let mut entries = Vec::new();
        let mut alias_index = HashMap::new();
        let mut prefix_map = HashMap::new();
        let mut wav_paths = HashMap::new();

        let mut dirs = vec![path.to_path_buf()];
        while let Some(dir) = dirs.pop() {
            let read_dir = match fs::read_dir(&dir) {
                Ok(rd) => rd,
                Err(_) => continue,
            };
            for item in read_dir.flatten() {
                let p = item.path();
                if p.is_dir() {
                    dirs.push(p);
                } else if p.is_file() {
                    let fname = p
                        .file_name()
                        .and_then(|s| s.to_str())
                        .unwrap_or_default()
                        .to_ascii_lowercase();
                    if fname == "oto.ini" {
                        if let Ok(bytes) = fs::read(&p) {
                            let text = String::from_utf8_lossy(&bytes);
                            let rel_dir = dir.strip_prefix(path).unwrap_or(Path::new(""));
                            parse_oto_ini(&text, rel_dir, &mut entries, &mut alias_index);
                        }
                    } else if fname == "prefix.map" && dir == path {
                        if let Ok(bytes) = fs::read(&p) {
                            let text = String::from_utf8_lossy(&bytes);
                            parse_prefix_map(&text, &mut prefix_map);
                        }
                    } else if fname.ends_with(".wav") {
                        if let Ok(rel) = p.strip_prefix(path) {
                            let rel_key = rel.to_string_lossy().replace('\\', "/").to_lowercase();
                            let stem = p
                                .file_stem()
                                .and_then(|s| s.to_str())
                                .unwrap_or_default()
                                .to_lowercase();
                            if !stem.is_empty() && !alias_index.contains_key(&stem) {
                                let idx = entries.len();
                                let base_midi_hint = infer_midi_from_rel_path(&rel_key);
                                entries.push(OtoEntry {
                                    wav_rel_path: rel_key.clone(),
                                    alias: stem.clone(),
                                    offset_ms: 20.0,
                                    consonant_ms: 90.0,
                                    cutoff_ms: -40.0,
                                    preutterance_ms: 25.0,
                                    overlap_ms: 15.0,
                                    base_midi_hint,
                                });
                                alias_index.insert(stem, idx);
                            }
                            wav_paths.insert(rel_key, p);
                        }
                    }
                }
            }
        }

        Ok(Self {
            root_dir: path.to_path_buf(),
            target_sample_rate,
            entries,
            alias_index,
            prefix_map,
            wav_paths,
            wav_cache: Mutex::new(LazyWavCache::new()),
        })
    }

    pub fn get_wav(&self, wav_rel_path: &str) -> Option<Arc<LoadedWav>> {
        let key = wav_rel_path.replace('\\', "/").to_lowercase();
        if let Ok(mut guard) = self.wav_cache.lock() {
            if let Some(cached) = guard.get(&key) {
                return Some(cached);
            }
        }
        let disk_path = self.wav_paths.get(&key)?;
        let loaded = Arc::new(load_wav_mono_f32(disk_path, self.target_sample_rate).ok()?);
        if let Ok(mut guard) = self.wav_cache.lock() {
            guard.insert(key, Arc::clone(&loaded));
        }
        Some(loaded)
    }

    pub fn lookup_alias(&self, base_alias: &str, midi_note: u8) -> Option<&OtoEntry> {
        let base = base_alias.trim().to_lowercase();
        if base.is_empty() {
            return None;
        }
        if let Some((prefix, suffix)) = self.prefix_map.get(&midi_note) {
            if !prefix.is_empty() || !suffix.is_empty() {
                let affixed = format!("{prefix}{base}{suffix}");
                if let Some(&idx) = self.alias_index.get(&affixed) {
                    return self.entries.get(idx);
                }
                let variant1 = format!("{prefix}{base}1{suffix}");
                if let Some(&idx) = self.alias_index.get(&variant1) {
                    return self.entries.get(idx);
                }
            }
        }
        if let Some(&idx) = self.alias_index.get(&base) {
            return self.entries.get(idx);
        }
        None
    }

    pub fn resolve_entries_for_note(
        &self,
        lyric: &str,
        phonemes: &[String],
        midi_note: u8,
    ) -> Vec<&OtoEntry> {
        let lower_lyric = lyric.trim().to_lowercase();
        if !lower_lyric.is_empty() {
            if let Some(entry) = self.lookup_alias(&lower_lyric, midi_note) {
                return vec![entry];
            }
        }

        let clean_phonemes: Vec<String> = phonemes
            .iter()
            .map(|p| p.trim().to_lowercase())
            .filter(|p| !p.is_empty() && p != "-")
            .collect();

        if !clean_phonemes.is_empty() {
            let mut seq: Vec<&OtoEntry> = Vec::new();
            if clean_phonemes.len() == 1 {
                let p0 = &clean_phonemes[0];
                if let Some(e) = self
                    .lookup_alias(&format!("- {p0}"), midi_note)
                    .or_else(|| self.lookup_alias(p0, midi_note))
                    .or_else(|| self.lookup_alias(&format!("{p0} -"), midi_note))
                {
                    seq.push(e);
                }
            } else {
                let p0 = &clean_phonemes[0];
                if let Some(e) = self.lookup_alias(&format!("- {p0}"), midi_note) {
                    seq.push(e);
                } else if self
                    .lookup_alias(&format!("{p0} {}", clean_phonemes[1]), midi_note)
                    .is_none()
                {
                    if let Some(e) = self.lookup_alias(p0, midi_note) {
                        seq.push(e);
                    }
                }

                for pair in clean_phonemes.windows(2) {
                    let diphone = format!("{} {}", pair[0], pair[1]);
                    if let Some(e) = self.lookup_alias(&diphone, midi_note) {
                        seq.push(e);
                    } else if let Some(e) = self.lookup_alias(&pair[1], midi_note) {
                        seq.push(e);
                    }
                }

                if let Some(last) = clean_phonemes.last() {
                    if let Some(e) = self.lookup_alias(&format!("{last} -"), midi_note) {
                        seq.push(e);
                    }
                }
            }

            if !seq.is_empty() {
                return seq;
            }
        }

        if let Some(single) = self.find_entry(lyric, phonemes, midi_note) {
            return vec![single];
        }
        Vec::new()
    }

    pub fn find_entry(&self, lyric: &str, phonemes: &[String], midi_note: u8) -> Option<&OtoEntry> {
        let lower_lyric = lyric.trim().to_lowercase();
        if let Some(entry) = self.lookup_alias(&lower_lyric, midi_note) {
            return Some(entry);
        }
        let joined = phonemes.join("").to_lowercase();
        if !joined.is_empty() {
            if let Some(entry) = self.lookup_alias(&joined, midi_note) {
                return Some(entry);
            }
        }
        // Check VCV / prefix-suffixed aliases like "- か" or "a か"
        if !lower_lyric.is_empty() {
            if let Some(entry) = self.lookup_alias(&format!("- {lower_lyric}"), midi_note) {
                return Some(entry);
            }
            if let Some(found) = self.entries.iter().find(|e| {
                let a = e.alias.to_lowercase();
                a.ends_with(&format!(" {lower_lyric}"))
            }) {
                return Some(found);
            }
        }
        for token in phonemes {
            if let Some(entry) = self.lookup_alias(token, midi_note) {
                return Some(entry);
            }
        }
        // Vowel fallback (Arpasing + Japanese)
        for v in ["ah", "aa", "ae", "eh", "ih", "iy", "ow", "uw", "a", "i", "u", "e", "o", "あ", "い", "う", "え", "お"] {
            if let Some(entry) = self.lookup_alias(v, midi_note) {
                return Some(entry);
            }
        }
        self.entries.first()
    }
}

#[derive(Default)]
pub struct VoicebankLibrary {
    cache: HashMap<String, Arc<LoadedVoicebank>>,
}

impl VoicebankLibrary {
    pub fn get_or_load(
        &mut self,
        internal_path: &str,
        sample_rate: u32,
    ) -> Option<Arc<LoadedVoicebank>> {
        if internal_path.trim().is_empty() {
            return None;
        }
        let need_reload = match self.cache.get(internal_path) {
            Some(existing) => existing.target_sample_rate != sample_rate,
            None => true,
        };
        if need_reload {
            if let Ok(vb) = LoadedVoicebank::load_from_dir(Path::new(internal_path), sample_rate) {
                self.cache
                    .insert(internal_path.to_string(), Arc::new(vb));
            } else {
                return None;
            }
        }
        self.cache.get(internal_path).cloned()
    }

    pub fn invalidate(&mut self, internal_path: &str) {
        self.cache.remove(internal_path);
    }
}

fn parse_oto_ini(
    text: &str,
    rel_dir: &Path,
    entries: &mut Vec<OtoEntry>,
    alias_index: &mut HashMap<String, usize>,
) {
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        let Some((wav_part, params_part)) = line.split_once('=') else {
            continue;
        };
        let fields: Vec<&str> = params_part.split(',').collect();
        if fields.len() < 6 {
            continue;
        }
        let wav_name = wav_part.trim().replace('\\', "/");
        let wav_rel = if rel_dir.as_os_str().is_empty() {
            wav_name.clone()
        } else {
            format!("{}/{}", rel_dir.to_string_lossy().replace('\\', "/"), wav_name)
        };
        let raw_alias = fields[0].trim();
        let fallback_stem = Path::new(&wav_name)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("a");
        let alias = if raw_alias.is_empty() {
            fallback_stem.to_string()
        } else {
            raw_alias.to_string()
        };

        let offset_ms = fields[1].trim().parse::<f32>().unwrap_or(0.0).max(0.0);
        let consonant_ms = fields[2].trim().parse::<f32>().unwrap_or(60.0).max(0.0);
        let cutoff_ms = fields[3].trim().parse::<f32>().unwrap_or(0.0);
        let preutterance_ms = fields[4].trim().parse::<f32>().unwrap_or(0.0).max(0.0);
        let overlap_ms = fields[5].trim().parse::<f32>().unwrap_or(10.0).max(0.0);

        let idx = entries.len();
        let key = alias.to_lowercase();
        let base_midi_hint = infer_midi_from_rel_path(&wav_rel);
        entries.push(OtoEntry {
            wav_rel_path: wav_rel,
            alias,
            offset_ms,
            consonant_ms,
            cutoff_ms,
            preutterance_ms,
            overlap_ms,
            base_midi_hint,
        });
        alias_index.entry(key).or_insert(idx);
    }
}

fn infer_midi_from_rel_path(wav_rel_path: &str) -> Option<u8> {
    let normalized = wav_rel_path.replace('\\', "/");
    let parts: Vec<&str> = normalized.split('/').filter(|s| !s.is_empty()).collect();
    // Check directory components from innermost to outermost (e.g. "G3/000.wav" -> "G3")
    if parts.len() > 1 {
        for dir_part in parts[..parts.len() - 1].iter().rev() {
            if let Some(midi) = midi_note_name_to_num(dir_part) {
                return Some(midi);
            }
            for token in dir_part.split(|c: char| !c.is_ascii_alphanumeric() && c != '#') {
                if let Some(midi) = midi_note_name_to_num(token) {
                    return Some(midi);
                }
            }
        }
    }
    // Fallback: check filename stem tokens like "ka_C4" or "a-F#4"
    if let Some(file_part) = parts.last() {
        let stem = Path::new(file_part)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("");
        for token in stem.split(|c: char| !c.is_ascii_alphanumeric() && c != '#') {
            if let Some(midi) = midi_note_name_to_num(token) {
                return Some(midi);
            }
        }
    }
    None
}

fn midi_note_name_to_num(name: &str) -> Option<u8> {
    let trimmed = name.trim();
    if trimmed.len() < 2 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    let (semitone, idx) = match bytes[0].to_ascii_uppercase() {
        b'C' => (0i32, 1usize),
        b'D' => (2, 1),
        b'E' => (4, 1),
        b'F' => (5, 1),
        b'G' => (7, 1),
        b'A' => (9, 1),
        b'B' => (11, 1),
        _ => return None,
    };
    let (accidental, oct_start) = match bytes.get(idx) {
        Some(b'#') | Some(b's') | Some(b'S') => (1i32, idx + 1),
        Some(b'b') | Some(b'B') => (-1i32, idx + 1),
        _ => (0i32, idx),
    };
    let octave: i32 = trimmed[oct_start..].parse().ok()?;
    let midi = (octave + 1) * 12 + semitone + accidental;
    if (0..=127).contains(&midi) {
        Some(midi as u8)
    } else {
        None
    }
}

fn parse_prefix_map(text: &str, prefix_map: &mut HashMap<u8, (String, String)>) {
    for raw_line in text.lines() {
        let line = raw_line.trim_end_matches(&['\r', '\n'][..]);
        if line.trim().is_empty() {
            continue;
        }
        let mut parts = line.split('\t');
        let Some(note_name) = parts.next() else {
            continue;
        };
        let Some(midi) = midi_note_name_to_num(note_name) else {
            continue;
        };
        let prefix = parts.next().unwrap_or("").trim().to_lowercase();
        let suffix = parts.next().unwrap_or("").trim().to_lowercase();
        if !prefix.is_empty() || !suffix.is_empty() {
            prefix_map.insert(midi, (prefix, suffix));
        }
    }
}

pub fn load_wav_mono_f32(path: &Path, target_sample_rate: u32) -> Result<LoadedWav, String> {
    let data = fs::read(path).map_err(|e| format!("Failed to read WAV: {}", e))?;
    if data.len() < 44 || &data[0..4] != b"RIFF" || &data[8..12] != b"WAVE" {
        return Err("Not a valid RIFF/WAVE file".to_string());
    }

    let mut pos = 12usize;
    let mut audio_format = 1u16;
    let mut num_channels = 1u16;
    let mut src_rate = 44100u32;
    let mut bits_per_sample = 16u16;
    let mut pcm_bytes: Option<&[u8]> = None;

    while pos + 8 <= data.len() {
        let chunk_id = &data[pos..pos + 4];
        let chunk_size = u32::from_le_bytes([
            data[pos + 4],
            data[pos + 5],
            data[pos + 6],
            data[pos + 7],
        ]) as usize;
        let payload_start = pos + 8;
        let payload_end = payload_start.saturating_add(chunk_size).min(data.len());

        if chunk_id == b"fmt " && payload_end - payload_start >= 16 {
            let f = &data[payload_start..payload_end];
            audio_format = u16::from_le_bytes([f[0], f[1]]);
            num_channels = u16::from_le_bytes([f[2], f[3]]).max(1);
            src_rate = u32::from_le_bytes([f[4], f[5], f[6], f[7]]).max(8000);
            bits_per_sample = u16::from_le_bytes([f[14], f[15]]);
        } else if chunk_id == b"data" {
            pcm_bytes = Some(&data[payload_start..payload_end]);
            break;
        }

        // Chunks are word-aligned
        let padded = chunk_size + (chunk_size & 1);
        pos = payload_start.saturating_add(padded);
    }

    let raw_pcm = pcm_bytes.ok_or_else(|| "WAV missing data chunk".to_string())?;
    let ch = num_channels as usize;
    let mut mono = Vec::new();

    match (audio_format, bits_per_sample) {
        (1, 16) => {
            let frame_bytes = 2 * ch;
            let frames = raw_pcm.len() / frame_bytes.max(1);
            mono.reserve(frames);
            for f in 0..frames {
                let mut acc = 0.0f32;
                for c in 0..ch {
                    let i = f * frame_bytes + c * 2;
                    let s = i16::from_le_bytes([raw_pcm[i], raw_pcm[i + 1]]);
                    acc += s as f32 / 32768.0;
                }
                mono.push(acc / ch as f32);
            }
        }
        (1, 24) => {
            let frame_bytes = 3 * ch;
            let frames = raw_pcm.len() / frame_bytes.max(1);
            mono.reserve(frames);
            for f in 0..frames {
                let mut acc = 0.0f32;
                for c in 0..ch {
                    let i = f * frame_bytes + c * 3;
                    let raw = ((raw_pcm[i] as i32)
                        | ((raw_pcm[i + 1] as i32) << 8)
                        | ((raw_pcm[i + 2] as i8 as i32) << 16)) as f32;
                    acc += raw / 8388608.0;
                }
                mono.push(acc / ch as f32);
            }
        }
        (3, 32) => {
            let frame_bytes = 4 * ch;
            let frames = raw_pcm.len() / frame_bytes.max(1);
            mono.reserve(frames);
            for f in 0..frames {
                let mut acc = 0.0f32;
                for c in 0..ch {
                    let i = f * frame_bytes + c * 4;
                    let s = f32::from_le_bytes([
                        raw_pcm[i],
                        raw_pcm[i + 1],
                        raw_pcm[i + 2],
                        raw_pcm[i + 3],
                    ]);
                    acc += if s.is_finite() { s } else { 0.0 };
                }
                mono.push(acc / ch as f32);
            }
        }
        _ => return Err(format!("Unsupported WAV format ({}, {}bit)", audio_format, bits_per_sample)),
    }

    let resampled = if src_rate == target_sample_rate || mono.len() < 2 {
        mono
    } else {
        resample_linear(&mono, src_rate, target_sample_rate)
    };
    let frq_f0_hz = read_utau_frq_avg_hz(path);
    let estimated_f0_hz = frq_f0_hz.unwrap_or_else(|| estimate_f0_hz(&resampled, target_sample_rate));

    Ok(LoadedWav {
        sample_rate: target_sample_rate,
        samples: resampled,
        estimated_f0_hz,
        frq_f0_hz,
    })
}

fn read_utau_frq_avg_hz(wav_path: &Path) -> Option<f32> {
    use std::io::Read;
    let parent = wav_path.parent()?;
    let stem = wav_path.file_stem()?.to_str()?;
    let candidates = [
        parent.join(format!("{}_wav.frq", stem)),
        parent.join(format!("{}.frq", stem)),
    ];
    for frq_path in &candidates {
        if let Ok(mut file) = fs::File::open(frq_path) {
            let mut header = [0u8; 20];
            if file.read_exact(&mut header).is_ok() && &header[0..8] == b"FREQ0003" {
                let avg = f64::from_le_bytes([
                    header[12], header[13], header[14], header[15],
                    header[16], header[17], header[18], header[19],
                ]);
                if avg.is_finite() && (55.0..=1000.0).contains(&avg) {
                    return Some(avg as f32);
                }
            }
        }
    }
    None
}

fn resample_linear(src: &[f32], src_rate: u32, dst_rate: u32) -> Vec<f32> {
    if src.is_empty() {
        return Vec::new();
    }
    let ratio = src_rate as f64 / dst_rate as f64;
    let out_len = ((src.len() as f64) / ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let idx = (pos.floor() as usize).min(src.len() - 1);
        let frac = (pos - idx as f64) as f32;
        let a = src[idx];
        let b = src[(idx + 1).min(src.len() - 1)];
        out.push(a + (b - a) * frac);
    }
    out
}

fn estimate_f0_hz(samples: &[f32], sample_rate: u32) -> f32 {
    let start = samples.len() / 4;
    let window = (sample_rate as usize / 30).min(samples.len().saturating_sub(start));
    if window < 256 {
        return 261.63; // C4 default
    }
    let min_lag = (sample_rate / 500).max(20) as usize;
    let max_lag = (sample_rate / 75).min(window as u32 / 2) as usize;
    if max_lag <= min_lag {
        return 261.63;
    }

    let mut best_lag = min_lag;
    let mut best_corr = f32::MIN;
    let slice = &samples[start..start + window];
    for lag in min_lag..=max_lag {
        let mut corr = 0.0f32;
        let mut energy = 1e-6f32;
        for i in 0..(window - lag) {
            corr += slice[i] * slice[i + lag];
            energy += slice[i] * slice[i];
        }
        let norm = corr / energy;
        if norm > best_corr {
            best_corr = norm;
            best_lag = lag;
        }
    }

    if best_corr > 0.35 {
        (sample_rate as f32 / best_lag as f32).clamp(75.0, 600.0)
    } else {
        261.63
    }
}

pub fn midi_to_hz(midi_note: u8) -> f32 {
    440.0 * 2.0f32.powf((midi_note as f32 - 69.0) / 12.0)
}

pub fn synthesize_note_pcm(
    note: &VocalNote,
    ppq: u32,
    tempo_bpm: f64,
    sample_rate: u32,
    voicebank: Option<&LoadedVoicebank>,
    g2p: &G2pRegistry,
) -> Vec<f32> {
    let start_sample = tick_to_sample(note.start_tick, ppq, tempo_bpm, sample_rate);
    let end_sample = tick_to_sample(
        note.start_tick.saturating_add(note.duration_ticks),
        ppq,
        tempo_bpm,
        sample_rate,
    );
    let note_len = end_sample.saturating_sub(start_sample).max(256) as usize;

    let mut resolved = note.clone();
    let phonemes = g2p.resolve_note_phonemes(&mut resolved);

    if let Some(vb) = voicebank {
        let entries = vb.resolve_entries_for_note(&resolved.lyric, &phonemes, resolved.midi_note);
        if !entries.is_empty() {
            let mut segments: Vec<(&OtoEntry, Arc<LoadedWav>)> = Vec::with_capacity(entries.len());
            for entry in entries {
                if let Some(wav) = vb.get_wav(&entry.wav_rel_path) {
                    if wav.samples.len() >= 64 {
                        segments.push((entry, wav));
                    }
                }
            }
            if segments.len() == 1 {
                let (entry, wav) = &segments[0];
                return synthesize_from_utau_sample(
                    &resolved,
                    entry,
                    wav,
                    note_len,
                    sample_rate,
                    note_len,
                    0,
                    true,
                    true,
                );
            } else if segments.len() > 1 {
                return synthesize_concatenated_utau_segments(
                    &resolved,
                    &segments,
                    note_len,
                    sample_rate,
                );
            }
        }
    }

    synthesize_formant_fallback(&resolved, &phonemes, note_len, sample_rate)
}

fn ms_to_samples_f32(ms: f32, sample_rate: u32) -> usize {
    ((ms.max(0.0) / 1000.0) * sample_rate as f32).round() as usize
}

fn synthesize_concatenated_utau_segments(
    note: &VocalNote,
    segments: &[(&OtoEntry, Arc<LoadedWav>)],
    note_len: usize,
    sample_rate: u32,
) -> Vec<f32> {
    let n = segments.len();
    let default_overlap = (sample_rate as usize / 80).clamp(64, 512);

    // Compute per-boundary overlap from the incoming segment's oto.ini overlap_ms.
    let mut overlaps = Vec::with_capacity(n.saturating_sub(1));
    for idx in 1..n {
        let ov_ms = segments[idx].0.overlap_ms;
        let ov = if ov_ms > 0.0 {
            ms_to_samples_f32(ov_ms, sample_rate).clamp(48, 1024)
        } else {
            default_overlap
        };
        overlaps.push(ov);
    }
    let total_overlap: usize = overlaps.iter().sum();
    let total_with_overlaps = note_len.saturating_add(total_overlap);

    let is_vowel_alias = |alias: &str| -> bool {
        let lower = alias.trim().trim_end_matches(|c: char| c.is_ascii_digit()).to_lowercase();
        let last = lower.split_whitespace().last().unwrap_or("");
        matches!(
            last,
            "aa" | "ae" | "ah" | "ao" | "aw" | "ax" | "ay" | "eh" | "er" | "ey"
                | "ih" | "iy" | "ow" | "oy" | "uh" | "uw" | "a" | "e" | "i" | "o" | "u"
        )
    };

    let weights: Vec<usize> = segments
        .iter()
        .enumerate()
        .map(|(idx, (entry, _))| {
            let mut w = if is_vowel_alias(&entry.alias) { 3 } else { 1 };
            if idx + 1 == n && !entry.alias.contains('-') {
                w += 1;
            }
            w
        })
        .collect();
    let weight_sum: usize = weights.iter().sum::<usize>().max(1);

    let mut out = vec![0.0f32; note_len];
    let mut cursor = 0usize;
    let mut remaining = total_with_overlaps;

    for (idx, (entry, wav)) in segments.iter().enumerate() {
        let preutt_samples = ms_to_samples_f32(entry.preutterance_ms, sample_rate).min(1024);
        let in_ov = if idx > 0 { overlaps[idx - 1] } else { 0 };
        let out_ov = if idx + 1 < n { overlaps[idx] } else { 0 };

        let seg_len = if idx + 1 == n {
            remaining.max(128)
        } else {
            let proportional = (total_with_overlaps * weights[idx]) / weight_sum;
            // Ensure enough room for preutterance + crossfade without starving later segments
            let min_seg = (in_ov + out_ov + preutt_samples / 2).max(128);
            let max_seg = remaining.saturating_sub(128 * (n - 1 - idx)).max(min_seg);
            let seg = proportional.clamp(min_seg, max_seg);
            remaining = remaining.saturating_sub(seg);
            seg
        };

        let seg_pcm = synthesize_from_utau_sample(
            note,
            entry,
            wav,
            seg_len,
            sample_rate,
            note_len,
            cursor,
            idx == 0,
            idx + 1 == n,
        );

        let fade_in = in_ov.min(seg_pcm.len() / 2);
        let fade_out = out_ov.min(seg_pcm.len() / 2);

        for (i, &s) in seg_pcm.iter().enumerate() {
            let dst = cursor + i;
            if dst >= note_len {
                break;
            }
            let mut gain = 1.0f32;
            if fade_in > 0 && i < fade_in {
                let t = (i as f32 + 0.5) / fade_in as f32;
                gain *= (0.5 * PI * t).sin();
            }
            if fade_out > 0 && i >= seg_pcm.len() - fade_out {
                let rem = seg_pcm.len() - 1 - i;
                let t = (rem as f32 + 0.5) / fade_out as f32;
                gain *= (0.5 * PI * t).sin();
            }
            out[dst] += s * gain;
        }

        // Advance cursor by segment length minus outgoing overlap so preutterance/overlap align
        cursor = cursor.saturating_add(seg_len.saturating_sub(out_ov));
    }

    out
}

pub fn synthesize_live_preview_pcm(
    midi_note: u8,
    lyric: &str,
    phonemes: &[String],
    voicebank: Option<&LoadedVoicebank>,
    g2p: &G2pRegistry,
    sample_rate: u32,
) -> Vec<f32> {
    let preview_note = VocalNote {
        id: "preview".to_string(),
        start_tick: 0,
        duration_ticks: 480,
        midi_note,
        lyric: lyric.to_string(),
        phonemes: phonemes.to_vec(),
        pitch_points: Vec::new(),
    };
    synthesize_note_pcm(&preview_note, 480, 150.0, sample_rate, voicebank, g2p)
}

fn compute_oto_cutoff_sample(offset: usize, cutoff_ms: f32, total: usize, sample_rate: u32) -> usize {
    if cutoff_ms > 0.0 {
        total.saturating_sub(ms_to_samples_f32(cutoff_ms, sample_rate))
    } else if cutoff_ms < 0.0 {
        (offset + ms_to_samples_f32(-cutoff_ms, sample_rate)).min(total)
    } else {
        total
    }
    .max(offset + 16)
    .min(total)
}

fn resolve_source_f0_hz(entry: &OtoEntry, wav: &LoadedWav) -> f32 {
    if let Some(frq) = wav.frq_f0_hz {
        return frq.clamp(65.0, 800.0);
    }
    if let Some(midi) = entry.base_midi_hint {
        return midi_to_hz(midi).clamp(65.0, 800.0);
    }
    wav.estimated_f0_hz.clamp(70.0, 600.0)
}

fn extract_pitch_marks(samples: &[f32], start: usize, end: usize, t0: f32) -> Vec<usize> {
    let mut marks = Vec::new();
    if end <= start + 8 || samples.is_empty() {
        return marks;
    }
    let step = (t0.round() as usize).max(16);
    let search_rad = (step / 3).max(4);
    let mut pos = start;
    while pos < end {
        let lo = pos.saturating_sub(search_rad).max(start);
        let hi = (pos + search_rad).min(end - 1);
        let mut best_idx = pos.min(end - 1);
        let mut best_val = f32::MIN;
        for (idx, &s) in samples[lo..=hi].iter().enumerate() {
            if s > best_val {
                best_val = s;
                best_idx = lo + idx;
            }
        }
        if marks.last().copied() != Some(best_idx) {
            marks.push(best_idx);
        }
        pos = best_idx.saturating_add(step);
    }
    if marks.is_empty() {
        marks.push((start + end) / 2);
    }
    marks
}

fn evaluate_target_hz_at_sample(
    note: &VocalNote,
    sample_in_note: usize,
    note_total_len: usize,
    sample_rate: u32,
) -> f32 {
    let base_hz = midi_to_hz(note.midi_note);
    let t_norm = (sample_in_note as f64 / note_total_len.max(1) as f64).clamp(0.0, 1.0);
    let rel_tick = t_norm * note.duration_ticks as f64;
    let curve_cents = evaluate_pitch_cents(note, rel_tick);
    let time_sec = sample_in_note as f32 / sample_rate as f32;
    let vibrato_cents = if time_sec > 0.16 {
        let depth_ramp = ((time_sec - 0.16) / 0.18).min(1.0);
        16.0 * depth_ramp * (2.0 * PI * 5.5 * time_sec).sin()
    } else {
        0.0
    };
    base_hz * 2.0f32.powf((curve_cents + vibrato_cents) / 1200.0)
}

#[allow(clippy::too_many_arguments)]
fn synthesize_from_utau_sample(
    note: &VocalNote,
    entry: &OtoEntry,
    wav: &LoadedWav,
    out_len: usize,
    sample_rate: u32,
    note_total_len: usize,
    seg_start_in_note: usize,
    apply_attack: bool,
    apply_release: bool,
) -> Vec<f32> {
    if out_len == 0 || wav.samples.is_empty() {
        return vec![0.0f32; out_len];
    }

    let total = wav.samples.len();
    let offset = ms_to_samples_f32(entry.offset_ms, sample_rate).min(total.saturating_sub(16));
    let cutoff = compute_oto_cutoff_sample(offset, entry.cutoff_ms, total, sample_rate);

    let consonant_end = (offset + ms_to_samples_f32(entry.consonant_ms, sample_rate))
        .max(offset + 8)
        .min(cutoff.saturating_sub(16).max(offset + 8));

    // 1. Keep consonant/transition region (offset..consonant_end) unstretched at 1.0x speed
    let fixed_len = (consonant_end - offset).min(out_len);
    let mut out = vec![0.0f32; out_len];
    for i in 0..fixed_len {
        out[i] = wav.samples[offset + i];
    }

    // 2. Synthesize steady vowel region (consonant_end..cutoff) using TD-PSOLA
    if fixed_len < out_len {
        let vowel_start = consonant_end;
        let vowel_end = cutoff.max(vowel_start + 16).min(total);
        let vowel_len = vowel_end.saturating_sub(vowel_start).max(16);

        let src_f0 = resolve_source_f0_hz(entry, wav);
        let t0 = (sample_rate as f32 / src_f0).clamp(24.0, 1024.0);
        let marks = extract_pitch_marks(&wav.samples, vowel_start, vowel_end, t0);

        let mut ola_buf = vec![0.0f32; out_len];
        let mut win_sum = vec![0.0f32; out_len];

        let blend_len = (t0.round() as usize).min(fixed_len).min(256);
        let syn_start = fixed_len.saturating_sub(blend_len);

        let mut syn_pos = syn_start as f64;
        let mut u_rel = 0.0f64;
        let mut dir_forward = true;
        let max_u = (vowel_len.saturating_sub(1)) as f64;

        let init_hz = evaluate_target_hz_at_sample(
            note,
            seg_start_in_note + syn_start,
            note_total_len,
            sample_rate,
        );
        let mut smooth_hz = init_hz;
        // ~6 ms one-pole portamento smoothing per synthesis period
        let smooth_alpha = 0.35f32;

        while syn_pos < out_len as f64 + t0 as f64 {
            let cur_out_idx = (syn_pos.round() as usize).min(out_len.saturating_sub(1));
            let target_hz = evaluate_target_hz_at_sample(
                note,
                seg_start_in_note + cur_out_idx,
                note_total_len,
                sample_rate,
            );
            smooth_hz += smooth_alpha * (target_hz - smooth_hz);
            let clamped_hz = smooth_hz.clamp(65.0, 1200.0);
            let syn_period = (sample_rate as f32 / clamped_hz).clamp(20.0, 1200.0) as f64;

            // Snap analysis cursor to nearest phase-locked pitch mark
            let desired_src = vowel_start as f64 + u_rel;
            let idx = marks.partition_point(|&m| (m as f64) < desired_src);
            let mark = if idx == 0 {
                marks[0]
            } else if idx >= marks.len() {
                marks[marks.len() - 1]
            } else {
                let m0 = marks[idx - 1];
                let m1 = marks[idx];
                if (desired_src - m0 as f64).abs() <= (m1 as f64 - desired_src).abs() {
                    m0
                } else {
                    m1
                }
            };

            // Window half-width preserves formants (t0) while avoiding gaps on large pitch drops
            let half_w = t0.max(syn_period as f32 * 0.6).clamp(24.0, 1536.0);
            let half_w_i = half_w.ceil() as isize;
            let syn_center = syn_pos.round() as isize;

            for d in -half_w_i..=half_w_i {
                let dst_i = syn_center + d;
                if dst_i < 0 || dst_i >= out_len as isize {
                    continue;
                }
                let src_i = mark as isize + d;
                if src_i < 0 || src_i >= total as isize {
                    continue;
                }
                let w = 0.5 * (1.0 + (PI * d as f32 / half_w).cos());
                ola_buf[dst_i as usize] += wav.samples[src_i as usize] * w;
                win_sum[dst_i as usize] += w;
            }

            syn_pos += syn_period;
            if max_u > 1.0 {
                if dir_forward {
                    u_rel += syn_period;
                    if u_rel >= max_u {
                        u_rel = (2.0 * max_u - u_rel).clamp(0.0, max_u);
                        dir_forward = false;
                    }
                } else {
                    u_rel -= syn_period;
                    if u_rel <= 0.0 {
                        u_rel = (-u_rel).clamp(0.0, max_u);
                        dir_forward = true;
                    }
                }
            }
        }

        for i in syn_start..out_len {
            let norm = win_sum[i];
            let ps_sample = if norm > 1e-4 { ola_buf[i] / norm } else { 0.0 };
            if i < fixed_len && blend_len > 0 {
                let t = (i - syn_start) as f32 / blend_len as f32;
                let fade = 0.5 * (1.0 - (PI * t).cos());
                out[i] = out[i] * (1.0 - fade) + ps_sample * fade;
            } else {
                out[i] = ps_sample;
            }
        }
    }

    // 3. Smooth attack / release de-click ramps
    if apply_attack {
        let attack_len = (sample_rate as usize / 200).clamp(16, 256).min(out_len / 6);
        for i in 0..attack_len {
            let fade = 0.5 * (1.0 - (PI * i as f32 / attack_len as f32).cos());
            out[i] *= fade;
        }
    }
    if apply_release {
        let release_len = (sample_rate as usize / 25).clamp(24, 1920).min(out_len / 4);
        for i in 0..release_len {
            let idx = out_len - 1 - i;
            let fade = 0.5 * (1.0 - (PI * i as f32 / release_len as f32).cos());
            out[idx] *= fade;
        }
    }

    out
}

fn synthesize_formant_fallback(
    note: &VocalNote,
    phonemes: &[String],
    out_len: usize,
    sample_rate: u32,
) -> Vec<f32> {
    let base_hz = midi_to_hz(note.midi_note);
    let vowel = phonemes
        .iter()
        .rev()
        .find_map(|p| match p.to_ascii_lowercase().as_str() {
            "i" | "iy" | "ih" => Some((300.0f32, 2200.0f32)),
            "u" | "uw" | "uh" => Some((350.0, 900.0)),
            "e" | "eh" | "ey" => Some((500.0, 1800.0)),
            "o" | "ow" | "ao" | "oy" => Some((500.0, 1000.0)),
            "a" | "aa" | "ae" | "ah" | "ax" | "ay" | "aw" | "er" => Some((750.0, 1200.0)),
            _ => None,
        })
        .unwrap_or((750.0, 1200.0));

    let attack = (sample_rate as usize / 50).min(out_len / 4).max(16);
    let release = (sample_rate as usize / 25).min(out_len / 3).max(24);
    let mut out = vec![0.0f32; out_len];
    let mut f0_phase = 0.0f32;
    let mut f1_phase = 0.0f32;
    let mut f2_phase = 0.0f32;

    for i in 0..out_len {
        let t_norm = i as f64 / out_len.max(1) as f64;
        let rel_tick = t_norm * note.duration_ticks as f64;
        let curve_cents = evaluate_pitch_cents(note, rel_tick);
        let time_sec = i as f32 / sample_rate as f32;
        let vibrato_cents = if time_sec > 0.16 {
            let ramp = ((time_sec - 0.16) / 0.16).min(1.0);
            18.0 * ramp * (2.0 * PI * 5.5 * time_sec).sin()
        } else {
            0.0
        };
        let f0 = base_hz * 2.0f32.powf((curve_cents + vibrato_cents) / 1200.0);

        f0_phase = (f0_phase + f0 / sample_rate as f32).fract();
        f1_phase = (f1_phase + vowel.0 / sample_rate as f32).fract();
        f2_phase = (f2_phase + vowel.1 / sample_rate as f32).fract();

        // Glottal pulse + dual-formant vocal resonance
        let glottal = (2.0 * PI * f0_phase).sin()
            + 0.45 * (4.0 * PI * f0_phase).sin()
            + 0.20 * (6.0 * PI * f0_phase).sin();
        let formant = 0.55 * (2.0 * PI * f1_phase).sin() + 0.25 * (2.0 * PI * f2_phase).sin();
        let sample = 0.24 * (0.65 * glottal + 0.35 * glottal * formant);

        let env = if i < attack {
            i as f32 / attack as f32
        } else if i >= out_len - release {
            (out_len - 1 - i) as f32 / release as f32
        } else {
            1.0
        };
        out[i] = sample * env;
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_oto_ini_and_synthesizes_fallback() {
        let mut entries = Vec::new();
        let mut index = HashMap::new();
        parse_oto_ini(
            "_ka.wav=か,25,110,-60,30,15\n",
            Path::new(""),
            &mut entries,
            &mut index,
        );
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].alias, "か");
        assert_eq!(entries[0].cutoff_ms, -60.0);

        let g2p = G2pRegistry::default();
        let pcm = synthesize_live_preview_pcm(60, "か", &[], None, &g2p, 48000);
        assert!(!pcm.is_empty());
        assert!(pcm.iter().any(|&s| s.abs() > 0.01));
    }

    #[test]
    fn parses_prefix_map_resolves_diphones_and_cutoff() {
        let mut entries = Vec::new();
        let mut alias_index = HashMap::new();
        parse_oto_ini(
            "000.wav=- l,100,80,1500,50,20\n000.wav=l ah,200,80,1000,50,20\n000.wav=ah v,300,80,500,50,20\n000.wav=v -,400,80,0,50,20\n",
            Path::new("G3"),
            &mut entries,
            &mut alias_index,
        );
        parse_oto_ini(
            "000.wav=- l2,100,80,1500,50,20\n000.wav=l ah2,200,80,1000,50,20\n000.wav=ah v2,300,80,500,50,20\n000.wav=v -2,400,80,0,50,20\n",
            Path::new("C4"),
            &mut entries,
            &mut alias_index,
        );
        let mut prefix_map = HashMap::new();
        parse_prefix_map("C4\t\t2\nG3\t\t\n", &mut prefix_map);
        assert_eq!(prefix_map.get(&60), Some(&("".to_string(), "2".to_string())));
        assert_eq!(prefix_map.get(&55), None);

        let vb = LoadedVoicebank {
            root_dir: PathBuf::from("."),
            target_sample_rate: 48000,
            entries,
            alias_index,
            prefix_map,
            wav_paths: HashMap::new(),
            wav_cache: Mutex::new(LazyWavCache::new()),
        };

        let love_c4 = vb.resolve_entries_for_note(
            "love",
            &["l".into(), "ah".into(), "v".into()],
            60,
        );
        let aliases_c4: Vec<&str> = love_c4.iter().map(|e| e.alias.as_str()).collect();
        assert_eq!(aliases_c4, vec!["- l2", "l ah2", "ah v2", "v -2"]);

        let love_g3 = vb.resolve_entries_for_note(
            "love",
            &["l".into(), "ah".into(), "v".into()],
            55,
        );
        let aliases_g3: Vec<&str> = love_g3.iter().map(|e| e.alias.as_str()).collect();
        assert_eq!(aliases_g3, vec!["- l", "l ah", "ah v", "v -"]);

        // Positive cutoff_ms is distance from end of WAV; negative is length from offset.
        let total = 48000 * 3; // 3000 ms
        let offset = 48000 / 2; // 500 ms
        assert_eq!(compute_oto_cutoff_sample(offset, 1000.0, total, 48000), 48000 * 2);
        assert_eq!(compute_oto_cutoff_sample(offset, -250.0, total, 48000), offset + 12000);
    }

    #[test]
    fn infers_subfolder_pitch_and_parses_frq_header() {
        assert_eq!(infer_midi_from_rel_path("G3/000.wav"), Some(55));
        assert_eq!(infer_midi_from_rel_path("voice/C#4/ka.wav"), Some(61));
        assert_eq!(infer_midi_from_rel_path("F4\\a.wav"), Some(65));
        assert_eq!(infer_midi_from_rel_path("ka.wav"), None);

        let dir = std::env::temp_dir().join("crimson_voice_frq_test");
        let _ = fs::create_dir_all(&dir);
        let wav_path = dir.join("test_a.wav");
        let frq_path = dir.join("test_a_wav.frq");
        let mut frq_bytes = Vec::with_capacity(20);
        frq_bytes.extend_from_slice(b"FREQ0003");
        frq_bytes.extend_from_slice(&256u32.to_le_bytes());
        frq_bytes.extend_from_slice(&196.5f64.to_le_bytes());
        fs::write(&frq_path, &frq_bytes).expect("write frq");

        let parsed = read_utau_frq_avg_hz(&wav_path);
        let _ = fs::remove_file(&frq_path);
        let _ = fs::remove_dir(&dir);
        assert_eq!(parsed, Some(196.5));
    }

    #[test]
    fn td_psola_preserves_consonant_and_shifts_pitch_cleanly() {
        let sr = 48000u32;
        let src_hz = 196.0f32; // G3
        let samples: Vec<f32> = (0..sr as usize)
            .map(|i| {
                let t = i as f32 / sr as f32;
                0.5 * (2.0 * PI * src_hz * t).sin() + 0.25 * (4.0 * PI * src_hz * t).sin()
            })
            .collect();

        let entry = OtoEntry {
            wav_rel_path: "G3/a.wav".to_string(),
            alias: "a".to_string(),
            offset_ms: 20.0,
            consonant_ms: 50.0,
            cutoff_ms: -400.0,
            preutterance_ms: 25.0,
            overlap_ms: 15.0,
            base_midi_hint: Some(55), // G3
        };
        let wav = LoadedWav {
            sample_rate: sr,
            samples,
            estimated_f0_hz: 261.63, // Intentionally wrong fallback to ensure base_midi_hint wins
            frq_f0_hz: None,
        };
        assert!((resolve_source_f0_hz(&entry, &wav) - 196.0).abs() < 0.1);

        let note = VocalNote {
            id: "n1".to_string(),
            start_tick: 0,
            duration_ticks: 480,
            midi_note: 67, // G4 = 392 Hz (one octave up)
            lyric: "a".to_string(),
            phonemes: vec!["aa".to_string()],
            pitch_points: Vec::new(),
        };

        let out_len = 24000usize; // 0.5s
        let pcm = synthesize_from_utau_sample(
            &note,
            &entry,
            &wav,
            out_len,
            sr,
            out_len,
            0,
            true,
            true,
        );
        assert_eq!(pcm.len(), out_len);
        assert!(pcm.iter().all(|s| s.is_finite()));
        assert!(pcm.iter().any(|&s| s.abs() > 0.1));
        // Attack and release ramps start/end near zero
        assert!(pcm[0].abs() < 1e-4);
        assert!(pcm[out_len - 1].abs() < 1e-4);

        // Estimate F0 in steady vowel region (around 0.25s) and confirm it shifted up near 392 Hz
        let est = estimate_f0_hz(&pcm[6000..18000], sr);
        assert!(
            (est - 392.0).abs() < 25.0,
            "Expected shifted F0 near 392 Hz, got {} Hz",
            est
        );
    }
}
