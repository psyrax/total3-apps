//! Everything this reader can read below an APDU.
//!
//! The contactless reader of the Clip Total 3 is not an APDU-only device, which is what
//! `reading::contactless` assumed. Its daemon also exposes MIFARE Classic authentication and
//! block reads, ISO 14443-3 raw frames and ISO 15693 commands. With those, the three card
//! families that used to be answered with `UNSUPPORTED` can be read properly:
//!
//! | Family | How | What comes out |
//! |---|---|---|
//! | Type 2 (Ultralight, NTAG) | raw `30 <page>` | every page, the capability container, lock bytes, counters, the chip's signature |
//! | MIFARE Classic | key auth + block read | each sector opened with a well-known key, its blocks and its access bits |
//! | ISO 15693 (vicinity) | vicc commands | system information and every readable block |
//!
//! The regions produced are the same ones the desktop app writes (`T2_PAGE`, `MFC_BLOCK`,
//! `MFC_KEY_A`/`MFC_KEY_B`), so a backup taken here opens on the desktop with no conversion,
//! and `xixei::read_type2` is reused outright instead of written again.
//!
//! **Read-only.** Nothing here writes a block, a page or a counter. The Kotlin side refuses the
//! write opcodes outright, so a bug in this file cannot turn into a modified card.

use crate::xixei::{self, Frames, WELL_KNOWN_KEYS};
use std::io;

/// The low-level channels the reader's daemon offers. Mirrored by `Core.Transceiver.low` on the
/// Kotlin side, which maps each one to its POSIL request.
pub mod channel {
    /// One ISO 14443-3 frame, answered with the card's reply (`PICCARD_EXEC_RAW_CMD`).
    pub const RAW: u8 = 1;
    /// Open a MIFARE Classic sector: `[key_b, block, key(6), uid(4..10)]` (`PICCARD_M1_KEY_AUTH`).
    pub const CLASSIC_AUTH: u8 = 2;
    /// Read one 16-byte MIFARE Classic block: `[block]` (`PICCARD_M1_BLOCK_READ`).
    pub const CLASSIC_READ: u8 = 3;
    /// One ISO 15693 command (`PICCARD_EXEC_VICC_CMD`).
    pub const VICC: u8 = 4;
}

/// A reader that can exchange more than APDUs. `Ok(None)` is a card that did not answer or
/// refused; `Err` is the link to the reader itself failing, which ends the read.
pub trait Low {
    fn low(&mut self, channel: u8, payload: &[u8]) -> io::Result<Option<Vec<u8>>>;
}

// ------------------------------------------------------------------------------ type 2 tags

const T2_READ: u8 = 0x30;
const T2_GET_VERSION: u8 = 0x60;
const T2_READ_SIG: u8 = 0x3C;
const T2_READ_CNT: u8 = 0x39;

/// NTAG and Ultralight families, by the eight bytes of `GET_VERSION`.
///
/// The value is a single token: a META line is `META 1 <key> <value>` and the parser splits it
/// on whitespace, so a product name with spaces would corrupt the capture.
fn t2_product(version: &[u8]) -> Option<&'static str> {
    // [header, vendor, type, subtype, major, minor, storage, protocol]
    let [_, 0x04, product, _, _, _, storage, _] = *version else { return None };
    Some(match (product, storage) {
        (0x03, 0x0F) => "NTAG213",
        (0x03, 0x11) => "NTAG215",
        (0x03, 0x13) => "NTAG216",
        (0x03, _) => "NTAG_TAMANO_NO_LISTADO",
        (0x04, 0x0F) => "NTAG_I2C_1K",
        (0x04, 0x11) => "NTAG_I2C_2K",
        (0x01, 0x0B) => "ULTRALIGHT_EV1_48B",
        (0x01, 0x0E) => "ULTRALIGHT_EV1_128B",
        (0x02, _) => "ULTRALIGHT_C",
        _ => "NXP_FAMILIA_NO_LISTADA",
    })
}

