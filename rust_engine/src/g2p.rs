use crate::score::VocalNote;

pub trait G2pMapper: Send + Sync {
    fn map_lyric(&self, lyric: &str) -> Vec<String>;
}

pub struct DefaultVocalG2pMapper;

impl DefaultVocalG2pMapper {
    fn is_small_ya_yu_yo(ch: char) -> Option<&'static str> {
        match ch {
            'ゃ' | 'ャ' => Some("ya"),
            'ゅ' | 'ュ' => Some("yu"),
            'ょ' | 'ョ' => Some("yo"),
            _ => None,
        }
    }

    fn is_sokuon(ch: char) -> bool {
        matches!(ch, 'っ' | 'ッ')
    }

    fn is_vowel_char(ch: char) -> bool {
        matches!(ch, 'a' | 'e' | 'i' | 'o' | 'u' | 'y')
    }

    fn kana_base(ch: char) -> Option<(&'static str, &'static str)> {
        Some(match ch {
            'あ' | 'ア' => ("", "a"),
            'い' | 'イ' => ("", "i"),
            'う' | 'ウ' => ("", "u"),
            'え' | 'エ' => ("", "e"),
            'お' | 'オ' => ("", "o"),

            'か' | 'カ' => ("k", "a"),
            'き' | 'キ' => ("k", "i"),
            'く' | 'ク' => ("k", "u"),
            'け' | 'ケ' => ("k", "e"),
            'こ' | 'コ' => ("k", "o"),

            'さ' | 'サ' => ("s", "a"),
            'し' | 'シ' => ("sh", "i"),
            'す' | 'ス' => ("s", "u"),
            'せ' | 'セ' => ("s", "e"),
            'そ' | 'ソ' => ("s", "o"),

            'た' | 'タ' => ("t", "a"),
            'ち' | 'チ' => ("ch", "i"),
            'つ' | 'ツ' => ("ts", "u"),
            'て' | 'テ' => ("t", "e"),
            'と' | 'ト' => ("t", "o"),

            'な' | 'ナ' => ("n", "a"),
            'に' | 'ニ' => ("n", "i"),
            'ぬ' | 'ヌ' => ("n", "u"),
            'ね' | 'ネ' => ("n", "e"),
            'の' | 'ノ' => ("n", "o"),

            'は' | 'ハ' => ("h", "a"),
            'ひ' | 'ヒ' => ("h", "i"),
            'ふ' | 'フ' => ("f", "u"),
            'へ' | 'ヘ' => ("h", "e"),
            'ほ' | 'ホ' => ("h", "o"),

            'ま' | 'マ' => ("m", "a"),
            'み' | 'ミ' => ("m", "i"),
            'む' | 'ム' => ("m", "u"),
            'め' | 'メ' => ("m", "e"),
            'も' | 'モ' => ("m", "o"),

            'や' | 'ヤ' => ("y", "a"),
            'ゆ' | 'ユ' => ("y", "u"),
            'よ' | 'ヨ' => ("y", "o"),

            'ら' | 'ラ' => ("r", "a"),
            'り' | 'リ' => ("r", "i"),
            'る' | 'ル' => ("r", "u"),
            'れ' | 'レ' => ("r", "e"),
            'ろ' | 'ロ' => ("r", "o"),

            'わ' | 'ワ' => ("w", "a"),
            'を' | 'ヲ' => ("", "o"),
            'ん' | 'ン' => ("", "n"),

            'が' | 'ガ' => ("g", "a"),
            'ぎ' | 'ギ' => ("g", "i"),
            'ぐ' | 'グ' => ("g", "u"),
            'げ' | 'ゲ' => ("g", "e"),
            'ご' | 'ゴ' => ("g", "o"),

            'ざ' | 'ザ' => ("z", "a"),
            'じ' | 'ジ' => ("j", "i"),
            'ず' | 'ズ' => ("z", "u"),
            'ぜ' | 'ゼ' => ("z", "e"),
            'ぞ' | 'ゾ' => ("z", "o"),

            'だ' | 'ダ' => ("d", "a"),
            'ぢ' | 'ヂ' => ("j", "i"),
            'づ' | 'ヅ' => ("z", "u"),
            'で' | 'デ' => ("d", "e"),
            'ど' | 'ド' => ("d", "o"),

            'ば' | 'バ' => ("b", "a"),
            'び' | 'ビ' => ("b", "i"),
            'ぶ' | 'ブ' => ("b", "u"),
            'べ' | 'ベ' => ("b", "e"),
            'ぼ' | 'ボ' => ("b", "o"),

            'ぱ' | 'パ' => ("p", "a"),
            'ぴ' | 'ピ' => ("p", "i"),
            'ぷ' | 'プ' => ("p", "u"),
            'ぺ' | 'ペ' => ("p", "e"),
            'ぽ' | 'ポ' => ("p", "o"),

            _ => return None,
        })
    }

    fn map_kana_stream(text: &str) -> Vec<String> {
        let chars: Vec<char> = text.chars().collect();
        let mut out = Vec::new();
        let mut i = 0;
        let mut geminate_next = false;
        let mut last_vowel: Option<&str> = None;

        while i < chars.len() {
            let ch = chars[i];

            if Self::is_sokuon(ch) {
                geminate_next = true;
                i += 1;
                continue;
            }

            if ch == 'ー' {
                if let Some(v) = last_vowel {
                    out.push(v.to_string());
                }
                i += 1;
                continue;
            }

            if let Some((cons, vowel)) = Self::kana_base(ch) {
                let mut token = String::new();

                if i + 1 < chars.len() {
                    if let Some(y_glide) = Self::is_small_ya_yu_yo(chars[i + 1]) {
                        let y_vowel = &y_glide[1..];
                        let stem = match cons {
                            "" => "y".to_string(),
                            "sh" => "sh".to_string(),
                            "ch" => "ch".to_string(),
                            "j" => "j".to_string(),
                            other => format!("{other}y"),
                        };
                        if geminate_next && !stem.is_empty() {
                            if let Some(first_c) = stem.chars().next() {
                                token.push(first_c);
                            }
                            geminate_next = false;
                        }
                        token.push_str(&stem);
                        token.push_str(y_vowel);
                        last_vowel = Some(y_vowel);
                        out.push(token);
                        i += 2;
                        continue;
                    }
                }

                if geminate_next && !cons.is_empty() {
                    if let Some(first_c) = cons.chars().next() {
                        token.push(first_c);
                    }
                    geminate_next = false;
                }
                token.push_str(cons);
                token.push_str(vowel);
                if vowel != "n" {
                    last_vowel = Some(vowel);
                }
                out.push(token);
                i += 1;
                continue;
            }

            i += 1;
        }

        out
    }

    const CMUDICT_TSV: &'static [u8] = include_bytes!("../data/cmudict.tsv");

    /// Looks up a lowercase word in the embedded CMU Pronouncing Dictionary using
    /// zero-allocation binary search over the sorted TSV data.
    fn cmudict_lookup(word: &str) -> Option<Vec<String>> {
        let target = word.as_bytes();
        if target.is_empty() {
            return None;
        }

        let data = Self::CMUDICT_TSV;
        let mut lo = 0usize;
        let mut hi = data.len();

        while lo < hi {
            let mid = lo + (hi - lo) / 2;

            let mut line_start = mid;
            while line_start > lo && data[line_start - 1] != b'\n' {
                line_start -= 1;
            }

            let mut line_end = mid;
            while line_end < hi && data[line_end] != b'\n' {
                line_end += 1;
            }

            let line = &data[line_start..line_end];
            if let Some(tab_pos) = line.iter().position(|&b| b == b'\t') {
                let entry_word = &line[..tab_pos];
                match entry_word.cmp(target) {
                    std::cmp::Ordering::Equal => {
                        let phones = std::str::from_utf8(&line[tab_pos + 1..]).ok()?;
                        return Some(
                            phones
                                .split_ascii_whitespace()
                                .map(str::to_string)
                                .collect(),
                        );
                    }
                    std::cmp::Ordering::Less => {
                        lo = (line_end + 1).min(hi);
                    }
                    std::cmp::Ordering::Greater => {
                        hi = line_start;
                    }
                }
            } else {
                break;
            }
        }

        None
    }

    fn english_vowel_token(cluster: &str, at_end: bool) -> &'static str {
        match cluster {
            "ee" | "ea" | "ie" => "iy",
            "oo" => "uw",
            "ou" | "ow" => if at_end { "ow" } else { "aw" },
            "oi" | "oy" => "oy",
            "ai" | "ay" => "ay",
            "ar" => "aa",
            "er" | "ir" | "ur" | "or" => "er",
            "a" => if at_end { "ey" } else { "ae" },
            "e" => if at_end { "iy" } else { "eh" },
            "i" => if at_end { "ay" } else { "ih" },
            "o" => if at_end { "ow" } else { "aa" },
            "u" => if at_end { "uw" } else { "ah" },
            "y" => "iy",
            _ => "ah",
        }
    }

    fn english_onset_token(cluster: &str) -> Vec<String> {
        match cluster {
            "th" => vec!["th".to_string()],
            "sh" => vec!["sh".to_string()],
            "ch" => vec!["ch".to_string()],
            "ph" => vec!["f".to_string()],
            "wh" => vec!["w".to_string()],
            "qu" => vec!["k".to_string(), "w".to_string()],
            _ => cluster.chars().map(|c| c.to_string()).collect(),
        }
    }

    fn english_coda_token(cluster: &str) -> Vec<String> {
        match cluster {
            "ng" => vec!["ng".to_string()],
            "nk" => vec!["ng".to_string(), "k".to_string()],
            "ck" => vec!["k".to_string()],
            "th" => vec!["th".to_string()],
            "sh" => vec!["sh".to_string()],
            "ch" => vec!["ch".to_string()],
            _ => cluster.chars().map(|c| c.to_string()).collect(),
        }
    }

    fn map_single_english_word(raw_word: &str) -> Vec<String> {
        let word: String = raw_word
            .chars()
            .filter(|c| c.is_ascii_alphabetic() || *c == '\'')
            .map(|c| c.to_ascii_lowercase())
            .collect();

        if word.is_empty() {
            return Vec::new();
        }

        if let Some(dict_ph) = Self::cmudict_lookup(&word) {
            return dict_ph;
        }

        // Handle simple "-ing" suffix cleanly
        if word.len() > 4 && word.ends_with("ing") {
            let mut stem_tokens = Self::map_single_english_word(&word[..word.len() - 3]);
            stem_tokens.push("ih".to_string());
            stem_tokens.push("ng".to_string());
            return stem_tokens;
        }

        let chars: Vec<char> = word.chars().collect();
        let mut out = Vec::new();
        let mut i = 0;

        // Leading onset consonants
        let onset_start = i;
        while i < chars.len() && !Self::is_vowel_char(chars[i]) {
            i += 1;
        }
        if i > onset_start {
            let onset: String = chars[onset_start..i].iter().collect();
            out.extend(Self::english_onset_token(&onset));
        }

        // Vowel nuclei + medial/trailing coda consonants
        while i < chars.len() {
            let v_start = i;
            while i < chars.len() && Self::is_vowel_char(chars[i]) {
                i += 1;
            }
            if i > v_start {
                let v_cluster: String = chars[v_start..i].iter().collect();
                let c_start = i;
                while i < chars.len() && !Self::is_vowel_char(chars[i]) {
                    i += 1;
                }
                let at_end = i == chars.len() && c_start == i;
                out.push(Self::english_vowel_token(&v_cluster, at_end).to_string());

                if i > c_start {
                    let c_cluster: String = chars[c_start..i].iter().collect();
                    out.extend(Self::english_coda_token(&c_cluster));
                }
            } else {
                i += 1;
            }
        }

        out
    }

    fn map_latin_or_phonemes(text: &str) -> Vec<String> {
        // Explicit phoneme / Arpasing tokens separated by spaces, slashes, or commas
        if text.contains(char::is_whitespace) || text.contains('/') || text.contains(',') {
            let parts: Vec<String> = text
                .split(|c: char| c.is_whitespace() || c == '/' || c == ',')
                .map(|s| s.trim().to_ascii_lowercase())
                .filter(|s| !s.is_empty())
                .collect();

            if !parts.is_empty() {
                let mut out = Vec::new();
                for p in parts {
                    if Self::cmudict_lookup(&p).is_some()
                        && p.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
                        && p.len() > 2
                    {
                        out.extend(Self::map_single_english_word(&p));
                    } else {
                        out.push(p);
                    }
                }
                if !out.is_empty() {
                    return out;
                }
            }
        }

        Self::map_single_english_word(text)
    }
}

