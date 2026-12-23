//! Reads of synthetic cards through `reading`, with no hardware. Every number here is made up.

use knownfc_core::isodep::Card;
use knownfc_core::lowlevel::Low;
use knownfc_core::present::card as present;
use knownfc_core::reading::{contact, contactless, outcome_json, Target};
use std::io;

fn hex(text: &str) -> Vec<u8> {
    let digits: Vec<u8> = text.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    digits.chunks(2).map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap()).collect()
}

fn tlv(tag: &str, value: &[u8]) -> Vec<u8> {
    let mut out = hex(tag);
    out.push(value.len() as u8);
    out.extend_from_slice(value);
    out
}

fn ok(mut data: Vec<u8>) -> Option<Vec<u8>> {
    data.extend([0x90, 0x00]);
    Some(data)
}

const VISA: &str = "A0000000031010";
/// A test number that passes no bank: 4111 1111 1111 1111, expiring 12/30.
const NUMBER: &str = "4111111111111111";

/// A card scripted as a function of the command, recording everything it was asked.
struct Script<F> {
    answer: F,
    asked: Vec<Vec<u8>>,
}

impl<F: FnMut(&[u8]) -> io::Result<Option<Vec<u8>>>> Card for Script<F> {
    fn apdu(&mut self, command: &[u8]) -> io::Result<Option<Vec<u8>>> {
        self.asked.push(command.to_vec());
        (self.answer)(command)
    }
}

/// A scripted card speaks APDUs only: every low-level channel answers "no", which is what a
/// reader without MIFARE or vicinity support reports, and keeps these tests about EMV.
impl<F> Low for Script<F> {
    fn low(&mut self, _channel: u8, _payload: &[u8]) -> io::Result<Option<Vec<u8>>> {
        Ok(None)
    }
}

fn script<F: FnMut(&[u8]) -> io::Result<Option<Vec<u8>>>>(answer: F) -> Script<F> {
    Script { answer, asked: Vec::new() }
}

fn select(name: &[u8]) -> Vec<u8> {
    [&[0x00, 0xA4, 0x04, 0x00, name.len() as u8][..], name, &[0x00]].concat()
}

/// The application data every payment card below shares: its FCI and one record with the number.
fn payment_application(command: &[u8]) -> Option<Option<Vec<u8>>> {
    if command == select(&hex(VISA)) {
        return Some(ok(tlv("6F", &[tlv("84", &hex(VISA)), tlv("A5", &tlv("50", b"VISA DEBITO"))].concat())));
    }
    if command == [0x00, 0xB2, 0x01, 0x0C, 0x00] {
        let record = [tlv("5A", &hex(NUMBER)), tlv("5F24", &hex("301231")), tlv("57", &hex("4111111111111111D30122010000000000"))].concat();
        return Some(ok(tlv("70", &record)));
    }
    None
}

fn type_a<'a>(uid: &'a [u8], sak: u8) -> Target<'a> {
    Target { kind: b'A', uid, atqa: &[0x44, 0x03], sak: Some(sak), ats: &[] }
}

fn all_text(capture: &knownfc_core::model::Capture) -> String {
    let regions: String = capture.regions.iter().flat_map(|r| r.bytes.iter().map(|b| format!("{b:02X}"))).collect();
    format!("{regions}\n{}\n{}", capture.raw_events.join("\n"), present(capture).to_json())
}