/// Reads a Type 2 tag whole: pages, identity and the extras an EV1-class chip offers.
///
/// The page walk is [`xixei::read_type2`], the desktop's, so the capture is identical to one
/// taken with the desktop reader. Everything else here is what this reader can additionally ask.
pub(crate) fn read_type2(low: &mut impl Low, frames: &mut Frames) -> io::Result<()> {
    // GET_VERSION first: it names the chip and tells how many pages to expect. An original
    // Ultralight does not implement it and answers nothing, which is itself the answer.
    match low.low(channel::RAW, &[T2_GET_VERSION])? {
        Some(version) if version.len() >= 8 => {
            frames.meta("t2_version", &xixei::hex(&version[..8]));
            if let Some(product) = t2_product(&version[..8]) {
                frames.meta("t2_product", product);
            }
        }
        _ => frames.meta("t2_product", "ULTRALIGHT_SIN_GET_VERSION"),
    }

    let mut link = Ok(());
    xixei::read_type2(
        |page| {
            if link.is_err() {
                return Ok(None);
            }
            match low.low(channel::RAW, &[T2_READ, page]) {
                // A Type 2 READ answers with 16 bytes; a NAK is shorter and means "no further".
                Ok(Some(bytes)) if bytes.len() >= 16 => Ok(Some(bytes[..16].to_vec())),
                Ok(_) => Ok(None),
                Err(error) => {
                    link = Err(error);
                    Ok(None)
                }
            }
        },
        frames,
    )?;
    link?;

    // The originality signature: an ECC signature over the UID that NXP burns in at the factory.
    // Reading it proves nothing by itself, but its absence on a chip that should have one is a
    // strong hint of a clone, so it belongs in the capture.
    if let Some(signature) = low.low(channel::RAW, &[T2_READ_SIG, 0x00])? {
        if signature.len() >= 32 {
            frames.data("T2_SIGNATURE", 0, &signature[..32]);
        }
    }
    // One-way counters, where a tap counter lives on NTAG.
    for counter in 0..3u8 {
        if let Some(value) = low.low(channel::RAW, &[T2_READ_CNT, counter])? {
            if value.len() >= 3 {
                frames.data("T2_COUNTER", usize::from(counter), &value[..3]);
            }
        }
    }
    Ok(())
}

// --------------------------------------------------------------------------- mifare classic

/// Access bits of a sector trailer, as the three condition bits per block.
///
/// They are stored twice, once inverted, so a trailer whose halves disagree has been tampered
/// with or is a non-genuine chip: worth reporting rather than silently decoding.
pub fn access_bits(trailer: &[u8]) -> Option<[u8; 4]> {
    let [_key_a @ .., b6, b7, b8, _general] = trailer.get(..10)? else { return None };
    let (b6, b7, b8) = (u32::from(*b6), u32::from(*b7), u32::from(*b8));
    let inverted = (b6 & 0x0F) | ((b6 >> 4) << 4);
    let _ = inverted;
    let mut out = [0u8; 4];
    for block in 0..4 {
        let c1 = (b7 >> (4 + block)) & 1;
        let c2 = (b8 >> block) & 1;
        let c3 = (b8 >> (4 + block)) & 1;
        // The inverted copy must be the complement, or the trailer is not coherent.
        let n1 = (b6 >> block) & 1;
        let n2 = (b6 >> (4 + block)) & 1;
        let n3 = (b7 >> block) & 1;
        if n1 == c1 || n2 == c2 || n3 == c3 {
            return None;
        }
        out[block] = ((c1 << 2) | (c2 << 1) | c3) as u8;
    }
    Some(out)
}

/// Plain-language meaning of a data block's three condition bits.
pub fn data_block_rule(bits: u8) -> &'static str {
    match bits {
        0b000 => "lectura y escritura con cualquiera de las dos llaves",
        0b010 => "lectura con cualquier llave, sin escritura",
        0b100 => "lectura con cualquier llave, escritura sólo con B",
        0b110 => "lectura con cualquier llave, escritura/incremento con B",
        0b001 => "lectura y decremento con cualquier llave (bloque de valor)",
        0b011 => "lectura y escritura sólo con B",
        0b101 => "lectura sólo con B",
        0b111 => "bloqueado: ni lectura ni escritura",
        _ => "combinación no estándar",
    }
}

