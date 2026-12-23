//! JNI entry points for `cc.iwakura.knownfc.Core`.

use crate::present;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::path::Path;

fn answer(env: &mut JNIEnv, text: String) -> jstring {
    env.new_string(text).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// `external fun describeBackup(path: String): String`
#[no_mangle]
pub extern "system" fn Java_cc_iwakura_knownfc_Core_describeBackup<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jstring {
    let path: String = match env.get_string(&path) {
        Ok(path) => path.into(),
        Err(_) => return answer(&mut env, present::error_json("Ruta de respaldo inválida")),
    };
    let json = std::panic::catch_unwind(|| present::backup_json(Path::new(&path)))
        .unwrap_or_else(|_| present::error_json("El respaldo no se pudo interpretar"));
    answer(&mut env, json)
}

mod reader {
    use super::answer;
    use crate::isodep::Card;
    use crate::lowlevel::Low;
    use crate::{present, reading};
    use jni::objects::{JByteArray, JClass, JObject, JString, JValue};
    use jni::sys::{jboolean, jint, jstring};
    use jni::JNIEnv;
    use std::io;
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::path::PathBuf;

    /// The card behind `Core.Transceiver`: each APDU is a call back into Kotlin.
    struct Bridge<'a, 'local> {
        env: &'a mut JNIEnv<'local>,
        transceiver: &'a JObject<'local>,
    }

    impl Card for Bridge<'_, '_> {
        fn apdu(&mut self, command: &[u8]) -> io::Result<Option<Vec<u8>>> {
            let sent = self.env.byte_array_from_slice(command).map_err(io::Error::other)?;
            let called = self.env.call_method(self.transceiver, "transceive", "([B)[B", &[JValue::Object(&sent)]);
            let _ = self.env.delete_local_ref(sent);
            if self.env.exception_check().unwrap_or(true) {
                let _ = self.env.exception_clear();
                return Err(io::Error::other("the reader link failed"));
            }
            let object = called.and_then(|value| value.l()).map_err(io::Error::other)?;
            if object.is_null() {
                return Ok(None);
            }
            let reply = JByteArray::from(object);
            let bytes = self.env.convert_byte_array(&reply).map_err(io::Error::other)?;
            // The answer may hold cardholder data: do not leave a copy on the Java heap.
            let _ = self.env.set_byte_array_region(&reply, 0, &vec![0i8; bytes.len()]);
            let _ = self.env.delete_local_ref(reply);
            Ok(Some(bytes))
        }
    }

    impl Low for Bridge<'_, '_> {
        fn low(&mut self, channel: u8, payload: &[u8]) -> io::Result<Option<Vec<u8>>> {
            let sent = self.env.byte_array_from_slice(payload).map_err(io::Error::other)?;
            let called = self.env.call_method(
                self.transceiver,
                "low",
                "(I[B)[B",
                &[JValue::Int(i32::from(channel)), JValue::Object(&sent)],
            );
            let _ = self.env.delete_local_ref(sent);
            if self.env.exception_check().unwrap_or(true) {
                let _ = self.env.exception_clear();
                return Err(io::Error::other("the reader link failed"));
            }
            let object = called.and_then(|value| value.l()).map_err(io::Error::other)?;
            if object.is_null() {
                return Ok(None);
            }
            let reply = JByteArray::from(object);
            let bytes = self.env.convert_byte_array(&reply).map_err(io::Error::other)?;
            // A block of a transit card can hold a trip history: do not leave a copy behind.
            let _ = self.env.set_byte_array_region(&reply, 0, &vec![0i8; bytes.len()]);
            let _ = self.env.delete_local_ref(reply);
            Ok(Some(bytes))
        }
    }

    fn bytes(env: &mut JNIEnv, array: &JByteArray) -> Vec<u8> {
        if array.is_null() { Vec::new() } else { env.convert_byte_array(array).unwrap_or_default() }
    }

    fn finish<'local>(
        env: &mut JNIEnv<'local>,
        directory: &JString,
        read: impl FnOnce(&mut JNIEnv<'local>) -> Result<crate::model::Capture, String>,
    ) -> jstring {
        let directory: Option<String> = env.get_string(directory).ok().map(Into::into);
        let Some(directory) = directory else {
            return answer(env, present::error_json("Carpeta de respaldos inválida"));
        };
        let json = catch_unwind(AssertUnwindSafe(|| reading::outcome_json(read(env), &PathBuf::from(directory))))
            .unwrap_or_else(|_| present::error_json("La lectura no se pudo interpretar"));
        answer(env, json)
    }

    /// `external fun readContactless(type, uid, atqa, sak, ats, transceiver, backupDir, deep): String`
    #[no_mangle]
    pub extern "system" fn Java_cc_iwakura_knownfc_Core_readContactless<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        kind: jint,
        uid: JByteArray<'local>,
        atqa: JByteArray<'local>,
        sak: jint,
        ats: JByteArray<'local>,
        transceiver: JObject<'local>,
        directory: JString<'local>,
        deep: jboolean,
    ) -> jstring {
        crate::lowlevel::set_dictionary_all_sectors(deep != 0);
        let (uid, atqa, ats) = (bytes(&mut env, &uid), bytes(&mut env, &atqa), bytes(&mut env, &ats));
        finish(&mut env, &directory, |env| {
            let target = reading::Target { kind: kind as u8, uid: &uid, atqa: &atqa, sak: u8::try_from(sak).ok(), ats: &ats };
            reading::contactless(&target, &mut Bridge { env, transceiver: &transceiver })
        })
    }

    /// `external fun readContact(atr, transceiver, backupDir): String`
    #[no_mangle]
    pub extern "system" fn Java_cc_iwakura_knownfc_Core_readContact<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        atr: JByteArray<'local>,
        transceiver: JObject<'local>,
        directory: JString<'local>,
    ) -> jstring {
        let atr = bytes(&mut env, &atr);
        finish(&mut env, &directory, |env| reading::contact(&atr, &mut Bridge { env, transceiver: &transceiver }))
    }
}
