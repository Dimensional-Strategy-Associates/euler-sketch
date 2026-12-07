//! The text form of a sketch: its bytes in standard Base64 (RFC 4648 section 4, the alphabet
//! with `+` and `/`), with `=` padding, on one line.
//!
//! Base64 is small enough to write here, which keeps the crate free of dependencies.

use crate::error::{malformed, Error, MalformedReason};

const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub(crate) fn encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let group = (b0 << 16) | (b1 << 8) | b2;
        out.push(ALPHABET[(group >> 18) as usize] as char);
        out.push(ALPHABET[((group >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 {
            ALPHABET[((group >> 6) & 63) as usize] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            ALPHABET[(group & 63) as usize] as char
        } else {
            '='
        });
    }
    out
}

/// The 6-bit value of an alphabet character.
fn value_of(ch: u8) -> Result<u32, Error> {
    match ch {
        b'A'..=b'Z' => Ok((ch - b'A') as u32),
        b'a'..=b'z' => Ok((ch - b'a') as u32 + 26),
        b'0'..=b'9' => Ok((ch - b'0') as u32 + 52),
        b'+' => Ok(62),
        b'/' => Ok(63),
        _ => Err(malformed(MalformedReason::Text)),
    }
}

/// Removes spaces and line breaks, then requires exactly the Base64 text a writer produces for
/// some bytes: only alphabet characters, a length that is a multiple of 4, padding present and
/// only at the end, and unused bits clear.
pub(crate) fn decode(text: &str) -> Result<Vec<u8>, Error> {
    let compact: Vec<u8> = text
        .bytes()
        .filter(|&b| b != b' ' && b != b'\n' && b != b'\r')
        .collect();
    if compact.len() % 4 != 0 {
        return Err(malformed(MalformedReason::Text));
    }
    let groups = compact.len() / 4;
    let mut out = Vec::with_capacity(groups * 3);
    for (g, quad) in compact.chunks_exact(4).enumerate() {
        // Only the last group may be padded, with one or two `=` at its end.
        let padding = if g + 1 == groups {
            match (quad[2], quad[3]) {
                (b'=', b'=') => 2,
                (_, b'=') => 1,
                _ => 0,
            }
        } else {
            0
        };
        let mut group: u32 = 0;
        for &ch in &quad[..4 - padding] {
            group = (group << 6) | value_of(ch)?;
        }
        match padding {
            0 => {
                out.push((group >> 16) as u8);
                out.push((group >> 8) as u8);
                out.push(group as u8);
            }
            1 => {
                // Three characters carry 18 bits for two bytes; the last 2 bits must be clear.
                if group & 0x3 != 0 {
                    return Err(malformed(MalformedReason::Text));
                }
                out.push((group >> 10) as u8);
                out.push((group >> 2) as u8);
            }
            _ => {
                // Two characters carry 12 bits for one byte; the last 4 bits must be clear.
                if group & 0xF != 0 {
                    return Err(malformed(MalformedReason::Text));
                }
                out.push((group >> 4) as u8);
            }
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::{decode, encode};

    #[test]
    fn rfc_4648_vectors() {
        let vectors = [
            ("", ""),
            ("f", "Zg=="),
            ("fo", "Zm8="),
            ("foo", "Zm9v"),
            ("foob", "Zm9vYg=="),
            ("fooba", "Zm9vYmE="),
            ("foobar", "Zm9vYmFy"),
        ];
        for (plain, base64) in vectors {
            assert_eq!(encode(plain.as_bytes()), base64);
            assert_eq!(decode(base64).unwrap(), plain.as_bytes());
        }
    }

    #[test]
    fn every_byte_round_trips() {
        let bytes: Vec<u8> = (0..=255).collect();
        for end in 0..bytes.len() {
            assert_eq!(decode(&encode(&bytes[..end])).unwrap(), &bytes[..end]);
        }
    }

    #[test]
    fn rejects_what_a_writer_never_produces() {
        for bad in [
            "Zg", "Zg=", "Zg===", "Zh==", "Zm9=", "Z=9v", "Zg==Zm9v", "====", "Zm9v\t", "Zm-_",
        ] {
            assert!(decode(bad).is_err(), "{bad:?} should be rejected");
        }
    }
}