impl G2pMapper for DefaultVocalG2pMapper {
    fn map_lyric(&self, lyric: &str) -> Vec<String> {
        let trimmed = lyric.trim();
        if trimmed.is_empty() {
            return vec!["a".to_string()];
        }
        if trimmed == "-" || trimmed == "ー" || trimmed.eq_ignore_ascii_case("R") {
            return vec!["-".to_string()];
        }

        let has_kana = trimmed
            .chars()
            .any(|c| Self::kana_base(c).is_some() || Self::is_sokuon(c));
        let tokens = if has_kana {
            Self::map_kana_stream(trimmed)
        } else {
            Self::map_latin_or_phonemes(trimmed)
        };

        if tokens.is_empty() {
            vec!["a".to_string()]
        } else {
            tokens
        }
    }
}

pub struct G2pRegistry {
    mapper: Box<dyn G2pMapper>,
}

impl Default for G2pRegistry {
    fn default() -> Self {
        Self {
            mapper: Box::new(DefaultVocalG2pMapper),
        }
    }
}

impl G2pRegistry {
    pub fn set_mapper(&mut self, mapper: Box<dyn G2pMapper>) {
        self.mapper = mapper;
    }

    pub fn map_lyric(&self, lyric: &str) -> Vec<String> {
        let mapped = self.mapper.map_lyric(lyric);
        if mapped.is_empty() {
            vec!["a".to_string()]
        } else {
            mapped
        }
    }

