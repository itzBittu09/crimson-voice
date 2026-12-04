use std::collections::HashMap;
use std::f32::consts::PI;
use std::fs;
use std::path::{Path, PathBuf};

use crate::g2p::G2pRegistry;
use crate::score::{evaluate_pitch_cents, tick_to_sample, VocalNote};

#[derive(Debug, Clone)]
pub struct OtoEntry {
    pub wav_rel_path: String,
    pub alias: String,
    pub offset_ms: f32,
    pub consonant_ms: f32,
    pub cutoff_ms: f32,
    pub preutterance_ms: f32,
    pub overlap_ms: f32,
}

#[derive(Debug, Clone)]
pub struct LoadedWav {
    pub sample_rate: u32,
    pub samples: Vec<f32>,
    pub estimated_f0_hz: f32,
}

#[derive(Debug, Clone)]
pub struct LoadedVoicebank {
    pub root_dir: PathBuf,
    pub entries: Vec<OtoEntry>,
    pub alias_index: HashMap<String, usize>,
    pub wav_cache: HashMap<String, LoadedWav>,
}

impl LoadedVoicebank {
    pub fn load_from_dir(path: &Path, target_sample_rate: u32) -> Result<Self, String> {
        if !path.is_dir() {
            return Err(format!("Voicebank directory not found: {}", path.display()));
        }
        let mut entries = Vec::new();
        let mut alias_index = HashMap::new();
        let mut wav_cache = HashMap::new();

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
                    } else if fname.ends_with(".wav") {
                        if let Ok(rel) = p.strip_prefix(path) {
                            let rel_key = rel.to_string_lossy().replace('\\', "/");
                            if let Ok(wav) = load_wav_mono_f32(&p, target_sample_rate) {
                                // Also register bare stem alias if oto.ini doesn't cover it
                                let stem = p
                                    .file_stem()
                                    .and_then(|s| s.to_str())
                                    .unwrap_or_default()
                                    .to_lowercase();
                                if !stem.is_empty() && !alias_index.contains_key(&stem) {
                                    let idx = entries.len();
                                    entries.push(OtoEntry {
                                        wav_rel_path: rel_key.clone(),
                                        alias: stem.clone(),
                                        offset_ms: 20.0,
                                        consonant_ms: 90.0,
                                        cutoff_ms: -40.0,
                                        preutterance_ms: 25.0,
                                        overlap_ms: 15.0,
                                    });
                                    alias_index.insert(stem, idx);
                                }
                                wav_cache.insert(rel_key, wav);
                            }
                        }
                    }
                }
            }
        }

        Ok(Self {
            root_dir: path.to_path_buf(),
            entries,
            alias_index,
            wav_cache,
        })
    }

    pub fn find_entry(&self, lyric: &str, phonemes: &[String]) -> Option<&OtoEntry> {
        let lower_lyric = lyric.trim().to_lowercase();
        if let Some(&idx) = self.alias_index.get(&lower_lyric) {
            return self.entries.get(idx);
        }
        let joined = phonemes.join("").to_lowercase();
        if !joined.is_empty() {
            if let Some(&idx) = self.alias_index.get(&joined) {
                return self.entries.get(idx);
            }
        }
        for token in phonemes {
            let t = token.to_lowercase();
            if let Some(&idx) = self.alias_index.get(&t) {
                return self.entries.get(idx);
            }
        }
        // Vowel fallback
        for v in ["a", "i", "u", "e", "o"] {
            if let Some(&idx) = self.alias_index.get(v) {
                return self.entries.get(idx);
            }
        }
        self.entries.first()
    }
}

#[derive(Default)]
pub struct VoicebankLibrary {
    cache: HashMap<String, LoadedVoicebank>,
}

impl VoicebankLibrary {
    pub fn get_or_load(
        &mut self,
        internal_path: &str,
        sample_rate: u32,
    ) -> Option<&LoadedVoicebank> {
        if internal_path.trim().is_empty() {
            return None;
        }
        if !self.cache.contains_key(internal_path) {
            if let Ok(vb) = LoadedVoicebank::load_from_dir(Path::new(internal_path), sample_rate) {
                self.cache.insert(internal_path.to_string(), vb);
            } else {
                return None;
            }
        }
        self.cache.get(internal_path)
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
        entries.push(OtoEntry {
            wav_rel_path: wav_rel,
            alias,
            offset_ms,
            consonant_ms,
            cutoff_ms,
            preutterance_ms,
            overlap_ms,
        });
        alias_index.entry(key).or_insert(idx);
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
    let estimated_f0_hz = estimate_f0_hz(&resampled, target_sample_rate);

    Ok(LoadedWav {
        sample_rate: target_sample_rate,
        samples: resampled,
        estimated_f0_hz,
    })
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
        if let Some(entry) = vb.find_entry(&note.lyric, &phonemes) {
            if let Some(wav) = vb.wav_cache.get(&entry.wav_rel_path) {
                if wav.samples.len() >= 64 {
                    return synthesize_from_utau_sample(
                        &resolved,
                        entry,
                        wav,
                        note_len,
                        sample_rate,
                    );
                }
            }
        }
    }

