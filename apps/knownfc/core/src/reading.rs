//! Reads a card through a reader that only exchanges APDUs (the Clip Total 3's contactless and
//! contact readers) into the same capture the desktop app builds. The reading itself is
//! knowNFC's `isodep::read`; this module supplies the card's identity, the contact-chip
//! differences and the redaction, so nothing leaves it with a full card number.

use crate::isodep::{self, Card};
use crate::lowlevel::{self, Low};
use crate::model::Capture;
use crate::xixei::{self, Frames};
use crate::{desfire, emv, oda, present, protocol, store};
use std::io;
use std::path::Path;

const READER: &str = "Clip_Total_3";

/// What the contactless reader reports about the card it selected.
pub struct Target<'a> {
    /// `b'A'` or `b'B'`.
    pub kind: u8,
    pub uid: &'a [u8],
    pub atqa: &'a [u8],
    pub sak: Option<u8>,
    pub ats: &'a [u8],
}

/// Follows `61xx` (more data waiting) and `6Cxx` (wrong expected length) so the reader sees
/// whole answers. The device's secure processor is believed to do this already; contact chips
/// that speak T=0 need it when it does not.
struct Chained<'a, C>(&'a mut C);

impl<C: Card> Card for Chained<'_, C> {
    fn apdu(&mut self, command: &[u8]) -> io::Result<Option<Vec<u8>>> {
        let mut command = command.to_vec();
        let mut collected = Vec::new();
        for _ in 0..8 {
            let Some(answer) = self.0.apdu(&command)? else { return Ok(None) };
            let Some(split) = answer.len().checked_sub(2) else { return Ok(Some(answer)) };
            match (answer[split], answer[split + 1]) {
                (0x61, waiting) => {
                    collected.extend_from_slice(&answer[..split]);
                    command = vec![0x00, 0xC0, 0x00, 0x00, waiting];
                }
                (0x6C, expected) if collected.is_empty() && command.len() >= 5 => {
                    // The expected length is the last byte, except in a command with data and no Le.
                    let body = usize::from(command[4]);
                    if command.len() == 5 + body && body != 0 {
                        command.push(expected);
                    } else {
                        *command.last_mut().expect("checked above") = expected;
                    }
                }
                _ => {
                    collected.extend_from_slice(&answer);
                    return Ok(Some(collected));
                }
            }
        }
        Ok(None)
    }
}

const PPSE: &[u8] = b"2PAY.SYS.DDF01";
const PSE: &[u8] = b"1PAY.SYS.DDF01";

/// Public payment application identifiers, tried by SELECT when a chip has no directory.
const KNOWN_APPLICATIONS: [&[u8]; 9] = [
    &[0xA0, 0x00, 0x00, 0x00, 0x03, 0x10, 0x10],       // Visa
    &[0xA0, 0x00, 0x00, 0x00, 0x03, 0x20, 0x10],       // Visa Electron
    &[0xA0, 0x00, 0x00, 0x00, 0x04, 0x10, 0x10],       // Mastercard
    &[0xA0, 0x00, 0x00, 0x00, 0x04, 0x30, 0x60],       // Maestro
    &[0xA0, 0x00, 0x00, 0x00, 0x25, 0x01],             // American Express
    &[0xA0, 0x00, 0x00, 0x07, 0x24, 0x10, 0x10],       // Carnet
    &[0xA0, 0x00, 0x00, 0x01, 0x52, 0x30, 0x10],       // Discover
    &[0xA0, 0x00, 0x00, 0x00, 0x65, 0x10, 0x10],       // JCB
    &[0xA0, 0x00, 0x00, 0x03, 0x33, 0x01, 0x01, 0x01], // UnionPay
];

fn select(name: &[u8]) -> Vec<u8> {
    [&[0x00, 0xA4, 0x04, 0x00, name.len() as u8][..], name, &[0x00]].concat()
}

fn tlv(tag: &[u8], value: &[u8]) -> Vec<u8> {
    let mut out = tag.to_vec();
    match value.len() {
        length @ 0..=0x7F => out.push(length as u8),
        length @ 0x80..=0xFF => out.extend([0x81, length as u8]),
        length => out.extend([0x82, (length >> 8) as u8, length as u8]),
    }
    out.extend_from_slice(value);
    out
}

/// One payment application a chip lists: identifier, label and priority (0 = none stated).
struct Application {
    aid: Vec<u8>,
    label: Vec<u8>,
    priority: u8,
}

/// A contact chip seen as `isodep::read` expects a card. A contact chip lists its payment
/// applications in `1PAY.SYS.DDF01` (a file of records) or not at all, never in the contactless
/// directory, so the request for that directory is answered with an equivalent one built from
/// what the chip does offer. Everything else passes through.
struct Contact<'a, C> {
    card: Chained<'a, C>,
    /// Where the list of applications came from: `PSE` or `AID_LIST`.
    directory: Option<&'static str>,
}

