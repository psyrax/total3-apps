//! SHA-1 and a modular exponentiation over big-endian byte strings, with no dependencies.
//!
//! Both are here for offline data authentication only: EMV's certificates are RSA with a tiny
//! public exponent (3 or 65537) and SHA-1 is what the specification fixes. Nothing in this
//! module handles a secret: the keys it works with are the schemes' public keys and the
//! certificates the card hands out.

pub fn sha1(parts: &[&[u8]]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let total: usize = parts.iter().map(|p| p.len()).sum();

    // Feed the parts as one stream, 64 bytes at a time, then the padding.
    let mut block = [0u8; 64];
    let mut filled = 0usize;
    let push = |byte: u8, h: &mut [u32; 5], block: &mut [u8; 64], filled: &mut usize| {
        block[*filled] = byte;
        *filled += 1;
        if *filled == 64 {
            compress(h, block);
            *filled = 0;
        }
    };
    for part in parts {
        for &byte in part.iter() {
            push(byte, &mut h, &mut block, &mut filled);
        }
    }
    push(0x80, &mut h, &mut block, &mut filled);
    while filled != 56 {
        push(0x00, &mut h, &mut block, &mut filled);
    }
    for &byte in &((total as u64) * 8).to_be_bytes() {
        push(byte, &mut h, &mut block, &mut filled);
    }

    let mut out = [0u8; 20];
    for (i, word) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

fn compress(h: &mut [u32; 5], block: &[u8; 64]) {
    let mut w = [0u32; 80];
    for i in 0..16 {
        w[i] = u32::from_be_bytes([block[i * 4], block[i * 4 + 1], block[i * 4 + 2], block[i * 4 + 3]]);
    }
    for i in 16..80 {
        w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
    }
    let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
    for (i, word) in w.iter().enumerate() {
        let (f, k) = match i {
            0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
            20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
            40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
            _ => (b ^ c ^ d, 0xCA62C1D6),
        };
        let temp = a.rotate_left(5)
            .wrapping_add(f).wrapping_add(e).wrapping_add(k).wrapping_add(*word);
        e = d;
        d = c;
        c = b.rotate_left(30);
        b = a;
        a = temp;
    }
    h[0] = h[0].wrapping_add(a);
    h[1] = h[1].wrapping_add(b);
    h[2] = h[2].wrapping_add(c);
    h[3] = h[3].wrapping_add(d);
    h[4] = h[4].wrapping_add(e);
}

// --- big-endian bignum, only what RSA with a public exponent needs ------------------------

fn trim(value: &[u8]) -> &[u8] {
    let first = value.iter().position(|&b| b != 0).unwrap_or(value.len());
    &value[first..]
}

fn cmp(a: &[u8], b: &[u8]) -> core::cmp::Ordering {
    let (a, b) = (trim(a), trim(b));
    a.len().cmp(&b.len()).then_with(|| a.cmp(b))
}

/// `a -= b`, both big-endian, `a >= b`.
fn sub_in_place(a: &mut [u8], b: &[u8]) {
    let mut borrow = 0i16;
    let (mut i, mut j) = (a.len(), b.len());
    while i > 0 {
        i -= 1;
        let rhs = if j > 0 { j -= 1; b[j] as i16 } else { 0 };
        let mut diff = a[i] as i16 - rhs - borrow;
        borrow = if diff < 0 { diff += 256; 1 } else { 0 };
        a[i] = diff as u8;
    }
}

/// Schoolbook product, big-endian.
fn mul(a: &[u8], b: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; a.len() + b.len()];
    for (i, &x) in a.iter().enumerate().rev() {
        if x == 0 {
            continue;
        }
        let mut carry = 0u32;
        for (j, &y) in b.iter().enumerate().rev() {
            let at = i + j + 1;
            let sum = out[at] as u32 + x as u32 * y as u32 + carry;
            out[at] = sum as u8;
            carry = sum >> 8;
        }
        let mut at = i;
        while carry != 0 {
            let sum = out[at] as u32 + carry;
            out[at] = sum as u8;
            carry = sum >> 8;
            if at == 0 {
                break;
            }
            at -= 1;
        }
    }
    out
}

/// `value mod modulus`, by shift and subtract. Modest cost: the moduli here are at most
/// 2048 bits and a verification needs a handful of these.
fn rem(value: &[u8], modulus: &[u8]) -> Vec<u8> {
    let modulus = trim(modulus);
    let width = modulus.len();
    let mut acc = vec![0u8; width];
    for &byte in value {
        for bit in (0..8).rev() {
            // acc = acc << 1 | bit
            let mut carry = (byte >> bit) & 1;
            for slot in acc.iter_mut().rev() {
                let shifted = ((*slot as u16) << 1) | carry as u16;
                *slot = shifted as u8;
                carry = (shifted >> 8) as u8;
            }
            // A dropped carry means acc was already >= modulus before the shift; subtract
            // twice at most, which is enough because acc < modulus is the loop invariant.
            if carry != 0 || cmp(&acc, modulus) != core::cmp::Ordering::Less {
                sub_in_place(&mut acc, modulus);
            }
        }
    }
    acc
}

/// `base^exponent mod modulus`, left-padded to the modulus length.
pub fn modpow(base: &[u8], exponent: &[u8], modulus: &[u8]) -> Option<Vec<u8>> {
    let modulus = trim(modulus);
    if modulus.is_empty() || cmp(base, modulus) != core::cmp::Ordering::Less {
        return None;
    }
    let mut result = vec![0u8; modulus.len()];
    *result.last_mut()? = 1;
    let mut acc = rem(base, modulus);
    for &byte in exponent.iter().rev() {
        for bit in 0..8 {
            if byte >> bit & 1 == 1 {
                result = rem(&mul(&result, &acc), modulus);
            }
            acc = rem(&mul(&acc, &acc), modulus);
        }
    }
    let mut out = vec![0u8; modulus.len()];
    let trimmed = trim(&result);
    out[modulus.len() - trimmed.len()..].copy_from_slice(trimmed);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha1_known_vectors() {
        assert_eq!(
            sha1(&[b"abc"]),
            [0xA9, 0x99, 0x3E, 0x36, 0x47, 0x06, 0x81, 0x6A, 0xBA, 0x3E,
             0x25, 0x71, 0x78, 0x50, 0xC2, 0x6C, 0x9C, 0xD0, 0xD8, 0x9D]
        );
        // The same stream split across parts must hash the same.
        assert_eq!(sha1(&[b"abc"]), sha1(&[b"a", b"b", b"c"]));
        // A message that crosses the 64 byte block boundary and forces a second padding block.
        let long = [b'a'; 1000];
        assert_eq!(sha1(&[&long[..]]), sha1(&[&long[..500], &long[500..]]));
    }

    #[test]
    fn modpow_small() {
        // 4^13 mod 497 = 445, the textbook vector.
        assert_eq!(modpow(&[4], &[13], &[0x01, 0xF1]).unwrap(), vec![0x01, 0xBD]);
        // Exponent 3, the EMV case.
        // The result is as wide as the modulus with its leading zeros removed.
        assert_eq!(modpow(&[5], &[3], &[0, 100]).unwrap(), vec![25]);
    }

    #[test]
    fn modpow_rejects_base_over_modulus() {
        assert!(modpow(&[9], &[3], &[5]).is_none());
    }
}