    synthesize_formant_fallback(&resolved, &phonemes, note_len, sample_rate)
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

fn synthesize_from_utau_sample(
    note: &VocalNote,
    entry: &OtoEntry,
    wav: &LoadedWav,
    out_len: usize,
    sample_rate: u32,
) -> Vec<f32> {
    let ms_to_samples = |ms: f32| -> usize { ((ms.max(0.0) / 1000.0) * sample_rate as f32) as usize };

    let total = wav.samples.len();
    let offset = ms_to_samples(entry.offset_ms).min(total.saturating_sub(16));
    let cutoff = if entry.cutoff_ms < 0.0 {
        total.saturating_sub(ms_to_samples(-entry.cutoff_ms))
    } else if entry.cutoff_ms > 0.0 {
        (offset + ms_to_samples(entry.cutoff_ms)).min(total)
    } else {
        total
    }
    .max(offset + 16)
    .min(total);

    let consonant_end = (offset + ms_to_samples(entry.consonant_ms))
        .max(offset + 8)
        .min(cutoff.saturating_sub(8).max(offset + 8));
    let overlap_samples = ms_to_samples(entry.overlap_ms).min(2048);

    // Slice & stretch source region to out_len using ping-pong vowel loop with crossfade
    let mut stretched = vec![0.0f32; out_len];
    let fixed_len = (consonant_end - offset).min(out_len);
    for i in 0..fixed_len {
        let mut s = wav.samples[offset + i];
        if overlap_samples > 4 && i < overlap_samples {
            let fade = 0.5 * (1.0 - (PI * i as f32 / overlap_samples as f32).cos());
            s *= fade;
        }
        stretched[i] = s;
    }

    let vowel_start = consonant_end;
    let vowel_len = cutoff.saturating_sub(vowel_start).max(16);
    let mut dir_forward = true;
    let mut v_pos = 0usize;
    for i in fixed_len..out_len {
        let sample_idx = (vowel_start + v_pos).min(total - 1);
        stretched[i] = wav.samples[sample_idx];
        if dir_forward {
            if v_pos + 1 >= vowel_len {
                dir_forward = false;
            } else {
                v_pos += 1;
            }
        } else if v_pos == 0 {
            dir_forward = true;
        } else {
            v_pos -= 1;
        }
    }

    // Apply pitch shifting + vibrato + formant compensation
    let base_hz = midi_to_hz(note.midi_note);
    let src_f0 = wav.estimated_f0_hz.max(70.0);
    let mut out = vec![0.0f32; out_len];
    let mut phase_cursor = 0.0f64;
    let mut tilt_lp = 0.0f32;

    let fade_out_len = (sample_rate as usize / 25).min(out_len / 4).max(16);
    for i in 0..out_len {
        let t_norm = i as f64 / out_len.max(1) as f64;
        let rel_tick = t_norm * note.duration_ticks as f64;
        let curve_cents = evaluate_pitch_cents(note, rel_tick);
        let time_sec = i as f32 / sample_rate as f32;
        let vibrato_cents = if time_sec > 0.16 {
            let depth_ramp = ((time_sec - 0.16) / 0.18).min(1.0);
            18.0 * depth_ramp * (2.0 * PI * 5.5 * time_sec).sin()
        } else {
            0.0
        };
        let target_hz = base_hz * 2.0f32.powf((curve_cents + vibrato_cents) / 1200.0);
        let pitch_ratio = (target_hz / src_f0).clamp(0.35, 3.0) as f64;

        let idx = (phase_cursor as usize).min(stretched.len() - 1);
        let frac = (phase_cursor - idx as f64) as f32;
        let next_idx = (idx + 1).min(stretched.len() - 1);
        let raw = stretched[idx] + (stretched[next_idx] - stretched[idx]) * frac;

        // Gentle formant tilt compensation so octave shifts stay natural
        let formant_alpha = (0.35 / (pitch_ratio as f32).sqrt()).clamp(0.12, 0.75);
        tilt_lp += formant_alpha * (raw - tilt_lp);
        let shaped = 0.75 * tilt_lp + 0.25 * raw;

        let env = if i >= out_len - fade_out_len {
            let rem = out_len - 1 - i;
            0.5 * (1.0 - (PI * rem as f32 / fade_out_len as f32).cos())
        } else {
            1.0
        };
        out[i] = shaped * env;

        phase_cursor += pitch_ratio;
        if phase_cursor >= (stretched.len() - 1) as f64 {
            let loop_back = (vowel_len.min(stretched.len() / 2)).max(64) as f64;
            phase_cursor = (phase_cursor - loop_back).max(0.0);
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
            "i" => Some((300.0f32, 2200.0f32)),
            "u" => Some((350.0, 900.0)),
            "e" => Some((500.0, 1800.0)),
            "o" => Some((500.0, 1000.0)),
            "a" => Some((750.0, 1200.0)),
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
}