#[test]
fn contactless_payment_card_is_read_and_its_number_is_truncated() {
    let mut card = script(|command| Ok(payment_application(command).unwrap_or_else(|| {
        if command == select(b"2PAY.SYS.DDF01") {
            let entry = tlv("61", &[tlv("4F", &hex(VISA)), tlv("50", b"VISA DEBITO")].concat());
            ok(tlv("6F", &[tlv("84", b"2PAY.SYS.DDF01"), tlv("A5", &tlv("BF0C", &entry))].concat()))
        } else {
            Some(vec![0x6A, 0x82])
        }
    })));
    let uid = hex("04112233445566");
    let capture = contactless(&type_a(&uid, 0x20), &mut card).unwrap();
    let shown = present(&capture);
    assert_eq!(shown.title, "VISA DEBITO");
    assert_eq!(shown.uid.as_deref(), Some("04 11 22 33 44 55 66"));
    let payment = shown.sections.iter().find(|s| s.title == "Tarjeta de pago").expect("payment section");
    let number = &payment.rows.iter().find(|row| row[0] == "Número").expect("number row")[1];
    assert!(number.starts_with("4111 11") && number.ends_with("1111"), "{number}");
    assert!(payment.rows.iter().any(|row| row[0] == "Vence" && row[1] == "12/30"));
    // The full number appears nowhere: not in the regions, the kept frames or the screen.
    let everything = all_text(&capture);
    assert!(!everything.contains(NUMBER), "full number survived");
    assert!(!everything.replace(' ', "").contains(NUMBER));
    assert!(capture.meta.iter().any(|m| m.key == "reader" && m.value == "Clip_Total_3"));
    // No transaction is opened and no PIN is touched.
    assert!(card.asked.iter().all(|c| !matches!(c[1], 0xA8 | 0xAE | 0x20 | 0x88)));
}

/// A reader whose low-level channels answer nothing — the state of this app before the MIFARE
/// and vicinity support, and still what happens when a card is pulled out of the field mid-read.
/// Each sector that could not be opened is named, instead of one blanket "unsupported".
#[test]
fn cards_below_iso_dep_report_every_sector_they_could_not_open() {
    let mut never = script(|_| panic!("no APDU may be sent to a card that does not speak ISO-DEP"));
    let uid = hex("A1B2C3D4");
    let classic = contactless(&type_a(&uid, 0x08), &mut never).unwrap();
    assert!(!classic.complete);
    assert!(present(&classic).title.starts_with("MIFARE Classic"));
    // SAK 0x08 is a 1K: sixteen sectors, none of which opened.
    let denied = classic.issues.iter().filter(|i| i.code == "DENIED" && i.kind.starts_with("MFC_SECTOR_")).count();
    assert_eq!(denied, 16, "{:?}", classic.issues);
    let tag = contactless(&type_a(&uid, 0x00), &mut never).unwrap();
    assert!(tag.issues.iter().any(|i| i.code == "DENIED" && i.kind == "T2_PAGE"));
    assert_eq!(present(&tag).uid.as_deref(), Some("A1 B2 C3 D4"));
}

#[test]
fn a_chip_offering_both_families_is_read_over_iso_dep() {
    let mut card = script(|_| Ok(Some(vec![0x6A, 0x82])));
    let uid = hex("A1B2C3D4");
    let capture = contactless(&type_a(&uid, 0x28), &mut card).unwrap();
    assert!(capture.meta.iter().any(|m| m.key == "protocol" && m.value == "ISO_DEP"));
    assert!(!card.asked.is_empty());
}

#[test]
fn a_chip_that_answers_get_data_9f7f_keeps_its_life_cycle() {
    let cplc = tlv("9F7F", &[0x42; 42]);
    let mut card = script({
        let cplc = cplc.clone();
        move |command| {
            if command == [0x80, 0xCA, 0x9F, 0x7F, 0x00] {
                return Ok(ok(cplc.clone()));
            }
            Ok(payment_application(command).unwrap_or_else(|| {
                if command == select(b"2PAY.SYS.DDF01") {
                    let entry = tlv("61", &[tlv("4F", &hex(VISA)), tlv("50", b"VISA DEBITO")].concat());
                    ok(tlv("6F", &[tlv("84", b"2PAY.SYS.DDF01"), tlv("A5", &tlv("BF0C", &entry))].concat()))
                } else {
                    Some(vec![0x6A, 0x82])
                }
            }))
        }
    });
    let uid = hex("04112233445566");
    let capture = contactless(&type_a(&uid, 0x20), &mut card).unwrap();
    let kept: Vec<u8> = capture.regions.iter().filter(|r| r.kind == "EMV_DATA_9F7F").flat_map(|r| r.bytes.clone()).collect();
    assert_eq!(kept, cplc);
    let shown = present(&capture);
    let full = shown.sections.iter().find(|s| s.title == "Datos EMV completos").expect("complete section");
    assert!(full.rows.iter().any(|row| row[0].contains("Ciclo de vida del chip")));
    // A chip that refuses the extra GET DATA simply contributes nothing.
    let mut quiet = script(|command| Ok(payment_application(command).unwrap_or_else(|| {
        if command == select(b"2PAY.SYS.DDF01") {
            ok(tlv("6F", &[tlv("84", b"2PAY.SYS.DDF01"), tlv("A5", &tlv("BF0C", &tlv("61", &tlv("4F", &hex(VISA)))))] .concat()))
        } else {
            Some(vec![0x6A, 0x82])
        }
    })));
    let refused = contactless(&type_a(&uid, 0x20), &mut quiet).unwrap();
    assert!(refused.regions.iter().all(|r| r.kind != "EMV_DATA_9F7F"));
}

