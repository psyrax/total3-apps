//! Offline data authentication (EMV Book 2 §6) over a capture that has already been read.
//!
//! This runs entirely on what the card already answered: no extra APDU, no new command on the
//! wire, nothing from the PED. It recovers the issuer public key from the scheme CA key, then
//! either verifies the static signature (SDA) or recovers the card's own public key (the first
//! half of DDA/CDA). The result says whether the chain CA -> issuer -> card holds, which is
//! the question a cloned or tampered card fails.
//!
//! What it deliberately does not do: the dynamic half. That needs INTERNAL AUTHENTICATE and
//! GENERATE AC, the two commands that take part in a payment, and they stay out of this app.

use crate::capk_data;
use crate::crypto::{modpow, sha1};
use crate::emv;
use crate::model::{Capture, Meta};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Outcome {
    /// The capture carries no payment application, or not enough of one to try.
    NotApplicable(&'static str),
    /// A step failed. Worth showing: a card that offers certificates and fails them is
    /// a finding, not a silent "unknown".
    Failed { step: &'static str, why: String },
    Ok(Report),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Report {
    /// `"SDA"` or `"chain"` (CA -> issuer -> card certificates recovered).
    pub method: &'static str,
    pub scheme: &'static str,
    pub capk_index: u8,
    pub issuer_modulus_bits: usize,
    pub issuer_identifier: String,
    /// MMYY as the certificate states it.
    pub issuer_expiry: String,
    pub icc_modulus_bits: Option<usize>,
    /// Data authentication code, SDA only.
    pub dac: Option<String>,
    pub records_authenticated: usize,
    pub bytes_authenticated: usize,
}

/// Each payment file with its chunks joined in arrival order. A record longer than one region
/// arrives split, and parsing a half yields nothing, so joining first is not optional.
fn files(capture: &Capture) -> Vec<(String, Vec<u8>)> {
    let mut files: Vec<(String, Vec<u8>)> = Vec::new();
    for region in &capture.regions {
        if !emv::is_region(&region.kind) || files.iter().any(|(kind, _)| *kind == region.kind) {
            continue;
        }
        let mut indices: Vec<usize> = (0..capture.regions.len())
            .filter(|&i| capture.regions[i].kind == region.kind)
            .collect();
        indices.sort_by_key(|&i| capture.regions[i].offset);
        let bytes = indices.into_iter().flat_map(|i| capture.regions[i].bytes.iter().copied()).collect();
        files.push((region.kind.clone(), bytes));
    }
    files
}

/// Every primitive object in the capture's payment files, log records excluded.
fn value(capture: &Capture, tag: u32) -> Option<Vec<u8>> {
    for (kind, bytes) in files(capture) {
        if kind.starts_with("EMV_LOG") {
            continue;
        }
        if let Some((_, range)) = emv::objects(&bytes).into_iter().find(|(t, _)| *t == tag) {
            return Some(bytes[range].to_vec());
        }
    }
    None
}

/// One payment record from the capture: `EMV_SFI_<sfi>_R_<record>`, log files excluded.
struct StoredRecord {
    sfi: u8,
    number: u8,
    body: Vec<u8>,
}

fn records(capture: &Capture) -> Vec<StoredRecord> {
    let mut found: Vec<StoredRecord> = Vec::new();
    for region in &capture.regions {
        let Some(rest) = region.kind.strip_prefix("EMV_SFI_") else { continue };
        let Some((sfi, number)) = rest.split_once("_R_") else { continue };
        let (Ok(sfi), Ok(number)) = (sfi.parse::<u8>(), number.parse::<u8>()) else { continue };
        if found.iter().any(|r| r.sfi == sfi && r.number == number) {
            continue;
        }
        // A record longer than one region arrives split; files() joins the chunks in order.
        let body = files(capture)
            .into_iter()
            .find(|(k, _)| *k == region.kind)
            .map(|(_, bytes)| bytes)
            .unwrap_or_default();
        found.push(StoredRecord { sfi, number, body });
    }
    found.sort_by_key(|r| (r.sfi, r.number));
    found
}

/// One record as it enters authentication (Book 2 §5.4): for SFI 1..10 only the value of the
/// 70 template, above that the record as it came.
fn authenticated_body(record: &StoredRecord) -> &[u8] {
    if record.sfi > 10 {
        return &record.body;
    }
    match emv::tree(&record.body).into_iter().find(|o| o.tag == 0x70) {
        Some(template) => &record.body[template.value],
        None => &record.body,
    }
}

/// Static data to be authenticated, for the first [count] records in AFL order.
///
/// The AFL says how many records of each file take part, and the capture does not keep it:
/// `isodep::read` stores the records, not the list that asked for them. So the caller tries
/// the possible lengths and keeps the one whose hash matches. A wrong guess fails the hash,
/// never passes it, so the search cannot invent a valid authentication.
fn static_data(capture: &Capture, records: &[StoredRecord], count: usize) -> Vec<u8> {
    let mut out = Vec::new();
    for record in records.iter().take(count) {
        out.extend_from_slice(authenticated_body(record));
    }
    if let Some(list) = value(capture, 0x9F4A) {
        if list.contains(&0x82) {
            if let Some(aip) = value(capture, 0x82) {
                out.extend_from_slice(&aip);
            }
        }
    }
    out
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02X}")).collect()
}

/// BCD digits with the `F` padding removed, as a certificate states an identifier.
fn digits(bytes: &[u8]) -> String {
    hex(bytes).trim_end_matches('F').to_owned()
}

struct Recovered {
    bytes: Vec<u8>,
}

impl Recovered {
    /// Unwraps a certificate: RSA public operation, then the header, format and trailer the
    /// specification fixes. `format` is 02 for an issuer certificate, 04 for an ICC one and
    /// 03 for signed static application data.
    fn open(
        certificate: &[u8],
        exponent: &[u8],
        modulus: &[u8],
        format: u8,
        step: &'static str,
    ) -> Result<Recovered, Outcome> {
        let fail = |why: String| Outcome::Failed { step, why };
        if certificate.len() != modulus.len() {
            return Err(fail(format!(
                "certificate is {} bytes, the key is {}",
                certificate.len(),
                modulus.len()
            )));
        }
        let bytes = modpow(certificate, exponent, modulus)
            .ok_or_else(|| fail("the certificate is not smaller than the modulus".into()))?;
        if bytes.len() < 36 {
            return Err(fail(format!("recovered only {} bytes", bytes.len())));
        }
        if bytes[0] != 0x6A {
            return Err(fail(format!("header is {:02X}, not 6A", bytes[0])));
        }
        if bytes[1] != format {
            return Err(fail(format!("format is {:02X}, not {format:02X}", bytes[1])));
        }
        if *bytes.last().unwrap() != 0xBC {
            return Err(fail("trailer is not BC".into()));
        }
        Ok(Recovered { bytes })
    }

    /// The hash the certificate carries, and the body it covers.
    fn parts(&self) -> (&[u8], &[u8]) {
        let end = self.bytes.len();
        (&self.bytes[end - 21..end - 1], &self.bytes[1..end - 21])
    }

    fn check(&self, tail: &[&[u8]], step: &'static str) -> Result<(), Outcome> {
        let (expected, body) = self.parts();
        let mut parts: Vec<&[u8]> = vec![body];
        parts.extend_from_slice(tail);
        if sha1(&parts) != expected {
            return Err(Outcome::Failed { step, why: "SHA-1 mismatch".into() });
        }
        Ok(())
    }

    /// Modulus split between the certificate and the remainder object.
    fn modulus(&self, at: usize, length: usize, remainder: &[u8]) -> Vec<u8> {
        let leftmost = &self.bytes[at..self.bytes.len() - 21];
        if length <= leftmost.len() {
            leftmost[..length].to_vec()
        } else {
            [leftmost, remainder].concat()
        }
    }
}

pub fn authenticate(capture: &Capture) -> Outcome {
    let Some(aid) = capture.meta.iter().find(|m| m.key == "emv_aid").map(|m| m.value.clone()) else {
        return Outcome::NotApplicable("the capture has no payment application");
    };
    let rid: Vec<u8> = (0..5)
        .filter_map(|i| u8::from_str_radix(aid.get(i * 2..i * 2 + 2)?, 16).ok())
        .collect();
    if rid.len() != 5 {
        return Outcome::NotApplicable("the application identifier is too short for a RID");
    }
    let Some(index) = value(capture, 0x8F).and_then(|v| v.first().copied()) else {
        return Outcome::NotApplicable("the card gave no 8F, so it offers no offline authentication");
    };
    let Some(capk) = capk_data::find(&rid, index) else {
        return Outcome::Failed {
            step: "CA key",
            why: format!("no key for RID {} index {index:02X}", hex(&rid)),
        };
    };

    let Some(certificate) = value(capture, 0x90) else {
        return Outcome::Failed { step: "issuer certificate", why: "tag 90 absent".into() };
    };
    let Some(exponent) = value(capture, 0x9F32) else {
        return Outcome::Failed { step: "issuer certificate", why: "tag 9F32 absent".into() };
    };
    let remainder = value(capture, 0x92).unwrap_or_default();

    let issuer = match Recovered::open(&certificate, capk.exponent, capk.modulus, 0x02, "issuer certificate") {
        Ok(recovered) => recovered,
        Err(outcome) => return outcome,
    };
    if let Err(outcome) = issuer.check(&[&remainder, &exponent], "issuer certificate") {
        return outcome;
    }
    let issuer_length = issuer.bytes[13] as usize;
    let issuer_modulus = issuer.modulus(15, issuer_length, &remainder);
    if issuer_modulus.len() != issuer_length {
        return Outcome::Failed {
            step: "issuer certificate",
            why: format!("modulus is {} bytes, the header says {issuer_length}", issuer_modulus.len()),
        };
    }
    let base = Report {
        method: "SDA",
        scheme: capk.scheme,
        capk_index: index,
        issuer_modulus_bits: issuer_modulus.len() * 8,
        issuer_identifier: digits(&issuer.bytes[2..6]),
        issuer_expiry: hex(&issuer.bytes[6..8]),
        icc_modulus_bits: None,
        dac: None,
        records_authenticated: 0,
        bytes_authenticated: 0,
    };

    let stored = records(capture);

    // An SDA card signs its static data; a DDA/CDA card carries its own certificate instead.
    if let Some(signature) = value(capture, 0x93) {
        let signed = match Recovered::open(&signature, &exponent, &issuer_modulus, 0x03, "SDA") {
            Ok(recovered) => recovered,
            Err(outcome) => return outcome,
        };
        let (expected, body) = signed.parts();
        // Longest first: the AFL usually flags every record it lists.
        for count in (1..=stored.len()).rev() {
            let data = static_data(capture, &stored, count);
            if sha1(&[body, &data]) == expected {
                return Outcome::Ok(Report {
                    dac: Some(hex(&signed.bytes[3..5])),
                    records_authenticated: count,
                    bytes_authenticated: data.len(),
                    ..base
                });
            }
        }
        return Outcome::Failed {
            step: "SDA",
            why: format!("no prefix of the {} stored records reproduces the signature", stored.len()),
        };
    }

    let Some(icc_certificate) = value(capture, 0x9F46) else {
        return Outcome::Failed {
            step: "offline authentication",
            why: "the card offered neither 93 (SDA) nor 9F46 (DDA/CDA)".into(),
        };
    };
    let Some(icc_exponent) = value(capture, 0x9F47) else {
        return Outcome::Failed { step: "ICC certificate", why: "tag 9F47 absent".into() };
    };
    let icc_remainder = value(capture, 0x9F48).unwrap_or_default();
    let icc = match Recovered::open(&icc_certificate, &exponent, &issuer_modulus, 0x04, "ICC certificate") {
        Ok(recovered) => recovered,
        Err(outcome) => return outcome,
    };
    let (expected, body) = icc.parts();
    let mut matched = None;
    for count in (1..=stored.len()).rev() {
        let data = static_data(capture, &stored, count);
        if sha1(&[body, &icc_remainder, &icc_exponent, &data]) == expected {
            matched = Some((count, data.len()));
            break;
        }
    }
    let Some((count, bytes)) = matched else {
        return Outcome::Failed {
            step: "ICC certificate",
            why: format!("no prefix of the {} stored records reproduces the certificate", stored.len()),
        };
    };
    let icc_length = icc.bytes[19] as usize;
    let icc_modulus = icc.modulus(21, icc_length, &icc_remainder);
    if icc_modulus.len() != icc_length {
        return Outcome::Failed {
            step: "ICC certificate",
            why: format!("modulus is {} bytes, the header says {icc_length}", icc_modulus.len()),
        };
    }
    Outcome::Ok(Report {
        method: "chain",
        icc_modulus_bits: Some(icc_modulus.len() * 8),
        records_authenticated: count,
        bytes_authenticated: bytes,
        ..base
    })
}

/// Runs the authentication and writes the verdict into the capture's meta.
///
/// It must be called **before** `emv::redact`: redaction masks the card number inside the
/// records the certificates sign, so afterwards no signature can be reproduced. The verdict
/// is kept, the certificates are not, which is also what a saved capture should carry.
pub fn stamp(capture: &mut Capture) {
    let add = |capture: &mut Capture, key: &str, value: String| {
        capture.meta.push(Meta { key: key.to_owned(), value });
    };
    match authenticate(capture) {
        Outcome::NotApplicable(_) => {}
        Outcome::Failed { step, why } => {
            add(capture, "oda_result", "failed".into());
            add(capture, "oda_step", step.to_owned());
            add(capture, "oda_why", why);
        }
        Outcome::Ok(report) => {
            add(capture, "oda_result", "ok".into());
            add(capture, "oda_method", report.method.to_owned());
            add(capture, "oda_scheme", report.scheme.to_owned());
            add(capture, "oda_capk", format!("{:02X}", report.capk_index));
            add(capture, "oda_issuer_bits", report.issuer_modulus_bits.to_string());
            add(capture, "oda_issuer_id", report.issuer_identifier);
            add(capture, "oda_issuer_expiry", report.issuer_expiry);
            add(capture, "oda_records", report.records_authenticated.to_string());
            add(capture, "oda_bytes", report.bytes_authenticated.to_string());
            if let Some(bits) = report.icc_modulus_bits {
                add(capture, "oda_icc_bits", bits.to_string());
            }
            if let Some(dac) = report.dac {
                add(capture, "oda_dac", dac);
            }
        }
    }
}

fn meta(capture: &Capture, key: &str) -> Option<String> {
    capture.meta.iter().find(|m| m.key == key).map(|m| m.value.clone())
}

/// Rows for the card view, read from the verdict [stamp] left behind. Works on a reloaded
/// backup, where the records are already masked and the signatures no longer reproduce.
pub fn rows(capture: &Capture) -> Vec<(String, String)> {
    match meta(capture, "oda_result").as_deref() {
        Some("failed") => {
            return vec![
                ("Autenticación offline".into(), "FALLÓ".into()),
                ("Paso".into(), meta(capture, "oda_step").unwrap_or_default()),
                ("Motivo".into(), meta(capture, "oda_why").unwrap_or_default()),
            ];
        }
        Some("ok") => {
            let mut out = vec![
                (
                    "Autenticación offline".into(),
                    match meta(capture, "oda_method").as_deref() {
                        Some("SDA") => "Firma estática verificada".to_string(),
                        _ => "Cadena CA → emisor → tarjeta verificada".to_string(),
                    },
                ),
                (
                    "Clave de marca".into(),
                    format!(
                        "{} índice {}",
                        meta(capture, "oda_scheme").unwrap_or_default(),
                        meta(capture, "oda_capk").unwrap_or_default()
                    ),
                ),
                (
                    "Clave del emisor".into(),
                    format!(
                        "{} bits, id {}",
                        meta(capture, "oda_issuer_bits").unwrap_or_default(),
                        meta(capture, "oda_issuer_id").unwrap_or_default()
                    ),
                ),
                ("Vence el certificado".into(), meta(capture, "oda_issuer_expiry").unwrap_or_default()),
                (
                    "Datos autenticados".into(),
                    format!(
                        "{} registros, {} bytes",
                        meta(capture, "oda_records").unwrap_or_default(),
                        meta(capture, "oda_bytes").unwrap_or_default()
                    ),
                ),
            ];
            if let Some(bits) = meta(capture, "oda_icc_bits") {
                out.push(("Clave de la tarjeta".into(), format!("{bits} bits")));
            }
            if let Some(dac) = meta(capture, "oda_dac") {
                out.push(("Código de autenticación".into(), dac));
            }
            return out;
        }
        _ => {}
    }
    // No verdict stored: a capture read before this existed, or one that never had a chip.
    match authenticate(capture) {
        Outcome::NotApplicable(_) => Vec::new(),
        Outcome::Failed { step, why } => vec![
            ("Autenticación offline".into(), "FALLÓ".into()),
            ("Paso".into(), step.into()),
            ("Motivo".into(), why),
        ],
        Outcome::Ok(report) => {
            let mut out = vec![
                (
                    "Autenticación offline".into(),
                    match report.method {
                        "SDA" => "Firma estática verificada".into(),
                        _ => "Cadena CA → emisor → tarjeta verificada".to_string(),
                    },
                ),
                ("Clave de marca".into(), format!("{} índice {:02X}", report.scheme, report.capk_index)),
                ("Clave del emisor".into(), format!("{} bits, id {}", report.issuer_modulus_bits, report.issuer_identifier)),
                ("Vence el certificado".into(), report.issuer_expiry.clone()),
                ("Datos autenticados".into(), format!("{} registros, {} bytes", report.records_authenticated, report.bytes_authenticated)),
            ];
            if let Some(bits) = report.icc_modulus_bits {
                out.push(("Clave de la tarjeta".into(), format!("{bits} bits")));
            }
            if let Some(dac) = report.dac {
                out.push(("Código de autenticación".into(), dac));
            }
            out
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Meta;

    fn empty() -> Capture {
        Capture {
            version: 1,
            board_revision: String::new(),
            meta: Vec::new(),
            regions: Vec::new(),
            issues: Vec::new(),
            complete: true,
            raw_events: Vec::new(),
        }
    }

    #[test]
    fn a_capture_without_payment_data_is_not_a_failure() {
        assert!(matches!(authenticate(&empty()), Outcome::NotApplicable(_)));
        assert!(rows(&empty()).is_empty());
    }

    #[test]
    fn a_payment_card_without_8f_offers_no_offline_authentication() {
        let mut capture = empty();
        capture.meta.push(Meta { key: "emv_aid".into(), value: "A0000000031010".into() });
        assert!(matches!(authenticate(&capture), Outcome::NotApplicable(_)));
    }

    #[test]
    fn every_shipped_capk_has_a_sane_shape() {
        for key in capk_data::CAPKS {
            assert_eq!(key.rid.len(), 5, "{} has a bad RID", key.scheme);
            assert!(key.modulus.len() >= 96, "{} modulus too short", key.scheme);
            assert!(key.exponent == b"\x03" || key.exponent == b"\x01\x00\x01");
            assert!(capk_data::find(key.rid, key.index).is_some());
        }
    }
}
