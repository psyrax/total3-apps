# Sigint: knowNFC for Android (Clip Total 3)

<img src="../../docs/icons/sigint.png" width="96" alt="Sigint icon">

Android version of knowNFC (the desktop app in `~/Code/knowNFC`), built for one device: the Clip
Total 3 (Kozen K1352) running AOSP 15. See `../../docs/DEVICE.md` for what that device offers.

## Screens

All four are from the device itself. The card is a made-up one the app's self-test generates
(`--ez selftest true`); no real card appears in these images.

<p>
  <img src="../../docs/screenshots/home.png" width="200" alt="Home: reader status and the scan button">
  <img src="../../docs/screenshots/scan.png" width="200" alt="Scan view while the reader waits for a card">
  <img src="../../docs/screenshots/card.png" width="200" alt="A read card: payment details with the number truncated">
  <img src="../../docs/screenshots/receipt.png" width="200" alt="Receipt preview before printing">
</p>

## Status (2026-12-21)

Version `0.6.2`. The app is shown on the device as **Sigint** (user request, 2026-12-20); the package id stays `cc.iwakura.knownfc` because the system image will admit the app by that id.

- Opens knowNFC backups (and `nfcprobe` FeliCa dumps) and shows the same reports as the desktop
  app. The decoding is the desktop's Rust code, built as a native library (`core/`).
- Reads a card with the device's own readers (the system image must admit the app; see
  `../../docs/DEVICE.md`, `../../docs/signing/README.md`):
  - SCAN first checks the contact slot; with a chip inserted it reads the chip, otherwise it
    waits up to 30 s for a contactless card.
  - The reading is the desktop's `isodep::read` (NDEF Type 4, Movilidad Integrada, payment
    applications without opening a transaction), driven from Rust; each APDU is a JNI call back
    into Kotlin, which sends it through `shared/posil`.
  - The readers work at APDU level only, so a MIFARE Classic or a Type 2 tag yields its identity
    and a partial capture. FeliCa is not offered by the reader's documented commands.
  - Card numbers are truncated (first 6, last 4) by the desktop's `emv::redact` inside the core,
    before anything is returned, shown or saved. Answers are never logged, and the arrays that
    carried them are zeroed.
  - Every read is saved as a knowNFC backup in the app's `backups/` folder.
- Reads a magnetic stripe ("LEER BANDA") and shows the network, the truncated number, a
  check-digit flag and which tracks came. A swipe is never saved, and nothing of the track is
  logged; name and expiry are reported as "present, hidden".
- Verified on the unit on 2026-12-20: contactless Type A and Type B, contact chip, magnetic
  stripe, printing and the front display.
- Without access to the reader the scan view runs as a labelled demonstration.
- SAM/PSAM (2026-12-21): the **SAM / PSAM** screen probes sockets 1..4 (SELECT_SLOT + DETECT +
  OPEN for the ATR) and sends no APDU; the APDU console adds targets **SAM 1..4** for raw
  administration (deliberately outside the card APDU gate; a write can change keys or state).
  On the lab unit slots 1 and 2 detect a card but ICC_OPEN returns 0xF7C4, slot 3/4 0xF7CB.

The look follows the desktop's "Pulso" palette with hard edges: cut-corner plates, a grid
backdrop and the Chakra Petch typeface (bundled, SIL OFL 1.1, `licenses/ChakraPetch-OFL.txt`).
The core hands the UI typed sections (`fields`, `pairs`, `ledger`, `notes`), so money movements
are rows, not fixed-width text.

## Layout

- `app/`: Kotlin UI (`MainActivity`), look (`Pulso`), reader access check (`Reader`), JNI declarations (`Core`).
- `core/`: Rust crate `knownfc-core`. It compiles knowNFC's library modules from the submodule
  `third_party/knowNFC` (`git submodule update --init`), without modifying them. `src/present.rs` turns a capture into sections; `src/reading.rs` reads a card through any
  APDU channel (and adapts a contact chip's directory); `src/android.rs` is the JNI bridge.

## Build and run

```
tools/setup.sh                                  # once, from the repo root; rustup must be installed
tools/build.sh apps/knownfc                     # also cross-compiles core/ for arm64
tools/install.sh -s <serial> --launch apps/knownfc/app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d | grep knownfc
```

Try it without a reader:

```
(cd apps/knownfc/core && cargo test && cargo run --example synthetic_backups -- ../../../data/synthetic)
adb -s <serial> push data/synthetic/. /sdcard/Android/data/cc.iwakura.knownfc/files/backups/
# the whole reading path (JNI callback, redaction, saving) with a made-up chip, on the device:
adb -s <serial> shell am start -n cc.iwakura.knownfc/.MainActivity --ez selftest true
adb -s <serial> logcat -d | grep "knownfc.*selftest"
```

Pinned: Gradle 9.9.4 (wrapper, with distribution checksum), Android Gradle Plugin 9.5.3,
`compileSdk` 36, build-tools 36.0.0, `minSdk`/`targetSdk` 35, JDK 21, NDK 27.3.13750724,
Rust 1.100.1. Builds are signed with the stable key when it is present on the machine.

## Lab features (0.6.0)

Sigint is a lab tool for cards you own. Since 0.6.0 it does more than read, and some of it can
change a card's state. Contributed by @Glitchboi-sudo.

- **One scan button.** Reads the chip if a card is in the slot; otherwise watches the contactless
  reader and the stripe reader together and follows whichever answers first.
- **Chip + NIP.** After a chip read, a PIN typed in the app is sent to the card as an offline
  plaintext VERIFY (`00 20 00 80 08 <block>`). **Every wrong attempt uses up the card's PIN try
  counter; at zero the card's offline PIN is blocked.** The PIN is not stored or logged. The
  shared reader code still refuses every other PIN command, and this one unless the caller opts in.
- **APDU console.** Sends raw commands to the chip or the contactless card, with presets and a
  generator of variations of a command. Some commands change the card: GET PROCESSING OPTIONS
  starts a transaction and advances the card's counter. PIN commands and GENERATE AC stay refused.
- **EMVy export.** Writes a project for EMVy Controller under
  `Android/data/cc.iwakura.knownfc/files/emvy/`. **These files hold the full card number, track 2
  equivalent data, expiry and cardholder name, and the raw answers.** Treat them like the card
  itself; never commit them.
- Themes, and deleting one backup or all of them.

Verified on the unit after the merge: self-test, a scan with no card (both readers opened, clean
error after 25 s), and the console and options screens opening. The PIN check, the console
against a card and the export were tested by their author, not re-tested here.

## MIFARE DESFire cards (0.6.2)

A card that answers to select as a DESFire chip is asked in DESFire's own commands, without keys:
chip generation, memory size and free memory, week of manufacture, the applications, each
application's keys (number and kind), its files with their size and access rules, and the content
of the files the issuer left free to read (up to 512 bytes each). Nothing authenticates and
nothing is written; a file behind a key is described, never read.

A card whose only application is `000001` with backup files 00 to 07 is titled "Tarjeta
Transporte Público · Madrid": that is the layout measured on a card of Madrid's transport
consortium (DESFire EV1 4K, six 3DES keys, twelve files, all enciphered behind keys). With the
same number but its files hidden the title says "(probable)"; with another layout the card is
named by its chip. Balance, tickets and trips of that card need the issuer's keys, so they are
not shown, and the screen says why.

Verified with synthetic cards in `core/tests/reading.rs` and, on the unit, with a real Madrid
card (28 commands, about 3 s). A DESFire card with free-to-read files has not been tried on the
unit.