#[test]
fn a_card_removed_mid_read_gives_a_partial_capture() {
    let mut count = 0;
    let mut card = script(|command| {
        count += 1;
        Ok(if count > 8 { None } else { payment_application(command).unwrap_or_else(|| {
            if command == select(b"2PAY.SYS.DDF01") {
                ok(tlv("6F", &tlv("A5", &tlv("BF0C", &tlv("61", &tlv("4F", &hex(VISA)))))))
            } else {
                Some(vec![0x6A, 0x82])
            }
        }) })
    });
    let uid = hex("04112233445566");
    let capture = contactless(&type_a(&uid, 0x20), &mut card).unwrap();
    assert!(!capture.complete);
    assert!(capture.issues.iter().any(|i| i.code == "TIMEOUT"));
}

#[test]
fn a_broken_reader_link_gives_a_partial_capture_not_an_error() {
    let mut count = 0;
    let mut card = script(|_| {
        count += 1;
        if count > 3 { Err(io::Error::other("socket closed")) } else { Ok(Some(vec![0x6A, 0x82])) }
    });
    let uid = hex("04112233445566");
    let capture = contactless(&type_a(&uid, 0x20), &mut card).unwrap();
    assert!(!capture.complete);
    assert!(capture.issues.iter().any(|i| i.code == "HOST_INTERRUPTED"));
}

#[test]
fn contact_chip_with_a_directory_file_is_read_like_a_contactless_card() {
    let mut card = script(|command| Ok(payment_application(command).unwrap_or_else(|| {
        if command == select(b"1PAY.SYS.DDF01") {
            ok(tlv("6F", &[tlv("84", b"1PAY.SYS.DDF01"), tlv("A5", &tlv("88", &[0x02]))].concat()))
        } else if command == [0x00, 0xB2, 0x01, 0x14, 0x00] {
            // Two applications; the second one is the card's first choice.
            let other = tlv("61", &[tlv("4F", &hex("A0000000041010")), tlv("50", b"OTRA"), tlv("87", &[0x02])].concat());
            let first = tlv("61", &[tlv("4F", &hex(VISA)), tlv("50", b"VISA DEBITO"), tlv("87", &[0x01])].concat());
            ok(tlv("70", &[other, first].concat()))
        } else {
            Some(vec![0x6A, 0x82])
        }
    })));
    let capture = contact(&hex("3B6800000073C84013009000"), &mut card).unwrap();
    let meta = |key: &str| capture.meta.iter().find(|m| m.key == key).map(|m| m.value.as_str());
    assert_eq!(meta("interface"), Some("CONTACT"));
    assert_eq!(meta("emv_directory"), Some("PSE"));
    assert_eq!(meta("emv_aid"), Some(VISA));
    assert_eq!(meta("atr"), Some("3B6800000073C84013009000"));
    assert_eq!(present(&capture).title, "VISA DEBITO");
    assert!(!all_text(&capture).contains(NUMBER));
    // The contactless directory name never reaches a contact chip.
    assert!(!card.asked.contains(&select(b"2PAY.SYS.DDF01")));
}

#[test]
fn contact_chip_without_a_directory_is_found_by_application_name() {
    let mut card = script(|command| Ok(payment_application(command).unwrap_or(Some(vec![0x6A, 0x82]))));
    let capture = contact(&hex("3B6800"), &mut card).unwrap();
    assert!(capture.meta.iter().any(|m| m.key == "emv_directory" && m.value == "AID_LIST"));
    assert_eq!(present(&capture).title, "VISA DEBITO");
}