    /// Resolves phonemes for a note, caching them on `note.phonemes` if empty.
    /// Clear `note.phonemes` whenever `note.lyric` is modified.
    pub fn resolve_note_phonemes(&self, note: &mut VocalNote) -> Vec<String> {
        if note.phonemes.is_empty() {
            note.phonemes = self.map_lyric(&note.lyric);
        }
        note.phonemes.clone()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn supports_kana_and_english() {
        let reg = G2pRegistry::default();
        assert_eq!(reg.map_lyric("か"), vec!["ka"]);
        assert_eq!(reg.map_lyric("しゃ"), vec!["sha"]);
        assert_eq!(reg.map_lyric("the"), vec!["dh", "ah"]);
        assert_eq!(reg.map_lyric("dh ax"), vec!["dh", "ax"]);
        assert_eq!(reg.map_lyric("sing"), vec!["s", "ih", "ng"]);
        assert_eq!(reg.map_lyric("   "), vec!["a"]);
    }

    #[test]
    fn supports_cmudict_words_and_oov_fallback() {
        let reg = G2pRegistry::default();
        assert_eq!(reg.map_lyric("Crimson"), vec!["k", "r", "ih", "m", "z", "ah", "n"]);
        assert_eq!(reg.map_lyric("voice"), vec!["v", "oy", "s"]);
        assert_eq!(reg.map_lyric("hello world"), vec!["hh", "ah", "l", "ow", "w", "er", "l", "d"]);
        assert_eq!(reg.map_lyric("don't"), vec!["d", "ow", "n", "t"]);
        // Boundary entries in cmudict.tsv
        assert_eq!(reg.map_lyric("'bout"), vec!["b", "aw", "t"]);
        // Unknown OOV word falls back to heuristic rules
        assert_eq!(reg.map_lyric("blargle"), vec!["b", "l", "ae", "r", "g", "l", "iy"]);
    }
}
