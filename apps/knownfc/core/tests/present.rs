use knownfc_core::backup::save_capture;
use knownfc_core::present::{backup_json, card, Layout};
use knownfc_core::protocol::parse_capture;
use std::fs;

/// A synthetic Movilidad Integrada wallet: one debit of $6.00 leaving $0.99, as in the desktop tests.
fn wallet_wire() -> String {
    let mut record = [0u8; 29];
    record[..2].copy_from_slice(&(-600_i16).to_be_bytes());
    record[16] = 99;
    record[18] = 7;
    let hex: String = record.iter().map(|b| format!("{b:02X}")).collect();
    format!("BEGIN 2 1\nMETA 2 protocol ISO_DEP\nMETA 2 uid 04A1B2C3\nMETA 2 cdmx_mi_sw 9000\nMETA 2 cdmx_mi_aid 304554502E494341D48401019201\nDATA 2 CDMX_MI_SFI_15_R_1 0 {hex}\nEND 2 complete 29\n")
}

fn scratch(name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("knownfc-core-{}-{name}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn transport_card_is_titled_and_shows_its_movement() {
    let capture = parse_capture(wallet_wire().as_bytes(), 2).unwrap();
    let shown = card(&capture);
    assert_eq!(shown.title, "Movilidad Integrada · CDMX");
    assert!(shown.complete);
    assert_eq!(shown.uid.as_deref(), Some("04 A1 B2 C3"));
    assert_eq!(shown.subtitle, "ISO-DEP · ISO 14443-4");
    let ledger = shown.sections.iter().find(|s| s.title == "Movimientos").unwrap();
    assert_eq!(ledger.layout, Layout::Ledger);
    assert_eq!(ledger.rows, vec![vec![
        "Cargo · operación 7".to_owned(),
        "sin fecha --:--".to_owned(),
        "-$6.00".to_owned(),
        "saldo $0.99".to_owned(),
    ]]);
    // Header values are not repeated in the technical list.
    let technical = shown.sections.iter().find(|s| s.title == "Datos técnicos").unwrap();
    assert!(technical.rows.iter().all(|row| row[0] != "UID"));
    assert!(technical.rows.iter().any(|row| row[0] == "AID"));
}

#[test]
fn saved_backup_round_trips_into_json_sections() {
    let dir = scratch("roundtrip");
    let capture = parse_capture(wallet_wire().as_bytes(), 2).unwrap();
    let path = save_capture(&capture, &dir).unwrap();
    let json = backup_json(&path);
    assert!(json.starts_with("{\"title\":\"Movilidad Integrada · CDMX\""), "{json}");
    assert!(json.contains("\"Memoria leída\",\"layout\":\"pairs\""));
    assert!(json.contains("\"layout\":\"ledger\""));
    assert!(!json.contains('\n'), "newlines must be escaped");
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn payment_card_shows_every_object_it_answered() {
    let wire = "BEGIN 1 1\n\
META 1 reader Clip_Total_3\n\
META 1 interface CONTACT\n\
META 1 emv_aid A0000000041010\n\
DATA 1 EMV_PPSE 0 6F2F840E325041592E5359532E4444463031A51DBF0C1A61184F07A0000000041010500D4341524E45542044454249544F\n\
DATA 1 EMV_SFI_02_R_1 0 70148E12000000000000000042011E03420341031F03\n\
END 1 complete 71\n";
    let capture = parse_capture(wire.as_bytes(), 1).unwrap();
    let shown = card(&capture);
    let full = shown.sections.iter().find(|s| s.title == "Datos EMV completos").expect("complete section");
    assert_eq!(full.layout, Layout::Fields);
    assert!(full.rows.iter().any(|row| row[0].contains("4F · Identificador de aplicación") && row[1].contains("A0 00 00 00 04 10 10")));
    assert!(full.rows.iter().any(|row| row[0].contains("50 · Etiqueta") && row[1].contains("CARNET DEBITO")));
    assert!(full.rows.iter().any(|row| row[0].contains("8E · Verificación del titular") && row[1].contains("NIP")));
    assert!(full.rows.iter().any(|row| row[0].starts_with('▸')));
    // The concise summary stays above the full listing, and the JSON carries both.
    assert!(shown.sections.iter().any(|s| s.title == "Tarjeta de pago"));
    assert!(shown.to_json().contains("Datos EMV completos"));
}

#[test]
fn bad_input_becomes_an_error_object_not_a_panic() {
    let dir = scratch("bad");
    let garbage = dir.join("x.json");
    fs::write(&garbage, "not json").unwrap();
    assert!(backup_json(&garbage).starts_with("{\"error\":\"El archivo no es un respaldo válido"));
    fs::write(&garbage, "").unwrap();
    assert!(backup_json(&garbage).starts_with("{\"error\":"));
    assert!(backup_json(&dir.join("missing.json")).starts_with("{\"error\":\"No se pudo leer el respaldo"));
    fs::remove_dir_all(dir).unwrap();
}