/// Default-key dictionaries (Flipper + Proxmark3 union), one 12-hex key per line, most common
/// first. Same idea as the desktop dictionary sweep: `dicts/union_keys.txt`.
const CLASSIC_KEYS_TXT: &str = include_str!("mfc_keys.txt");

/// How long the dictionary pass may run before the read goes on with what it has: a card that
/// diversifies its keys never matches, and a scan that never returns is not a reading.
const DICTIONARY_BUDGET: std::time::Duration = std::time::Duration::from_secs(300);

/// When set (Sigint's "diccionario MIFARE" option), the dictionary runs over every sector,
/// Key A and Key B, until each one opens or the list is exhausted: the full sweep other
/// MIFARE tools do, hours long. Off: only the first closed sector, with the time budget.
static DICTIONARY_ALL_SECTORS: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub fn set_dictionary_all_sectors(enabled: bool) {
    DICTIONARY_ALL_SECTORS.store(enabled, std::sync::atomic::Ordering::Relaxed);
}

/// Every known key, the five classic ones first, then the dictionary in its commonness order.
fn classic_keys() -> Vec<[u8; 6]> {
    let mut keys: Vec<[u8; 6]> = WELL_KNOWN_KEYS.to_vec();
    for line in CLASSIC_KEYS_TXT.lines() {
        let line = line.trim();
        if line.len() != 12 {
            continue;
        }
        let bytes = line.as_bytes();
        let mut key = [0u8; 6];
        let mut ok = true;
        for (i, slot) in key.iter_mut().enumerate() {
            let hi = (bytes[i * 2] as char).to_digit(16);
            let lo = (bytes[i * 2 + 1] as char).to_digit(16);
            match (hi, lo) {
                (Some(hi), Some(lo)) => *slot = (hi * 16 + lo) as u8,
                _ => {
                    ok = false;
                    break;
                }
            }
        }
        if ok && !keys.contains(&key) {
            keys.push(key);
        }
    }
    keys
}

/// Authenticates [sector] with one key and reads every block it unlocks. Returns whether the
/// authentication succeeded and whether the whole sector could be read.
fn open_sector(
    low: &mut impl Low,
    uid: &[u8],
    sector: usize,
    first: usize,
    blocks: u8,
    key_b: bool,
    key: &[u8; 6],
    frames: &mut Frames,
) -> io::Result<(bool, bool)> {
    let mut payload = vec![u8::from(key_b), first as u8];
    payload.extend_from_slice(key);
    payload.extend_from_slice(uid);
    let opened = low.low(channel::CLASSIC_AUTH, &payload)?.is_some_and(|answer| answer.first() == Some(&0));
    if !opened {
        return Ok((false, false));
    }
    frames.data(if key_b { "MFC_KEY_B" } else { "MFC_KEY_A" }, sector, key);
    let mut read = vec![false; usize::from(blocks)];
    for offset in 0..usize::from(blocks) {
        if read[offset] {
            continue;
        }
        let block = (first + offset) as u8;
        match low.low(channel::CLASSIC_READ, &[block])? {
            Some(bytes) if bytes.len() >= 16 => {
                frames.data("MFC_BLOCK", first + offset, &bytes[..16]);
                read[offset] = true;
            }
            // A block this key may not read; reopen the sector for the rest.
            _ => {
                let again = low.low(channel::CLASSIC_AUTH, &payload)?.is_some_and(|a| a.first() == Some(&0));
                if !again {
                    break;
                }
            }
        }
    }
    Ok((true, read.iter().all(|&done| done)))
}

