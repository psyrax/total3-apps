//! knowNFC's library modules, compiled unchanged from the desktop repository, plus what the
//! Android app needs on top: a presentation of a capture as plain sections and a JNI bridge.
//!
//! The desktop crate cannot be used as a dependency because it links GTK. Its library modules
//! do not, so they are included by path from the pinned submodule `third_party/knowNFC`;
//! build.rs checks that it has been checked out.

/// The desktop library modules. Declared inside an inline module whose directory is the desktop
/// `src/`, so each file and its submodules (`backup/json.rs`) resolve as they do there; the
/// re-export keeps their `crate::model`-style paths valid.
#[path = "../../../../third_party/knowNFC/src"]
mod desktop {
    pub mod backup;
    pub mod device;
    pub mod emv;
    pub mod explain;
    pub mod isodep;
    pub mod model;
    pub mod movilidad;
    pub mod ndef;
    pub mod protocol;
    pub mod proxmark;
    pub mod stations;
    pub mod suica;
    pub mod tripmap;
    pub mod view;
    pub mod xixei;
}
pub use desktop::*;

pub mod capk_data;
pub mod crypto;
pub mod desfire;
pub mod lowlevel;
pub mod oda;
pub mod present;
pub mod reading;
pub mod store;

#[cfg(target_os = "android")]
mod android;
