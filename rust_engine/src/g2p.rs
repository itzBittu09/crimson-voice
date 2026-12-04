use crate::score::VocalNote;

pub trait G2pMapper: Send + Sync {
    fn map_lyric(&self, lyric: &str) -> Vec<String>;
}

pub struct DefaultVocalG2pMapper;

impl DefaultVocalG2pMapper {
    fn kana_to_romaji(ch: char) -> Option<&'static str> {
        Some(match ch {
            'あ' | 'ア' => "a",
            'い' | 'イ' => "i",
            'う' | 'ウ' => "u",
            'え' | 'エ' => "e",
            'お' | 'オ' => "o",
            'か' | 'カ' => "ka",
            'き' | 'キ' => "ki",
            'く' | 'ク' => "ku",
            'け' | 'ケ' => "ke",
            'こ' | 'コ' => "ko",
            'さ' | 'サ' => "sa",
            'し' | 'シ' => "shi",
            'す' | 'ス' => "su",
            'せ' | 'セ' => "se",
            'そ' | 'ソ' => "so",
            'た' | 'タ' => "ta",
            'ち' | 'チ' => "chi",
            'つ' | 'ツ' => "tsu",
            'て' | 'テ' => "te",
            'と' | 'ト' => "to",
            'な' | 'ナ' => "na",
            'に' | 'ニ' => "ni",
            'ぬ' | 'ヌ' => "nu",
            'ね' | 'ネ' => "ne",
            'の' | 'ノ' => "no",
            'は' | 'ハ' => "ha",
            'ひ' | 'ヒ' => "hi",
            'ふ' | 'フ' => "fu",
            'へ' | 'ヘ' => "he",
            'ほ' | 'ホ' => "ho",
            'ま' | 'マ' => "ma",
            'み' | 'ミ' => "mi",
            'む' | 'ム' => "mu",
            'め' | 'メ' => "me",
            'も' | 'モ' => "mo",
            'や' | 'ヤ' => "ya",
            'ゆ' | 'ユ' => "yu",
            'よ' | 'ヨ' => "yo",
            'ら' | 'ラ' => "ra",
            'り' | 'リ' => "ri",
            'る' | 'ル' => "ru",
            'れ' | 'レ' => "re",
            'ろ' | 'ロ' => "ro",
            'わ' | 'ワ' => "wa",
            'を' | 'ヲ' => "o",
            'ん' | 'ン' => "n",
            'が' | 'ガ' => "ga",
            'ぎ' | 'ギ' => "gi",
            'ぐ' | 'グ' => "gu",
            'げ' | 'ゲ' => "ge",
            'ご' | 'ゴ' => "go",
            'ざ' | 'ザ' => "za",
            'じ' | 'ジ' => "ji",
            'ず' | 'ズ' => "zu",
            'ぜ' | 'ゼ' => "ze",
            'ぞ' | 'ゾ' => "zo",
            'だ' | 'ダ' => "da",
            'ぢ' | 'ヂ' => "ji",
            'づ' | 'ヅ' => "zu",
            'で' | 'デ' => "de",
            'ど' | 'ド' => "do",
            'ば' | 'バ' => "ba",
            'び' | 'ビ' => "bi",
            'ぶ' | 'ブ' => "bu",
            'べ' | 'ベ' => "be",
            'ぼ' | 'ボ' => "bo",
            'ぱ' | 'パ' => "pa",
            'ぴ' | 'ピ' => "pi",
            'ぷ' | 'プ' => "pu",
            'ぺ' | 'ペ' => "pe",
            'ぽ' | 'ポ' => "po",
            _ => return None,
        })
    }
}

impl G2pMapper for DefaultVocalG2pMapper {
    fn map_lyric(&self, lyric: &str) -> Vec<String> {
        let trimmed = lyric.trim();
        if trimmed.is_empty() {
            return vec!["a".to_string()];
        }
        if trimmed == "-" || trimmed == "ー" || trimmed == "R" {
            return vec!["-".to_string()];
        }

        let mut romaji = String::with_capacity(trimmed.len() * 2);
        for ch in trimmed.chars() {
            if let Some(mapped) = Self::kana_to_romaji(ch) {
                romaji.push_str(mapped);
            } else if ch.is_ascii_alphabetic() {
                romaji.push(ch.to_ascii_lowercase());
            }
        }

        if romaji.is_empty() {
            return vec!["a".to_string()];
        }

        const DIGRAPHS: [&str; 13] = [
            "sh", "ch", "ts", "th", "ng", "ky", "ny", "hy", "my", "ry", "gy", "by", "py",
        ];

        let mut tokens = Vec::new();
        let bytes = romaji.as_bytes();
        let mut idx = 0;
        while idx < bytes.len() {
            let rest = &romaji[idx..];
            if let Some(dg) = DIGRAPHS.iter().find(|&&d| rest.starts_with(d)) {
                tokens.push((*dg).to_string());
                idx += dg.len();
                continue;
            }
            let ch = bytes[idx] as char;
            tokens.push(ch.to_string());
            idx += 1;
        }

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
    fn maps_kana_and_falls_back_safely() {
        let reg = G2pRegistry::default();
        assert_eq!(reg.map_lyric("か"), vec!["k", "a"]);
        assert_eq!(reg.map_lyric("shi"), vec!["sh", "i"]);
        assert_eq!(reg.map_lyric("   "), vec!["a"]);
        assert_eq!(reg.map_lyric("???"), vec!["a"]);
    }
}
