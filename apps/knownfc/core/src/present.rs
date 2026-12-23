//! A capture as a header and a list of titled sections, each with a layout the Android UI knows
//! how to draw, serialized as JSON. All wording comes from the desktop modules so both apps say the same thing.

use crate::model::Capture;
use crate::ndef::DisplayContent;
use crate::{backup, desfire, emv, explain, movilidad, ndef, suica, view};
use std::path::Path;

/// How a section's rows are laid out.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Layout {
    /// `[label, value]`: a named value, label above value.
    Fields,
    /// `[label, value]`: a short name with its size or count on the same line.
    Pairs,
    /// `[what, when, amount, balance]`: one money movement. `amount` starts with `-` for a charge.
    Ledger,
    /// `[text]`: a sentence.
    Notes,
}

impl Layout {
    fn name(self) -> &'static str {
        match self {
            Layout::Fields => "fields",
            Layout::Pairs => "pairs",
            Layout::Ledger => "ledger",
            Layout::Notes => "notes",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Section {
    pub title: String,
    pub layout: Layout,
    pub rows: Vec<Vec<String>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Card {
    pub title: String,
    /// Technology and protocol in words, such as `NFC-A · ISO 14443-A / ISO-DEP · ISO 14443-4`.
    pub subtitle: String,
    /// The identifier in spaced hex, when the capture has one.
    pub uid: Option<String>,
    pub complete: bool,
    pub sections: Vec<Section>,
}

fn section(title: &str, layout: Layout, rows: Vec<Vec<String>>) -> Option<Section> {
    (!rows.is_empty()).then(|| Section { title: title.to_owned(), layout, rows })
}

/// Every object the card answered, tag by tag, grouped by the file it came in, with the wording
/// the desktop explorer uses. Covers the payment directory, the selected application, every
/// record, each saved transaction and each GET DATA answer: a card with no transaction log still
/// shows everything it gave.
fn complete(capture: &Capture) -> Vec<Section> {
    let mut kinds: Vec<&str> = Vec::new();
    for region in &capture.regions {
        if emv::is_region(&region.kind) && !kinds.contains(&region.kind.as_str()) {
            kinds.push(&region.kind);
        }
    }
    let mut rows: Vec<Vec<String>> = Vec::new();
    for kind in kinds {
        let notes = explain::notes(&capture.regions, kind);
        if notes.is_empty() {
            continue;
        }
        let about = explain::about(kind);
        rows.push(vec![format!("▸ {}", view::region_label(kind)), if about.is_empty() { "—".to_owned() } else { about }]);
        for note in notes {
            let (name, meaning) = if note.place == "9F7F" && note.name == "Dato sin nombre conocido" {
                ("Ciclo de vida del chip (CPLC)".to_owned(),
                 format!("{} · datos de fabricación del chip (fabricante, lote y fechas), en el formato de cada fabricante", note.meaning))
            } else {
                (note.name, note.meaning)
            };
            let label = format!("{}{} · {}", "  ".repeat(usize::from(note.depth)), note.place, name);
            rows.push(vec![label, if meaning.is_empty() { "—".to_owned() } else { meaning }]);
        }
    }
    section("Datos EMV completos", Layout::Fields, rows).into_iter().collect()
}

fn pair(label: &str, value: impl Into<String>) -> Vec<String> {
    vec![label.to_owned(), value.into()]
}

/// Metadata shown in the card's header instead of the technical list.
const HEADER_KEYS: [&str; 3] = ["uid", "technology", "protocol"];

pub fn card(capture: &Capture) -> Card {
    let meta = |key: &str| capture.meta.iter().find(|m| m.key == key).map(|m| m.value.as_str());
    let mut sections = Vec::new();

    if let Some(transit) = movilidad::report(capture) {
        sections.extend(section(
            "Movimientos",
            Layout::Ledger,
            transit.movements.iter().map(|m| vec![
                format!("{} · operación {}", m.name, m.number),
                format!("{} {}", m.date_text(), m.time_text()),
                movilidad::signed_pesos(m.amount),
                format!("saldo {}", movilidad::pesos(m.balance)),
            ]).collect(),
        ));
        if !transit.movements.is_empty() {
            sections.extend(section("Sobre estos importes", Layout::Notes, vec![vec![
                "Importes en pesos, tomando la unidad de la tarjeta como centavos. La hora es la del validador; la tarjeta no indica zona horaria ni estación.".to_owned(),
            ]]));
        }
        sections.extend(section("Avisos de transporte", Layout::Notes, transit.issues.into_iter().map(|i| vec![i]).collect()));
    }

    if let Some(payment) = emv::report(capture) {
        let mut rows = vec![pair("Red", payment.network)];
        let mut optional = |label: &str, value: Option<String>| rows.extend(value.map(|v| pair(label, v)));
        optional("Producto", payment.label);
        optional("Número", payment.number);
        optional("Vence", payment.expires);
        optional("Titular", payment.holder);
        optional("País", payment.country);
        optional("Intentos de PIN", payment.pin_tries.map(|n| n.to_string()));
        optional("Transacciones iniciadas", payment.transactions.map(|n| n.to_string()));
        rows.push(pair("AID", payment.aid));
        sections.extend(section("Tarjeta de pago", Layout::Fields, rows));
        sections.extend(section(
            "Historial de la tarjeta",
            Layout::Ledger,
            payment.log.into_iter().map(|entry| vec![
                [entry.kind, entry.merchant].into_iter().flatten().collect::<Vec<_>>().join(" · "),
                [entry.date, entry.time].into_iter().flatten().collect::<Vec<_>>().join(" "),
                entry.amount.unwrap_or_default(),
                entry.outcome.unwrap_or_default().to_owned(),
            ]).collect(),
        ));
    }

    sections.extend(complete(capture));

    if let Some(transit) = suica::report(capture) {
        let mut rows = Vec::new();
        rows.extend(transit.balance.map(|yen| pair("Saldo", suica::yen(i32::from(yen)))));
        rows.push(pair("Operaciones guardadas", transit.history.len().to_string()));
        rows.push(pair("Pasos por torniquete", transit.gates.len().to_string()));
        sections.extend(section("Suica", Layout::Fields, rows));
        sections.extend(section("Avisos", Layout::Notes, transit.warnings.into_iter().map(|w| vec![w]).collect()));
    }

    let chip = desfire::report(capture);
    if let Some(chip) = &chip {
        let mut rows = vec![pair("Chip", chip.chip.clone())];
        rows.extend(chip.storage.clone().map(|v| pair("Memoria", v)));
        rows.extend(chip.free.clone().map(|v| pair("Memoria libre", v)));
        rows.extend(chip.made.clone().map(|v| pair("Fabricado", v)));
        match &chip.applications {
            Some(applications) => rows.push(pair("Aplicaciones", applications.len().to_string())),
            None => rows.push(pair("Aplicaciones", "la tarjeta no deja listarlas")),
        }
        sections.extend(section("Chip", Layout::Fields, rows));
        for application in chip.applications.iter().flatten() {
            let mut rows = Vec::new();
            rows.extend(application.keys.clone().map(|v| pair("Llaves", v)));
            match &application.files {
                None => rows.push(pair("Archivos", "la tarjeta no deja listarlos sin llave")),
                Some(files) if files.is_empty() => rows.push(pair("Archivos", "ninguno")),
                Some(files) => for file in files {
                    let described = file.description.clone().unwrap_or_else(|| "la tarjeta no lo describe sin llave".to_owned());
                    rows.push(pair(&format!("Archivo {:02X}", file.number), described));
                    if let Some(content) = &file.content {
                        let shown = &content[..content.len().min(64)];
                        let more = if content.len() > shown.len() { format!(" … ({} B)", content.len()) } else { String::new() };
                        rows.push(pair(&format!("Contenido del archivo {:02X}", file.number), format!("{}{more}", view::spaced_hex(&crate::xixei::hex(shown)))));
                    }
                },
            }
            let aid = application.aid;
            sections.extend(section(&format!("Aplicación {:02X}{:02X}{:02X}", aid[0], aid[1], aid[2]), Layout::Fields, rows));
        }
        let mut notes = Vec::new();
        notes.extend(chip.system.as_ref().map(|system| vec![system.basis.to_owned()]));
        if chip.protected() {
            notes.push(vec!["Saldo, títulos y viajes están en archivos que solo se abren con las llaves del emisor. Sigint no las tiene y no intenta autenticarse; aquí se ve lo que la tarjeta deja leer a cualquiera.".to_owned()]);
        }
        sections.extend(section("Sobre esta tarjeta", Layout::Notes, notes));
    }

    let records = ndef::decode_capture_ndef(capture);
    sections.extend(section(
        "Contenido",
        Layout::Fields,
        records.iter().map(|record| match &record.content {
            DisplayContent::Text { language, text } => pair(&format!("Texto ({language})"), text.clone()),
            DisplayContent::Uri(uri) => pair("Enlace", uri.clone()),
            DisplayContent::Mime { media_type, payload } => pair(media_type, format!("{} bytes", payload.len())),
            DisplayContent::Raw => pair("Registro sin interpretar", format!("{} bytes", record.raw.len())),
        }).collect(),
    ));

    sections.extend(section(
        "Lo que no se pudo leer",
        Layout::Notes,
        // A DESFire card was read in its own language: that it is not an NDEF tag is not a failure.
        capture.issues.iter()
            .filter(|issue| !(chip.is_some() && issue.code == "UNSUPPORTED" && matches!(issue.kind.as_str(), "T4_FILE" | "NDEF")))
            .map(|issue| vec![view::issue_text(issue)]).collect(),
    ));

    sections.extend(section(
        "Datos técnicos",
        Layout::Fields,
        capture.meta.iter().filter(|m| !HEADER_KEYS.contains(&m.key.as_str()) && !m.key.starts_with("desfire_") && !(chip.is_some() && m.key.starts_with("ndef_")))
            .map(|m| vec![view::meta_label(&m.key), view::meta_value(&m.key, &m.value)]).collect(),
    ));

    let mut sizes: Vec<(String, usize)> = Vec::new();
    for region in &capture.regions {
        let label = view::region_label(&region.kind);
        match sizes.iter_mut().find(|(known, _)| *known == label) {
            Some((_, size)) => *size += region.bytes.len(),
            None => sizes.push((label, region.bytes.len())),
        }
    }
    sections.extend(section(
        "Memoria leída",
        Layout::Pairs,
        sizes.into_iter().map(|(label, size)| vec![label, format!("{size} B")]).collect(),
    ));

    let subtitle: Vec<String> = ["technology", "protocol"].into_iter()
        .filter_map(|key| meta(key).map(|value| view::meta_value(key, value))).collect();
    Card {
        title: match &chip {
            // The desktop title knows the systems it decodes; a card it only names by protocol is named by its chip.
            Some(chip) if movilidad::report(capture).is_none() && emv::report(capture).is_none() => chip.title(),
            _ => view::card_title(capture),
        },
        subtitle: subtitle.join("  /  "),
        uid: meta("uid").map(view::spaced_hex),
        complete: capture.complete,
        sections,
    }
}

pub(crate) fn quote(text: &str, out: &mut String) {
    out.push('"');
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
}

impl Card {
    pub fn to_json(&self) -> String {
        let mut out = String::from("{\"title\":");
        quote(&self.title, &mut out);
        out.push_str(",\"subtitle\":");
        quote(&self.subtitle, &mut out);
        if let Some(uid) = &self.uid {
            out.push_str(",\"uid\":");
            quote(uid, &mut out);
        }
        out.push_str(&format!(",\"complete\":{},\"sections\":[", self.complete));
        for (i, section) in self.sections.iter().enumerate() {
            if i > 0 { out.push(','); }
            out.push_str("{\"title\":");
            quote(&section.title, &mut out);
            out.push_str(&format!(",\"layout\":\"{}\",\"rows\":[", section.layout.name()));
            for (j, row) in section.rows.iter().enumerate() {
                if j > 0 { out.push(','); }
                out.push('[');
                for (k, cell) in row.iter().enumerate() {
                    if k > 0 { out.push(','); }
                    quote(cell, &mut out);
                }
                out.push(']');
            }
            out.push_str("]}");
        }
        out.push_str("]}");
        out
    }
}

/// `{"error": "..."}` with the desktop's Spanish wording.
pub fn error_json(message: &str) -> String {
    let mut out = String::from("{\"error\":");
    quote(message, &mut out);
    out.push('}');
    out
}

/// The card stored in a backup file as JSON, or an error object. Never panics on bad input.
pub fn backup_json(path: &Path) -> String {
    match backup::load_capture(path) {
        Ok(capture) => card(&capture).to_json(),
        Err(error) => error_json(&error.to_string()),
    }
}

/// The card just read, with where its backup was saved (`"saved"`) or why it was not (`"save_error"`).
pub fn reading_json(capture: &Capture, saved: Result<&str, &str>) -> String {
    let mut out = card(capture).to_json();
    out.pop(); // the closing brace
    let (key, value) = match saved {
        Ok(path) => ("saved", path),
        Err(reason) => ("save_error", reason),
    };
    out.push_str(&format!(",\"{key}\":"));
    quote(value, &mut out);
    out.push('}');
    out
}