#[test]
fn a_chip_that_is_not_a_payment_card_reads_as_partial_without_errors() {
    let mut card = script(|_| Ok(Some(vec![0x6A, 0x82])));
    let capture = contact(&hex("3B6800"), &mut card).unwrap();
    assert!(!capture.complete);
    assert!(capture.meta.iter().all(|m| m.key != "emv_directory"));
}

#[test]
fn waiting_data_and_wrong_lengths_are_followed() {
    // T=0 behaviour: the record first reports its length, then hands the data out in two parts.
    let record = tlv("70", &tlv("5F24", &hex("301231")));
    let (head, tail) = record.split_at(3);
    let (head, tail) = (head.to_vec(), tail.to_vec());
    let mut card = script(move |command| Ok(match command {
        c if c == select(&hex(VISA)) => Some(vec![0x61, 0x10]),
        [0x00, 0xC0, 0x00, 0x00, 0x10] => ok(tlv("6F", &tlv("84", &hex(VISA)))),
        [0x00, 0xB2, 0x01, 0x0C, 0x00] => Some(vec![0x6C, record.len() as u8]),
        [0x00, 0xB2, 0x01, 0x0C, length] if usize::from(*length) == record.len() => Some([&head[..], &[0x61, tail.len() as u8]].concat()),
        [0x00, 0xC0, 0x00, 0x00, length] if usize::from(*length) == tail.len() => ok(tail.clone()),
        _ => Some(vec![0x6A, 0x82]),
    }));
    let capture = contact(&hex("3B6800"), &mut card).unwrap();
    let joined: Vec<u8> = capture.regions.iter().filter(|r| r.kind == "EMV_SFI_01_R_1").flat_map(|r| r.bytes.clone()).collect();
    assert_eq!(joined, tlv("70", &tlv("5F24", &hex("301231"))));
}