impl<C: Card> Contact<'_, C> {
    fn ok(answer: &Option<Vec<u8>>) -> Option<&[u8]> {
        let bytes = answer.as_deref()?;
        bytes.ends_with(&[0x90, 0x00]).then(|| &bytes[..bytes.len() - 2])
    }

    fn listed(&mut self) -> io::Result<Vec<Application>> {
        let answer = self.card.apdu(&select(PSE))?;
        let Some(fci) = Self::ok(&answer) else { return Ok(Vec::new()) };
        let Some(file) = emv::tree(fci).into_iter().find(|o| o.tag == 0x88).and_then(|o| fci[o.value].first().copied())
            .filter(|file| (1..=30).contains(file)) else { return Ok(Vec::new()) };
        let mut found: Vec<Application> = Vec::new();
        for record in 1..=10u8 {
            let answer = self.card.apdu(&[0x00, 0xB2, record, (file << 3) | 4, 0x00])?;
            let Some(entries) = Self::ok(&answer) else { break };
            for object in emv::tree(entries) {
                let value = &entries[object.value.clone()];
                match object.tag {
                    0x61 => found.push(Application { aid: Vec::new(), label: Vec::new(), priority: 0 }),
                    0x4F => if let Some(last) = found.last_mut() { last.aid = value.to_vec() },
                    0x50 => if let Some(last) = found.last_mut() { last.label = value.to_vec() },
                    0x87 => if let Some(last) = found.last_mut() { last.priority = value.first().map_or(0, |p| p & 0x0F) },
                    _ => {}
                }
            }
        }
        found.retain(|application| (5..=16).contains(&application.aid.len()));
        // Priority 1 is the card's first choice; applications without one go last.
        found.sort_by_key(|application| if application.priority == 0 { u8::MAX } else { application.priority });
        Ok(found)
    }

    fn known(&mut self) -> io::Result<Vec<Application>> {
        for aid in KNOWN_APPLICATIONS {
            let answer = self.card.apdu(&select(aid))?;
            if answer.is_none() {
                return Ok(Vec::new()); // the chip stopped answering: do not keep trying names
            }
            if let Some(fci) = Self::ok(&answer) {
                let label = emv::tree(fci).into_iter().find(|o| o.tag == 0x50).map(|o| fci[o.value].to_vec()).unwrap_or_default();
                return Ok(vec![Application { aid: aid.to_vec(), label, priority: 0 }]);
            }
        }
        Ok(Vec::new())
    }

    fn directory(&mut self) -> io::Result<Vec<u8>> {
        let mut applications = self.listed()?;
        let mut source = "PSE";
        if applications.is_empty() {
            applications = self.known()?;
            source = "AID_LIST";
        }
        if applications.is_empty() {
            return Ok(vec![0x6A, 0x82]);
        }
        self.directory = Some(source);
        let entries: Vec<u8> = applications.iter().flat_map(|application| {
            let mut entry = tlv(&[0x4F], &application.aid);
            if !application.label.is_empty() {
                entry.extend(tlv(&[0x50], &application.label));
            }
            if application.priority != 0 {
                entry.extend(tlv(&[0x87], &[application.priority]));
            }
            tlv(&[0x61], &entry)
        }).collect();
        let proprietary = tlv(&[0xA5], &tlv(&[0xBF, 0x0C], &entries));
        let mut answer = tlv(&[0x6F], &[tlv(&[0x84], PPSE), proprietary].concat());
        answer.extend([0x90, 0x00]);
        Ok(answer)
    }
}

impl<C: Card> Card for Contact<'_, C> {
    fn apdu(&mut self, command: &[u8]) -> io::Result<Option<Vec<u8>>> {
        if command == select(PPSE) {
            return self.directory().map(Some);
        }
        self.card.apdu(command)
    }
}

/// Zeroes the frame text: before redaction it may spell out a card number.
fn wipe(mut text: String) {
    // SAFETY: zero bytes are valid UTF-8, and the string is dropped right after.
    unsafe { text.as_bytes_mut() }.fill(0);
}

/// GET DATA objects some payment chips answer that the shared reader does not ask for.
/// 9F7F is the CPLC: where and when the chip was made. Read-only; opens no transaction.
const EXTRA_GET_DATA: [u8; 1] = [0x7F];

fn extra_data(card: &mut impl Card, frames: &mut Frames) {
    for object in EXTRA_GET_DATA {
        let Ok(Some(answer)) = card.apdu(&[0x80, 0xCA, 0x9F, object, 0x00]) else { continue };
        let Some(data) = answer.strip_suffix(&[0x90, 0x00]) else { continue };
        if !data.is_empty() {
            frames.file(&format!("EMV_DATA_9F{object:02X}"), data);
        }
    }
}

/// Closes the frames into a capture. `interrupted` marks a read cut short by the reader link.
fn finish(mut frames: Frames, interrupted: bool) -> Result<Capture, String> {
    if interrupted {
        frames.issue("HOST_INTERRUPTED", "NDEF");
    }
    let text = frames.finish();
    let parsed = protocol::parse_capture(text.as_bytes(), 1);
    wipe(text);
    let mut capture = parsed.map_err(|error| error.to_string())?;
    capture.board_revision = READER.replace('_', " ");
    // Offline authentication first: redact() masks the card number inside the very records
    // the certificates sign, so after it the signature can never be reproduced.
    oda::stamp(&mut capture);
    emv::redact(&mut capture);
    Ok(capture)
}

