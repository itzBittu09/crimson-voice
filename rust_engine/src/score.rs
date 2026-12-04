use std::collections::HashMap;
use std::f32::consts::PI;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PitchCurveMode {
    Linear,
    SCurve,
    Step,
}

impl PitchCurveMode {
    pub fn from_wire(value: &str) -> Self {
        match value {
            "s_curve" => Self::SCurve,
            "step" => Self::Step,
            _ => Self::Linear,
        }
    }

    pub fn as_wire(self) -> &'static str {
        match self {
            Self::Linear => "linear",
            Self::SCurve => "s_curve",
            Self::Step => "step",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TimeSignature {
    pub numerator: u32,
    pub denominator: u32,
}

impl Default for TimeSignature {
    fn default() -> Self {
        Self {
            numerator: 4,
            denominator: 4,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct PitchPoint {
    pub tick: u64,
    pub offset_cents: f32,
    pub mode: PitchCurveMode,
}

#[derive(Debug, Clone, PartialEq)]
pub struct VocalNote {
    pub id: String,
    pub start_tick: u64,
    pub duration_ticks: u64,
    pub midi_note: u8,
    pub lyric: String,
    pub phonemes: Vec<String>,
    pub pitch_points: Vec<PitchPoint>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VoicebankLink {
    pub voicebank_id: String,
    pub display_name: String,
    pub internal_path: String,
    pub source_uri_hint: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct VocalTrack {
    pub track_id: String,
    pub name: String,
    pub volume: f32,
    pub pan: f32,
    pub mute: bool,
    pub solo: bool,
    pub voicebank_link: Option<VoicebankLink>,
    pub notes: Vec<VocalNote>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct VocalProject {
    pub schema_version: u32,
    pub project_name: String,
    pub ppq: u32,
    pub tempo_bpm: f64,
    pub time_signature: TimeSignature,
    pub tracks: Vec<VocalTrack>,
}

impl Default for VocalProject {
    fn default() -> Self {
        Self {
            schema_version: 1,
            project_name: "Untitled Project".to_string(),
            ppq: 480,
            tempo_bpm: 120.0,
            time_signature: TimeSignature::default(),
            tracks: Vec::new(),
        }
    }
}

pub fn tick_to_sample(tick: u64, ppq: u32, tempo_bpm: f64, sample_rate: u32) -> u64 {
    let safe_ppq = ppq.max(96) as f64;
    let safe_bpm = tempo_bpm.clamp(30.0, 300.0);
    let beats = tick as f64 / safe_ppq;
    let seconds = beats * (60.0 / safe_bpm);
    (seconds * sample_rate as f64).round().max(0.0) as u64
}

pub fn sample_to_tick(sample: u64, ppq: u32, tempo_bpm: f64, sample_rate: u32) -> u64 {
    let safe_ppq = ppq.max(96) as f64;
    let safe_bpm = tempo_bpm.clamp(30.0, 300.0);
    let safe_sr = sample_rate.max(8000) as f64;
    let seconds = sample as f64 / safe_sr;
    let beats = seconds * (safe_bpm / 60.0);
    (beats * safe_ppq).round().max(0.0) as u64
}

pub fn evaluate_pitch_cents(note: &VocalNote, rel_tick: f64) -> f32 {
    if note.pitch_points.is_empty() {
        return 0.0;
    }
    let points = &note.pitch_points;
    let first = &points[0];
    if rel_tick <= first.tick as f64 {
        if first.tick == 0 {
            return first.offset_cents.clamp(-1200.0, 1200.0);
        }
        let t = (rel_tick / first.tick as f64).clamp(0.0, 1.0) as f32;
        return interpolate_cents(0.0, first.offset_cents, t, first.mode);
    }

    for pair in points.windows(2) {
        let a = &pair[0];
        let b = &pair[1];
        if rel_tick >= a.tick as f64 && rel_tick <= b.tick as f64 {
            let span = (b.tick.saturating_sub(a.tick)) as f64;
            if span <= 0.0 {
                return b.offset_cents.clamp(-1200.0, 1200.0);
            }
            let t = ((rel_tick - a.tick as f64) / span).clamp(0.0, 1.0) as f32;
            return interpolate_cents(a.offset_cents, b.offset_cents, t, b.mode);
        }
    }

    points
        .last()
        .map(|p| p.offset_cents.clamp(-1200.0, 1200.0))
        .unwrap_or(0.0)
}

fn interpolate_cents(a: f32, b: f32, t: f32, mode: PitchCurveMode) -> f32 {
    let raw = match mode {
        PitchCurveMode::Linear => a + (b - a) * t,
        PitchCurveMode::Step => {
            if t >= 1.0 {
                b
            } else {
                a
            }
        }
        PitchCurveMode::SCurve => {
            let s = 0.5 * (1.0 - (t * PI).cos());
            a + (b - a) * s
        }
    };
    raw.clamp(-1200.0, 1200.0)
}

// --- Zero-dependency JSON Parser & Serializer for .vproj.json ---

#[derive(Debug, Clone)]
pub enum JsonValue {
    Null,
    Bool(bool),
    Number(f64),
    String(String),
    Array(Vec<JsonValue>),
    Object(HashMap<String, JsonValue>),
}

impl JsonValue {
    pub fn as_obj(&self) -> Option<&HashMap<String, JsonValue>> {
        match self {
            Self::Object(map) => Some(map),
            _ => None,
        }
    }

    pub fn as_arr(&self) -> Option<&[JsonValue]> {
        match self {
            Self::Array(arr) => Some(arr),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            Self::String(s) => Some(s.as_str()),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Self::Number(n) => Some(*n),
            _ => None,
        }
    }

    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Self::Bool(b) => Some(*b),
            _ => None,
        }
    }
}

struct JsonParser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> JsonParser<'a> {
    fn new(input: &'a str) -> Self {
        Self {
            bytes: input.as_bytes(),
            pos: 0,
        }
    }

    fn skip_ws(&mut self) {
        while self.pos < self.bytes.len() && self.bytes[self.pos].is_ascii_whitespace() {
            self.pos += 1;
        }
    }

    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn parse_value(&mut self) -> Result<JsonValue, String> {
        self.skip_ws();
        let ch = self.peek().ok_or_else(|| "Unexpected EOF".to_string())?;
        match ch {
            b'{' => self.parse_object(),
            b'[' => self.parse_array(),
            b'"' => self.parse_string().map(JsonValue::String),
            b't' | b'f' => self.parse_bool(),
            b'n' => self.parse_null(),
            b'-' | b'0'..=b'9' => self.parse_number(),
            _ => Err(format!("Unexpected token '{}' at {}", ch as char, self.pos)),
        }
    }

    fn parse_object(&mut self) -> Result<JsonValue, String> {
        self.pos += 1; // '{'
        let mut map = HashMap::new();
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.pos += 1;
            return Ok(JsonValue::Object(map));
        }
        loop {
            self.skip_ws();
            if self.peek() != Some(b'"') {
                return Err(format!("Expected object key string at {}", self.pos));
            }
            let key = self.parse_string()?;
            self.skip_ws();
            if self.peek() != Some(b':') {
                return Err(format!("Expected ':' at {}", self.pos));
            }
            self.pos += 1;
            let value = self.parse_value()?;
            map.insert(key, value);
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b'}') => {
                    self.pos += 1;
                    break;
                }
                _ => return Err(format!("Expected ',' or '}}' at {}", self.pos)),
            }
        }
        Ok(JsonValue::Object(map))
    }

    fn parse_array(&mut self) -> Result<JsonValue, String> {
        self.pos += 1; // '['
        let mut arr = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.pos += 1;
            return Ok(JsonValue::Array(arr));
        }
        loop {
            let val = self.parse_value()?;
            arr.push(val);
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b']') => {
                    self.pos += 1;
                    break;
                }
                _ => return Err(format!("Expected ',' or ']' at {}", self.pos)),
            }
        }
        Ok(JsonValue::Array(arr))
    }

    fn parse_string(&mut self) -> Result<String, String> {
        self.pos += 1; // '"'
        let mut out = String::new();
        while self.pos < self.bytes.len() {
            let b = self.bytes[self.pos];
            if b == b'"' {
                self.pos += 1;
                return Ok(out);
            }
            if b == b'\\' {
                self.pos += 1;
                let esc = *self
                    .bytes
                    .get(self.pos)
                    .ok_or_else(|| "Incomplete escape".to_string())?;
                self.pos += 1;
                match esc {
                    b'"' => out.push('"'),
                    b'\\' => out.push('\\'),
                    b'/' => out.push('/'),
                    b'b' => out.push('\u{0008}'),
                    b'f' => out.push('\u{000C}'),
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'u' => {
                        let hex_bytes = self
                            .bytes
                            .get(self.pos..self.pos + 4)
                            .ok_or_else(|| "Incomplete unicode escape".to_string())?;
                        let hex_str = std::str::from_utf8(hex_bytes)
                            .map_err(|_| "Invalid UTF-8 in unicode escape".to_string())?;
                        let code = u16::from_str_radix(hex_str, 16)
                            .map_err(|_| "Invalid hex unicode escape".to_string())?;
                        self.pos += 4;
                        if (0xD800..=0xDBFF).contains(&code) {
                            if self.bytes.get(self.pos..self.pos + 2) == Some(b"\\u") {
                                if let Some(low_bytes) = self.bytes.get(self.pos + 2..self.pos + 6) {
                                    if let Ok(low_str) = std::str::from_utf8(low_bytes) {
                                        if let Ok(low) = u16::from_str_radix(low_str, 16) {
                                            if (0xDC00..=0xDFFF).contains(&low) {
                                                let combined = 0x10000
                                                    + (((code as u32 - 0xD800) << 10)
                                                        | (low as u32 - 0xDC00));
                                                if let Some(c) = char::from_u32(combined) {
                                                    out.push(c);
                                                    self.pos += 6;
                                                    continue;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if let Some(c) = char::from_u32(code as u32) {
                            out.push(c);
                        }
                    }
                    other => out.push(other as char),
                }
            } else {
                let rest = std::str::from_utf8(&self.bytes[self.pos..])
                    .map_err(|_| "Invalid UTF-8 in JSON string".to_string())?;
                let ch = rest.chars().next().ok_or_else(|| "EOF in string".to_string())?;
                out.push(ch);
                self.pos += ch.len_utf8();
            }
        }
        Err("Unterminated string".to_string())
    }

    fn parse_bool(&mut self) -> Result<JsonValue, String> {
        if self.bytes[self.pos..].starts_with(b"true") {
            self.pos += 4;
            Ok(JsonValue::Bool(true))
        } else if self.bytes[self.pos..].starts_with(b"false") {
            self.pos += 5;
            Ok(JsonValue::Bool(false))
        } else {
            Err(format!("Invalid boolean at {}", self.pos))
        }
    }

    fn parse_null(&mut self) -> Result<JsonValue, String> {
        if self.bytes[self.pos..].starts_with(b"null") {
            self.pos += 4;
            Ok(JsonValue::Null)
        } else {
            Err(format!("Invalid null at {}", self.pos))
        }
    }

    fn parse_number(&mut self) -> Result<JsonValue, String> {
        let start = self.pos;
        if self.peek() == Some(b'-') {
            self.pos += 1;
        }
        while let Some(b) = self.peek() {
            if b.is_ascii_digit() || matches!(b, b'.' | b'e' | b'E' | b'+' | b'-') {
                self.pos += 1;
            } else {
                break;
            }
        }
        let slice = std::str::from_utf8(&self.bytes[start..self.pos])
            .map_err(|_| "Invalid UTF-8 in number".to_string())?;
        let val = slice
            .parse::<f64>()
            .map_err(|_| format!("Invalid number '{}'", slice))?;
        Ok(JsonValue::Number(val))
    }
}

pub fn parse_json(raw: &str) -> Result<JsonValue, String> {
    JsonParser::new(raw).parse_value()
}

fn obj_str(map: &HashMap<String, JsonValue>, key: &str) -> Option<String> {
    map.get(key).and_then(|v| v.as_str()).map(|s| s.to_string())
}

fn obj_f64(map: &HashMap<String, JsonValue>, key: &str) -> Option<f64> {
    map.get(key).and_then(|v| v.as_f64())
}

fn obj_bool(map: &HashMap<String, JsonValue>, key: &str) -> Option<bool> {
    map.get(key).and_then(|v| v.as_bool())
}

impl PitchPoint {
    pub fn from_json(val: &JsonValue) -> Option<Self> {
        let map = val.as_obj()?;
        Some(Self {
            tick: obj_f64(map, "tick").unwrap_or(0.0).max(0.0) as u64,
            offset_cents: obj_f64(map, "offset_cents").unwrap_or(0.0) as f32,
            mode: PitchCurveMode::from_wire(
                obj_str(map, "mode").as_deref().unwrap_or("linear"),
            ),
        })
    }

    pub fn push_json(&self, out: &mut String) {
        out.push_str("{\"tick\":");
        out.push_str(&self.tick.to_string());
        out.push_str(",\"offset_cents\":");
        out.push_str(&format!("{:.3}", self.offset_cents));
        out.push_str(",\"mode\":");
        push_json_string(out, self.mode.as_wire());
        out.push('}');
    }
}

impl VocalNote {
    pub fn from_json(val: &JsonValue) -> Option<Self> {
        let map = val.as_obj()?;
        let phonemes = map
            .get("phonemes")
            .and_then(|v| v.as_arr())
            .map(|arr| {
                arr.iter()
                    .filter_map(|item| item.as_str().map(|s| s.to_string()))
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        let mut pitch_points: Vec<PitchPoint> = map
            .get("pitch_points")
            .and_then(|v| v.as_arr())
            .map(|arr| arr.iter().filter_map(PitchPoint::from_json).collect())
            .unwrap_or_default();
        pitch_points.sort_by_key(|p| p.tick);

        Some(Self {
            id: obj_str(map, "id").unwrap_or_else(|| "note".to_string()),
            start_tick: obj_f64(map, "start_tick").unwrap_or(0.0).max(0.0) as u64,
            duration_ticks: obj_f64(map, "duration_ticks").unwrap_or(480.0).max(1.0) as u64,
            midi_note: obj_f64(map, "midi_note").unwrap_or(60.0).clamp(0.0, 127.0) as u8,
            lyric: obj_str(map, "lyric").unwrap_or_else(|| "a".to_string()),
            phonemes,
            pitch_points,
        })
    }

    pub fn push_json(&self, out: &mut String) {
        out.push_str("{\"id\":");
        push_json_string(out, &self.id);
        out.push_str(",\"start_tick\":");
        out.push_str(&self.start_tick.to_string());
        out.push_str(",\"duration_ticks\":");
        out.push_str(&self.duration_ticks.to_string());
        out.push_str(",\"midi_note\":");
        out.push_str(&self.midi_note.to_string());
        out.push_str(",\"lyric\":");
        push_json_string(out, &self.lyric);
        out.push_str(",\"phonemes\":[");
        for (i, p) in self.phonemes.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            push_json_string(out, p);
        }
        out.push_str("],\"pitch_points\":[");
        for (i, pt) in self.pitch_points.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            pt.push_json(out);
        }
        out.push_str("]}");
    }
}

impl VoicebankLink {
    pub fn from_json(val: &JsonValue) -> Option<Self> {
        let map = val.as_obj()?;
        let voicebank_id = obj_str(map, "voicebank_id").unwrap_or_default();
        let internal_path = obj_str(map, "internal_path").unwrap_or_default();
        if voicebank_id.is_empty() && internal_path.is_empty() {
            return None;
        }
        let display_name = obj_str(map, "display_name").unwrap_or_else(|| voicebank_id.clone());
        let source_uri_hint = obj_str(map, "source_uri_hint").unwrap_or_default();
        Some(Self {
            voicebank_id,
            display_name,
            internal_path,
            source_uri_hint,
        })
    }

    pub fn push_json(&self, out: &mut String) {
        out.push_str("{\"voicebank_id\":");
        push_json_string(out, &self.voicebank_id);
        out.push_str(",\"display_name\":");
        push_json_string(out, &self.display_name);
        out.push_str(",\"internal_path\":");
        push_json_string(out, &self.internal_path);
        out.push_str(",\"source_uri_hint\":");
        push_json_string(out, &self.source_uri_hint);
        out.push('}');
    }
}

impl VocalTrack {
    pub fn from_json_str(raw: &str) -> Result<Self, String> {
        let val = parse_json(raw)?;
        Self::from_json(&val).ok_or_else(|| "Root JSON is not a track object".to_string())
    }

    pub fn from_json(val: &JsonValue) -> Option<Self> {
        let map = val.as_obj()?;
        let mut notes: Vec<VocalNote> = map
            .get("notes")
            .and_then(|v| v.as_arr())
            .map(|arr| arr.iter().filter_map(VocalNote::from_json).collect())
            .unwrap_or_default();
        notes.sort_by_key(|n| n.start_tick);

        Some(Self {
            track_id: obj_str(map, "track_id").unwrap_or_else(|| "track".to_string()),
            name: obj_str(map, "name").unwrap_or_else(|| "Lead Vocal".to_string()),
            volume: (obj_f64(map, "volume").unwrap_or(1.0) as f32).clamp(0.0, 1.5),
            pan: (obj_f64(map, "pan").unwrap_or(0.0) as f32).clamp(-1.0, 1.0),
            mute: obj_bool(map, "mute").unwrap_or(false),
            solo: obj_bool(map, "solo").unwrap_or(false),
            voicebank_link: map.get("voicebank_link").and_then(VoicebankLink::from_json),
            notes,
        })
    }

    pub fn push_json(&self, out: &mut String) {
        out.push_str("{\"track_id\":");
        push_json_string(out, &self.track_id);
        out.push_str(",\"name\":");
        push_json_string(out, &self.name);
        out.push_str(",\"volume\":");
        out.push_str(&format!("{:.4}", self.volume));
        out.push_str(",\"pan\":");
        out.push_str(&format!("{:.4}", self.pan));
        out.push_str(",\"mute\":");
        out.push_str(if self.mute { "true" } else { "false" });
        out.push_str(",\"solo\":");
        out.push_str(if self.solo { "true" } else { "false" });
        out.push_str(",\"voicebank_link\":");
        match &self.voicebank_link {
            Some(link) => link.push_json(out),
            None => out.push_str("null"),
        }
        out.push_str(",\"notes\":[");
        for (i, n) in self.notes.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            n.push_json(out);
        }
        out.push_str("]}");
    }
}

impl VocalProject {
    pub fn from_json_str(raw: &str) -> Result<Self, String> {
        let val = parse_json(raw)?;
        let map = val
            .as_obj()
            .ok_or_else(|| "Project JSON must be an object".to_string())?;
        let ts_map = map.get("time_signature").and_then(|v| v.as_obj());
        let time_signature = if let Some(ts) = ts_map {
            TimeSignature {
                numerator: obj_f64(ts, "numerator").unwrap_or(4.0).clamp(1.0, 32.0) as u32,
                denominator: obj_f64(ts, "denominator").unwrap_or(4.0).clamp(1.0, 32.0) as u32,
            }
        } else {
            TimeSignature::default()
        };

        let tracks = map
            .get("tracks")
            .and_then(|v| v.as_arr())
            .map(|arr| arr.iter().filter_map(VocalTrack::from_json).collect())
            .unwrap_or_default();

        Ok(Self {
            schema_version: obj_f64(map, "schema_version").unwrap_or(1.0).max(1.0) as u32,
            project_name: obj_str(map, "project_name")
                .unwrap_or_else(|| "Untitled Project".to_string()),
            ppq: obj_f64(map, "ppq").unwrap_or(480.0).clamp(96.0, 1920.0) as u32,
            tempo_bpm: obj_f64(map, "tempo_bpm").unwrap_or(120.0).clamp(30.0, 300.0),
            time_signature,
            tracks,
        })
    }

    pub fn to_json_string(&self) -> String {
        let mut out = String::with_capacity(512);
        out.push_str("{\"schema_version\":");
        out.push_str(&self.schema_version.to_string());
        out.push_str(",\"project_name\":");
        push_json_string(&mut out, &self.project_name);
        out.push_str(",\"ppq\":");
        out.push_str(&self.ppq.to_string());
        out.push_str(",\"tempo_bpm\":");
        out.push_str(&format!("{:.3}", self.tempo_bpm));
        out.push_str(",\"time_signature\":{\"numerator\":");
        out.push_str(&self.time_signature.numerator.to_string());
        out.push_str(",\"denominator\":");
        out.push_str(&self.time_signature.denominator.to_string());
        out.push_str("},\"tracks\":[");
        for (i, t) in self.tracks.iter().enumerate() {
            if i > 0 {
                out.push(',');
            }
            t.push_json(&mut out);
        }
        out.push_str("]}");
        out
    }
}

fn push_json_string(out: &mut String, s: &str) {
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_vproj_json() {
        let sample = r#"{
          "schema_version": 1,
          "project_name": "Crimson Test",
          "ppq": 480,
          "tempo_bpm": 128.0,
          "time_signature": { "numerator": 3, "denominator": 4 },
          "tracks": [
            {
              "track_id": "trk-1",
              "name": "Lead Vocal",
              "volume": 0.9,
              "pan": -0.25,
              "mute": false,
              "solo": true,
              "voicebank_link": {
                "voicebank_id": "defoko",
                "display_name": "Defoko",
                "internal_path": "/data/user/0/vb/defoko",
                "source_uri_hint": ""
              },
              "notes": [
                {
                  "id": "n1",
                  "start_tick": 480,
                  "duration_ticks": 960,
                  "midi_note": 64,
                  "lyric": "か",
                  "phonemes": ["k", "a"],
                  "pitch_points": [
                    { "tick": 0, "offset_cents": -50.0, "mode": "linear" },
                    { "tick": 480, "offset_cents": 25.0, "mode": "s_curve" }
                  ]
                }
              ]
            }
          ]
        }"#;

        let parsed = VocalProject::from_json_str(sample).expect("parse vproj");
        assert_eq!(parsed.project_name, "Crimson Test");
        assert_eq!(parsed.time_signature.numerator, 3);
        assert_eq!(parsed.tracks.len(), 1);
        assert_eq!(parsed.tracks[0].notes[0].phonemes, vec!["k", "a"]);

        let serialized = parsed.to_json_string();
        let reparsed = VocalProject::from_json_str(&serialized).expect("reparse");
        assert_eq!(parsed, reparsed);
    }
}