#[test]
fn a_read_is_saved_as_a_backup_the_desktop_loader_opens() {
    let dir = std::env::temp_dir().join(format!("knownfc-core-{}-reading", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let mut card = script(|command| Ok(payment_application(command).unwrap_or(Some(vec![0x6A, 0x82]))));
    let json = outcome_json(contact(&hex("3B6800"), &mut card), &dir);
    assert!(json.contains("\"saved\":\""), "{json}");
    let file = std::fs::read_dir(&dir).unwrap().next().unwrap().unwrap().path();
    let text = std::fs::read_to_string(&file).unwrap();
    assert!(!text.contains(NUMBER));
    assert!(file.file_name().unwrap().to_str().unwrap().starts_with("capture-"));
    let loaded = knownfc_core::backup::load_capture(&file).unwrap();
    assert_eq!(present(&loaded).title, "VISA DEBITO");
    // The desktop loader gets back exactly what was read, and no temporary file is left behind.
    assert_eq!(loaded, contact(&hex("3B6800"), &mut card).unwrap());
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1);
    // A second save in the same second takes the next name instead of replacing the first.
    let again = knownfc_core::store::save(&loaded, &dir).unwrap();
    let third = knownfc_core::store::save(&loaded, &dir).unwrap();
    assert!(again != third && again != file && std::fs::read_dir(&dir).unwrap().count() == 3);
    let _ = std::fs::remove_dir_all(&dir);

    // An unwritable place is reported, and the card is still shown.
    let json = outcome_json(contact(&hex("3B6800"), &mut card), std::path::Path::new("/dev/null/backups"));
    assert!(json.contains("\"save_error\":\"") && json.contains("VISA DEBITO"), "{json}");
}

#[test]
fn a_type_b_card_is_read_over_iso_dep_whatever_the_reader_puts_in_the_sak_field() {
    // The shape the device reports for a Type B card: ATQB in the ATQA field and 0x80 as "SAK".
    let mut card = script(|_| Ok(Some(vec![0x6A, 0x82])));
    let (uid, atqb) = (hex("A1B2C3D4"), hex("50A1B2C3D411000011337173"));
    let target = Target { kind: b'B', uid: &uid, atqa: &atqb, sak: Some(0x80), ats: &[] };
    let capture = contactless(&target, &mut card).unwrap();
    let meta = |key: &str| capture.meta.iter().find(|m| m.key == key).map(|m| m.value.as_str());
    assert_eq!(meta("technology"), Some("NFC_B"));
    assert_eq!(meta("protocol"), Some("ISO_DEP"));
    assert_eq!(meta("sensb"), Some("A1B2C3D411000011337173"));
    assert_eq!(meta("sak"), None);
    // The transit applications were asked for.
    assert!(card.asked.iter().any(|c| c.len() > 12 && &c[6..13] == b"TIC.ICA"));
}

// ------------------------------------------------------------------------------------ DESFire

const DESFIRE_ATS: [u8; 6] = [0x06, 0x75, 0x77, 0x81, 0x02, 0x80];

fn native(status: u8, data: &str) -> io::Result<Option<Vec<u8>>> {
    let mut out = hex(data);
    out.extend([0x91, status]);
    Ok(Some(out))
}

/// A made-up DESFire EV1 laid out like Madrid's transport card (application 000001, files 00 to
/// 07 with backup behind key 1), plus a file 08 left free to read so that path is exercised.
fn desfire_card(command: &[u8]) -> io::Result<Option<Vec<u8>>> {
    // Anything that is not a wrapped native command: "file not found", as a DESFire card says.
    if command[0] != 0x90 {
        return Ok(Some(vec![0x6A, 0x82]));
    }
    let data = if command.len() > 5 { &command[5..command.len() - 1] } else { &[][..] };
    // Which part of the three-part version answer comes next; each test runs on its own thread.
    thread_local!(static FRAME: std::cell::Cell<u8> = const { std::cell::Cell::new(0) });
    let frame = FRAME.with(|f| f.get());
    let next = |value: u8| FRAME.with(|f| f.set(value));
    match (command[1], data) {
        (0x60, _) => { next(1); native(0xAF, "04 01 01 01 00 1A 05") }
        (0xAF, _) if frame == 1 => { next(2); native(0xAF, "04 01 01 01 04 1A 05") }
        (0xAF, _) if frame == 2 => { next(0); native(0x00, "04 11 22 33 44 55 66  A1 B2 C3 D4 E5  12 19") }
        (0x6E, _) => native(0x00, "00 14 00"),
        (0x5A, _) => native(0x00, ""),
        (0x6A, _) => native(0x00, "00 00 01"),
        (0x45, _) => native(0x00, "0B 85"),
        (0x6F, _) => native(0x00, "00 01 02 03 04 05 06 07 08"),
        (0xF5, [0x08]) => native(0x00, "00 00 00 E0 20 00 00"),
        (0xF5, [_]) => native(0x00, "01 03 00 10 40 00 00"),
        (0xBD, [0x08, ..]) => native(0x00, &"5A".repeat(32)),
        _ => native(0x9D, ""),
    }
}

fn desfire_target<'a>(uid: &'a [u8]) -> Target<'a> {
    Target { kind: b'A', uid, atqa: &[0x44, 0x03], sak: Some(0x20), ats: &DESFIRE_ATS }
}

#[test]
fn a_desfire_card_is_named_and_its_free_files_are_read() {
    let uid = hex("04112233445566");
    let mut card = script(desfire_card);
    let capture = contactless(&desfire_target(&uid), &mut card).unwrap();
    let shown = present(&capture);

    assert_eq!(shown.title, "Tarjeta Transporte Público · Madrid");
    let text: String = shown.sections.iter().flat_map(|s| s.rows.iter().flatten().cloned()).collect::<Vec<_>>().join("\n");
    assert!(text.contains("MIFARE DESFire EV1 · NXP"), "{text}");
    assert!(text.contains("8 KB"), "{text}");
    assert!(text.contains("semana 12 de 2019"), "{text}");
    assert!(text.contains("5 · AES"), "{text}");
    assert!(text.contains("datos · 32 B · lectura: libre"), "{text}");
    assert!(text.contains("datos con respaldo · 64 B · lectura: llave 1"), "{text}");
    assert!(text.contains("5A 5A"), "{text}");
    assert!(text.contains("Reconocida por su estructura"), "{text}");
    assert!(text.contains("llaves del emisor"), "{text}");
    // Not being an NDEF tag is not reported as a failure of this card.
    assert!(shown.sections.iter().all(|s| s.title != "Lo que no se pudo leer"), "{text}");
    assert!(shown.sections.iter().any(|s| s.title == "Aplicación 000001"));

    // Nothing authenticates or writes: only the reading commands are ever sent.
    let reading = [0x60, 0x6E, 0x5A, 0x6A, 0x45, 0x6F, 0xF5, 0xBD, 0x6C, 0xBB, 0xAF];
    for asked in card.asked.iter().filter(|c| c[0] == 0x90) {
        assert!(reading.contains(&asked[1]), "unexpected native command {:02X}", asked[1]);
    }
    // The protected file was described but never read.
    assert!(!card.asked.iter().any(|c| c[0] == 0x90 && c[1] == 0xBD && c[5] != 0x08));
}