/// Reads the contactless card the reader selected. A card that does not speak ISO-DEP yields
/// its identity only, because this reader offers nothing below APDUs.
pub fn contactless(target: &Target, card: &mut (impl Card + Low)) -> Result<Capture, String> {
    let mut frames = Frames::new();
    frames.meta("reader", READER);
    let type_b = target.kind == b'B';
    let protocol = match target.sak {
        // A Type B card is selected over ISO 14443-4; the reader's "SAK" field means nothing for it.
        _ if type_b => "ISO_DEP",
        // A chip that offers both ISO-DEP and MIFARE Classic is read by what this reader can do.
        Some(sak) if sak & 0x20 != 0 => "ISO_DEP",
        Some(sak) if sak & 0x08 != 0 => "MIFARE",
        Some(0x00) => "T2T",
        None if !target.ats.is_empty() => "ISO_DEP",
        // ISO 15693 tags carry no SAK and their UID always starts with E0.
        None if target.uid.first() == Some(&0xE0) && target.uid.len() == 8 => "VICINITY",
        _ => "UNKNOWN",
    };
    frames.meta("technology", if type_b { "NFC_B" } else { "NFC_A" });
    frames.meta("protocol", protocol);
    if !target.uid.is_empty() {
        frames.meta("uid", &xixei::hex(target.uid));
    }
    if type_b {
        // For Type B the reader hands the ATQB where a Type A card has its ATQA (measured:
        // 12 bytes, 0x50, identifier, application data, protocol info). The desktop names the
        // same answer without its first byte `sensb`.
        if let [0x50, sensb @ ..] = target.atqa {
            if sensb.len() == 11 {
                frames.meta("sensb", &xixei::hex(sensb));
            }
        }
    } else {
        if !target.atqa.is_empty() {
            frames.meta("atqa", &xixei::hex(target.atqa));
        }
        if let Some(sak) = target.sak {
            frames.meta("sak", &xixei::hex(&[sak]));
        }
    }
    if !target.ats.is_empty() && target.ats.len() <= 32 {
        frames.meta("ats", &xixei::hex(target.ats));
    }
    let interrupted = match protocol {
        "ISO_DEP" => {
            // A DESFire card is asked in its own language first, while nothing is selected on it.
            let desfire_interrupted = target.ats == desfire::ATS && desfire::read(card, &mut frames).is_err();
            if desfire_interrupted {
                true
            } else {
                // After a clean ISO-DEP read, ask for the GET DATA objects the shared reader skips.
                let mut chained = Chained(card);
                let failed = isodep::read(&mut chained, &mut frames).is_err();
                if !failed {
                    extra_data(&mut chained, &mut frames);
                }
                failed
            }
        }
        "MIFARE" => lowlevel::read_classic(card, target.sak.unwrap_or(0), target.uid, &mut frames).is_err(),
        "T2T" => lowlevel::read_type2(card, &mut frames).is_err(),
        // Not read yet: lowlevel::read_vicinity sends [flags 0x22, opcode, ...] and nobody has seen
        // on a unit which byte the reader takes as the opcode. If it is the first one, 0x22 is
        // LOCK BLOCK, which cannot be undone. Enable once a read is captured on hardware.
        "VICINITY" => { frames.issue("UNSUPPORTED", "VICC_BLOCK"); false }
        _ => { frames.issue("UNSUPPORTED", "NDEF"); false }
    };
    finish(frames, interrupted)
}

/// Reads the chip in the contact slot, already powered; `atr` is its answer to reset.
pub fn contact(atr: &[u8], card: &mut impl Card) -> Result<Capture, String> {
    let mut frames = Frames::new();
    frames.meta("reader", READER);
    frames.meta("interface", "CONTACT");
    if !atr.is_empty() && atr.len() <= 33 {
        frames.meta("atr", &xixei::hex(atr));
    }
    let mut chip = Contact { card: Chained(card), directory: None };
    let interrupted = isodep::read(&mut chip, &mut frames).is_err();
    if !interrupted {
        extra_data(&mut chip, &mut frames);
    }
    if let Some(source) = chip.directory {
        frames.meta("emv_directory", source);
    }
    finish(frames, interrupted)
}

/// The card as JSON for the screen, saved as a backup in `directory` first. The JSON gains
/// `"saved"` (the file's path) or `"save_error"`.
pub fn outcome_json(capture: Result<Capture, String>, directory: &Path) -> String {
    let capture = match capture {
        Ok(capture) => capture,
        Err(error) => return present::error_json(&format!("La lectura no se pudo interpretar: {error}")),
    };
    let saved = store::save(&capture, directory)
        .map(|path| path.to_string_lossy().into_owned())
        .map_err(|error| error.to_string());
    present::reading_json(&capture, saved.as_ref().map(String::as_str).map_err(String::as_str))
}
