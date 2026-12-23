//! Runs offline data authentication over saved captures, without a reader:
//!   cargo run --example oda -- <backup.json> [more.json ...]
//!
//! Prints no cardholder data: only which keys were used and whether the chain held.
use knownfc_core::backup::load_capture;
use knownfc_core::oda::{self, Outcome};
use std::path::PathBuf;

fn main() {
    let paths: Vec<PathBuf> = std::env::args().skip(1).map(PathBuf::from).collect();
    if paths.is_empty() {
        eprintln!("usage: oda <backup.json> [more.json ...]");
        std::process::exit(2);
    }
    let (mut ok, mut failed, mut skipped) = (0, 0, 0);
    for path in paths {
        let name = path.file_name().unwrap_or_default().to_string_lossy().into_owned();
        let capture = match load_capture(&path) {
            Ok(capture) => capture,
            Err(error) => {
                println!("{name}: no se pudo leer ({error:?})");
                skipped += 1;
                continue;
            }
        };
        match oda::authenticate(&capture) {
            Outcome::NotApplicable(why) => {
                println!("{name}: sin autenticación offline ({why})");
                skipped += 1;
            }
            Outcome::Failed { step, why } => {
                println!("{name}: FALLÓ en {step}: {why}");
                failed += 1;
            }
            Outcome::Ok(report) => {
                ok += 1;
                println!("{name}: OK");
                for (label, value) in oda::rows(&capture) {
                    println!("    {label}: {value}");
                }
                let _ = report;
            }
        }
    }
    println!("\n{ok} verificadas, {failed} fallidas, {skipped} sin datos");
}