#[test]
fn a_desfire_card_that_hides_its_applications_still_shows_its_chip() {
    let uid = hex("04112233445566");
    let mut card = script(|command: &[u8]| match command[1] {
        0x6A if command[0] == 0x90 => native(0xAE, ""),
        _ => desfire_card(command),
    });
    let capture = contactless(&desfire_target(&uid), &mut card).unwrap();
    let shown = present(&capture);
    assert_eq!(shown.title, "MIFARE DESFire EV1 · NXP");
    let text: String = shown.sections.iter().flat_map(|s| s.rows.iter().flatten().cloned()).collect::<Vec<_>>().join("\n");
    assert!(text.contains("no deja listarlas"), "{text}");
    assert!(text.contains("llaves del emisor"), "{text}");
}

#[test]
fn a_card_with_the_desfire_answer_to_select_that_is_not_one_reads_as_before() {
    let uid = hex("04112233445566");
    let mut card = script(|_: &[u8]| Ok(Some(vec![0x6A, 0x82])));
    let capture = contactless(&desfire_target(&uid), &mut card).unwrap();
    // Only the refusal is noted, for whoever wonders why the chip was not described.
    let noted: Vec<_> = capture.meta.iter().filter(|m| m.key.starts_with("desfire_")).map(|m| (m.key.as_str(), m.value.as_str())).collect();
    assert_eq!(noted, [("desfire_probe", "6A82_2")]);
    assert!(present(&capture).sections.iter().any(|s| s.title == "Lo que no se pudo leer"));
}

#[test]
fn a_desfire_read_survives_the_backup_round_trip() {
    let uid = hex("04112233445566");
    let capture = contactless(&desfire_target(&uid), &mut script(desfire_card)).unwrap();
    let directory = std::env::temp_dir().join(format!("knownfc-desfire-{}", std::process::id()));
    std::fs::create_dir_all(&directory).unwrap();
    let json = outcome_json(Ok(capture), &directory);
    assert!(json.contains("\"saved\""), "{json}");
    let saved = std::fs::read_dir(&directory).unwrap().next().unwrap().unwrap().path();
    let loaded = knownfc_core::backup::load_capture(&saved).unwrap();
    assert_eq!(present(&loaded).title, "Tarjeta Transporte Público · Madrid");
    std::fs::remove_dir_all(&directory).unwrap();
}

#[test]
fn the_madrid_number_alone_is_not_enough() {
    let uid = hex("04112233445566");
    // Same application number, but a different file layout: a DESFire card, not Madrid's.
    let mut other = script(|command: &[u8]| match (command[0], command[1]) {
        (0x90, 0x6F) => native(0x00, "00 01"),
        _ => desfire_card(command),
    });
    assert_eq!(present(&contactless(&desfire_target(&uid), &mut other).unwrap()).title, "MIFARE DESFire EV1 · NXP");
    // The number with its files hidden: named, and said to be a guess.
    let mut hidden = script(|command: &[u8]| match (command[0], command[1]) {
        (0x90, 0x6F) => native(0xAE, ""),
        _ => desfire_card(command),
    });
    let shown = present(&contactless(&desfire_target(&uid), &mut hidden).unwrap());
    assert_eq!(shown.title, "Tarjeta Transporte Público · Madrid (probable)");
}