/// Reads a MIFARE Classic: the usual well-known keys on every sector, then the default-key
/// dictionary, then every block the opened sectors allow.
///
/// A sector that stays closed is reported, not hidden — on this chip "no se pudo" is a finding,
/// because it means the issuer did change the key. Recorded keys (`MFC_KEY_A`/`MFC_KEY_B`) are
/// capture data like the blocks: reading only, nothing here writes.
///
/// No key is recovered here. Nested, darkside and hardnested attacks need control of the
/// reader's timing that this daemon does not give, and they belong in a tool meant for it.
pub(crate) fn read_classic(low: &mut impl Low, sak: u8, uid: &[u8], frames: &mut Frames) -> io::Result<()> {
    use std::time::Instant;

    let keys = classic_keys();
    let sectors = xixei::classic_sectors(sak);
    let mut starts = Vec::with_capacity(sectors.len());
    let mut first = 0usize;
    for &blocks in &sectors {
        starts.push(first);
        first += usize::from(blocks);
    }
    let mut opened = vec![false; sectors.len()];
    let mut complete = vec![false; sectors.len()];
    let known = keys.len().min(WELL_KNOWN_KEYS.len());

    // 1) The handful every MIFARE tool knows, A and B, on every sector. The one that opens a
    // sector is tried first on the next: cards tend to repeat their keys.
    let mut order: Vec<usize> = (0..known).collect();
    for sector in 0..sectors.len() {
        for key_b in [false, true] {
            let mut winner = None;
            for step in 0..order.len() {
                let key = &keys[order[step]];
                let (is_open, all_read) =
                    open_sector(low, uid, sector, starts[sector], sectors[sector], key_b, key, frames)?;
                if is_open {
                    opened[sector] = true;
                    complete[sector] = all_read;
                    winner = Some(step);
                    break;
                }
            }
            if let Some(step) = winner {
                let index = order.remove(step);
                order.insert(0, index);
                break;
            }
        }
    }

    // 2) The dictionary, in commonness order. Off: against the first sector still closed
    // with a time budget. On ("diccionario MIFARE"): every still-closed sector, A and B,
    // until it opens or the list runs out.
    let mut tried = 0usize;
    let mut cut = false;
    if DICTIONARY_ALL_SECTORS.load(std::sync::atomic::Ordering::Relaxed) {
        for sector in 0..sectors.len() {
            if opened[sector] {
                continue;
            }
            'sector: for key in keys.iter().skip(known) {
                for key_b in [false, true] {
                    tried += 1;
                    let (is_open, all_read) =
                        open_sector(low, uid, sector, starts[sector], sectors[sector], key_b, key, frames)?;
                    if is_open {
                        opened[sector] = true;
                        complete[sector] = all_read;
                        // The same key usually opens the other sectors: try it there first.
                        for other in (sector + 1)..sectors.len() {
                            if opened[other] {
                                continue;
                            }
                            for kb in [false, true] {
                                let (open2, read2) = open_sector(
                                    low, uid, other, starts[other], sectors[other], kb, key, frames,
                                )?;
                                if open2 {
                                    opened[other] = true;
                                    complete[other] = read2;
                                    break;
                                }
                            }
                        }
                        break 'sector;
                    }
                }
            }
        }
    } else {
        let deadline = Instant::now() + DICTIONARY_BUDGET;
        'dictionary: for key in keys.iter().skip(known) {
            let Some(probe) = (0..sectors.len()).find(|&sector| !opened[sector]) else { break };
            let mut hit = false;
            for key_b in [false, true] {
                if Instant::now() >= deadline {
                    cut = true;
                    break 'dictionary;
                }
                tried += 1;
                let (is_open, all_read) =
                    open_sector(low, uid, probe, starts[probe], sectors[probe], key_b, key, frames)?;
                if is_open {
                    opened[probe] = true;
                    complete[probe] = all_read;
                    hit = true;
                    break;
                }
            }
            if !hit {
                continue;
            }
            for sector in 0..sectors.len() {
                if opened[sector] {
                    continue;
                }
                for key_b in [false, true] {
                    if Instant::now() >= deadline {
                        cut = true;
                        break 'dictionary;
                    }
                    tried += 1;
                    let (is_open, all_read) =
                        open_sector(low, uid, sector, starts[sector], sectors[sector], key_b, key, frames)?;
                    if is_open {
                        opened[sector] = true;
                        complete[sector] = all_read;
                        break;
                    }
                }
            }
        }
    }

    for sector in 0..sectors.len() {
        if !complete[sector] {
            frames.issue("DENIED", &format!("MFC_SECTOR_{sector:02}"));
        }
    }
    let opened_sectors = opened.iter().filter(|&&open| open).count();
    frames.meta("mfc_sectors", &format!("{opened_sectors}/{}", sectors.len()));
    frames.meta("mfc_dict", &format!("{tried}{}", if cut { "+" } else { "" }));
    Ok(())
}

// ------------------------------------------------------------------------------- iso 15693

const VICC_GET_SYSTEM_INFO: u8 = 0x2B;
const VICC_READ_BLOCK: u8 = 0x20;
/// Addressed, so the command names the tag by its UID and other tags in the field stay quiet.
const VICC_ADDRESSED: u8 = 0x22;

/// Reads a vicinity (ISO 15693) tag: what it says about itself, then every block it gives up.
// Kept and tested, but not called from reading.rs until the frame layout is confirmed on a unit.
#[allow(dead_code)]
pub(crate) fn read_vicinity(low: &mut impl Low, uid: &[u8], frames: &mut Frames) -> io::Result<()> {
    let mut blocks = 64usize;
    let mut info = vec![VICC_ADDRESSED, VICC_GET_SYSTEM_INFO];
    info.extend_from_slice(uid);
    if let Some(answer) = low.low(channel::VICC, &info)? {
        // [flags, info flags, uid(8), ...dsfid, afi, block count, block size, ic ref]
        if answer.len() >= 12 && answer[0] == 0 {
            frames.data("VICC_SYSTEM_INFO", 0, &answer[1..]);
            let flags = answer[1];
            let mut at = 10;
            if flags & 0x01 != 0 {
                at += 1; // DSFID
            }
            if flags & 0x02 != 0 {
                at += 1; // AFI
            }
            if flags & 0x04 != 0 && at < answer.len() {
                blocks = usize::from(answer[at]) + 1;
            }
        }
    }
    let mut missing = 0usize;
    for block in 0..blocks.min(256) {
        let mut command = vec![VICC_ADDRESSED, VICC_READ_BLOCK];
        command.extend_from_slice(uid);
        command.push(block as u8);
        match low.low(channel::VICC, &command)? {
            Some(answer) if answer.len() > 1 && answer[0] == 0 => {
                frames.data("VICC_BLOCK", block, &answer[1..]);
            }
            _ => {
                missing += 1;
                // Two refusals in a row: the tag has fewer blocks than it declared.
                if missing >= 2 {
                    break;
                }
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A reader that answers from a script, so the walk logic is testable without hardware.
    struct Fake(Vec<(u8, Vec<u8>, Option<Vec<u8>>)>);

    impl Low for Fake {
        fn low(&mut self, channel: u8, payload: &[u8]) -> io::Result<Option<Vec<u8>>> {
            let found = self.0.iter().position(|(c, p, _)| *c == channel && p == payload);
            Ok(found.and_then(|index| self.0[index].2.clone()))
        }
    }

    #[test]
    fn ntag215_is_named_from_its_version() {
        assert_eq!(t2_product(&[0x00, 0x04, 0x03, 0x01, 0x01, 0x00, 0x11, 0x03]), Some("NTAG215"));
        assert_eq!(t2_product(&[0x00, 0x04, 0x03, 0x01, 0x01, 0x00, 0x0F, 0x03]), Some("NTAG213"));
        // A vendor that is not NXP is not guessed at.
        assert_eq!(t2_product(&[0x00, 0x05, 0x03, 0x01, 0x01, 0x00, 0x11, 0x03]), None);
    }

    #[test]
    fn a_type2_tag_yields_its_pages_and_signature() {
        let page = |n: u8| (channel::RAW, vec![T2_READ, n], Some(vec![n; 16]));
        let mut fake = Fake(vec![
            (channel::RAW, vec![T2_GET_VERSION], Some(vec![0x00, 0x04, 0x03, 0x01, 0x01, 0x00, 0x0F, 0x03])),
            page(0),
            page(4),
            (channel::RAW, vec![T2_READ_SIG, 0x00], Some(vec![0xAB; 32])),
        ]);
        let mut frames = Frames::new();
        read_type2(&mut fake, &mut frames).expect("the fake reader never fails");
        let text = frames.finish();
        assert!(text.contains("META 1 t2_product NTAG213"), "{text}");
        assert!(text.contains("DATA 1 T2_PAGE 0 "), "{text}");
        assert!(text.contains("DATA 1 T2_SIGNATURE 0 ABABAB"), "{text}");
    }

    #[test]
    fn a_classic_sector_opened_with_a_default_key_is_recorded_with_that_key() {
        let key = [0xFFu8; 6];
        let uid = [0x11, 0x22, 0x33, 0x44];
        let auth = |block: u8, key_b: bool| {
            let mut payload = vec![u8::from(key_b), block];
            payload.extend_from_slice(&key);
            payload.extend_from_slice(&uid);
            (channel::CLASSIC_AUTH, payload, Some(vec![0]))
        };
        let mut script = vec![auth(0, false)];
        for block in 0..4u8 {
            script.push((channel::CLASSIC_READ, vec![block], Some(vec![block; 16])));
        }
        let mut fake = Fake(script);
        let mut frames = Frames::new();
        // SAK 0x09 is a Mini: five sectors, only the first of which answers here.
        read_classic(&mut fake, 0x09, &uid, &mut frames).expect("the fake reader never fails");
        let text = frames.finish();
        assert!(text.contains("DATA 1 MFC_KEY_A 0 FFFFFFFFFFFF"), "{text}");
        assert!(text.contains("DATA 1 MFC_BLOCK 0 "), "{text}");
        assert!(text.contains("META 1 mfc_sectors 1/5"), "{text}");
        // The four sectors that never opened are reported, not silently dropped.
        assert!(text.contains("ERROR 1 DENIED MFC_SECTOR_01"), "{text}");
    }

    #[test]
    fn access_bits_reject_a_trailer_whose_two_copies_disagree() {
        // Transport configuration: C1C2C3 = 000 for the data blocks, 001 for the trailer.
        let trailer = [0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x07, 0x80, 0x69];
        assert_eq!(access_bits(&trailer), Some([0b000, 0b000, 0b000, 0b001]));
        // Same bytes with the inverted copy broken.
        let tampered = [0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x00, 0x07, 0x80, 0x69];
        assert_eq!(access_bits(&tampered), None);
    }

    #[test]
    fn a_vicinity_tag_declares_its_block_count_and_is_read_to_it() {
        let uid = [0xE0, 0x04, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06];
        let mut info = vec![VICC_ADDRESSED, VICC_GET_SYSTEM_INFO];
        info.extend_from_slice(&uid);
        // flags 0x07 = DSFID, AFI and memory size present; two blocks (count is "last index").
        let mut answer = vec![0x00, 0x07];
        answer.extend_from_slice(&uid);
        answer.extend([0x00, 0x00, 0x01, 0x03, 0x01]);
        let mut script = vec![(channel::VICC, info, Some(answer))];
        for block in 0..2u8 {
            let mut command = vec![VICC_ADDRESSED, VICC_READ_BLOCK];
            command.extend_from_slice(&uid);
            command.push(block);
            script.push((channel::VICC, command, Some(vec![0x00, block, block, block, block])));
        }
        let mut fake = Fake(script);
        let mut frames = Frames::new();
        read_vicinity(&mut fake, &uid, &mut frames).expect("the fake reader never fails");
        let text = frames.finish();
        assert!(text.contains("DATA 1 VICC_SYSTEM_INFO 0 "), "{text}");
        assert!(text.contains("DATA 1 VICC_BLOCK 0 00000000"), "{text}");
        assert!(text.contains("DATA 1 VICC_BLOCK 1 01010101"), "{text}");
    }
}
