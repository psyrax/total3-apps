# EMVy Controller for the Clip Total 3 (TPV)

Android reader version of EMVy Controller for the terminal: **EMV** (contact chip, contactless,
magnetic stripe), non-EMV NFC (**Calypso / CDMX mobility card**, **NDEF Type 4**) and **SIM/USIM**
(the phone's SIM through the root helper, or a SIM placed in the contact card slot). Application
discovery, full TLV explorer, security assessment, flag search with custom patterns, APDU console
with presets and mutations, chip + NIP, SAM/PSAM probe, EMVy project export and a settings screen
that customises the terminal profile, AIDs, presets, patterns and CA public keys. Since 0.6.0 it
is built as **EMVy AR** (package `cc.lab217.emvyar`, its own id so it installs next to EMVy
Controller 0.3.0 on the lab terminal) and adds the PED screen, the bundled CAPK table with full
certificate-chain checks, the per-AID terminal parameters and the terminal-profile sweep. No card
emulation and no transaction: it reads. "Authorize with NIP" (one offline plaintext VERIFY per
application, then a deep re-read of the application) is the only elevation and stays read-only.

## Icon

The launcher icon is the **original EMVy mark** from `EMVy_Controller/emvy/gui/assets/logo.svg`
(7 paths copied verbatim into `res/drawable/ic_launcher_foreground.xml`, no redrawing), tinted with
the house accent `#FF8A3C` on `#0B0B0B` — the same way the desktop recolours the same SVG with its
`ACCENT`. The vector is scaled so the mark (56–60 dp wide, 2.8:1) fits inside the 66 dp safe zone of
the adaptive icon; the `<monochrome>` layer is the same drawable (the Supernova launcher themes
icons from it).

## How it reaches the readers

The system image admits only `com.clip.postest`, `cc.iwakura.knownfc` and `cc.lab217.labmaster`
to `posrelay` (docs/DEVICE.md). This app is an ordinary `untrusted_app`, so the card session lives
in **Lab Master's POSIL agent** on `127.0.0.1:9091` (`cardopen` / `cardapdu` / `cardclose`). Lab
Master is a separate project kept in its own repository,
[Glitchboi-sudo/lab-master](https://github.com/Glitchboi-sudo/lab-master); it is not vendored here
(1.4.0 or newer is needed for `allow_pin` on contactless sessions; tested with 1.5.0 and 1.6.0,
which adds the `ped` op the PED screen uses). The card
gate (`Apdu.refusal`: PIN, INTERNAL AUTHENTICATE and GENERATE AC never reach a payment card;
offline plaintext VERIFY only with `allow_pin`) is enforced in the agent and mirrored in the
app.

Open **Lab Master** and turn on its **Agente** quick-settings tile (or the AGENTE toggle). The home
screen shows the bridge as `activo` / `sin respuesta`.

For the **SIM** the chain is longer: agent op `sim {cmd}` → `labrootd` (root, `127.0.0.1:9092`,
started as root with `cd /data/local/tmp/lab && ./labrootd`) → `SimHelper` run by `app_process`
as root.

## Screens

- **Home**: bridge state, `LEER TARJETA`, `SIM / USIM`, `CONSOLA APDU`, `CAPTURAS`, `SAM / PSAM`,
  `CONFIGURACIÓN`.
- **LEER TARJETA**: contact chip first (instant); if the slot is empty, one 25 s window for a
  contactless card or a swipe at the same time (the agent's `cardopen auto`).
- **Card**: summary (PAN in full on the device; the printed receipt is masked), one block per
  application (label, AID, origin, AIP decoded, AFL, records, GET DATA), **Datos EMV completos**
  (every TLV of PPSE/FCI/GPO/records/GET DATA with the tag dictionary and rich interpretations:
  amounts, dates, TTQ/AIP/AUC flags, CVM list, log DOL), **TRANSPORTE / CALYPSO** (serial, SV
  balance, last reload/debit with date and time, load/debit logs decoded, blocked files with SW,
  event-log candidate timestamps), **NDEF / NFC FORUM** (capability container, URI/Text/MIME
  records, raw message), **Seguridad** (AIP/AUC/TTQ, CVM + risks, ODA inventory + weak-key
  heuristic + service-code downgrade check, issuer-certificate verification when a CA key is
  configured), **Movimientos** (transaction log per the 9F4F DOL), **FLAGS** (built-in patterns +
  the user's own regexes). Actions: `VERIFICAR NIP` (chip reads), `IMPRIMIR RESUMEN`. A chip card
  with no EMV applications offers `LEER COMO SIM` (a SIM placed in the chip slot is read there).
- **SIM / USIM**:
  - `LEER SIM (INFO + FICHEROS)`: `sim dump` through the agent/rootd helper — state, ICCID, IMSI,
    phone number, operator/country, UICC cards/subscriptions (TelephonyManager) and the curated
    USIM files (EF_LI, EF_IMSI, EF_HPPLMN, EF_UST, EF_ADN/FDN, EF_SMS, EF_MSISDN, EF_SMSP/SMSS,
    EF_SPN, EF_SPDI, EF_SDN, EF_PLMNwAcT/OPLMNwAcT/HPLMNwAcT, EF_ACC, EF_FPLMN, EF_LOCI, EF_AD,
    EF_ICCID, EF_DIR) with swap-BCD decoders (ICCID, IMSI with parity digit, MSISDN/ADN numbers,
    LOCI TMSI/LAI/LAC, PLMN lists, language list, GSM 7-bit SPN). The dump is saved to `sim/`.
  - `LEER SIM EN RANURA DE CHIP (Chip & NIP)`: reads a **SIM placed in the contact card slot** —
    the same reader Chip + NIP uses — over the card bridge: SELECT MF / EF_ICCID, SELECT ADF USIM
    (full AID, short prefix, or DF_GSM 7F20 for 2G SIMs), the same curated files, READ BINARY /
    READ RECORD with FCP size, and the AID probes. Same decoders and rendering as above.
  - `INFO`, `AIDs DE LA SIM` (USIM/ISIM/CSIM/ISD probes), `LEER EF` (any FID), `ENVIAR APDU USIM`
    (raw console on the USIM logical channel, e.g. `00A4000C027FFF`, `00B0000009`).
- **CONSOLA APDU**: destinations CHIP / NFC / SAM 1..4, hex field, presets (built-in + the user's),
  mutation generator (CLA/INS/P1/P2/Le sweep + 12 random, refused commands dropped), batch send,
  `EXPORTAR SESIÓN`.
- **SAM / PSAM**: probe slots 1..4 (SELECT_SLOT + DETECT + OPEN → ATR). On the lab unit both slots
  detect but the SP answers 0xF7C4 (no SAM fitted; the probe's DETECT is a false positive).
- **AUTORIZAR CON NIP** (card screen, chip or contactless): PIN pad (4 digits) → the card is
  presented again (chip first, else the 25 s contactless window) and, for each application the
  card advertised, ONE offline plaintext VERIFY `00 20 00 80 08 <ISO 9564-1 format 2 block>` is
  sent on the same session (`allow_pin`). On `9000` the application is re-read in depth: GPO,
  AFL records **plus** the full record sweep (SFI 1..31 × 16), GET DATA with the extended tag
  list (`9F4C 9F45 9F65 9F69 9F6D 9F70 9F71 9F75..9F79`), the transaction log and GET CHALLENGE;
  the result is merged with the previous capture (records and data objects unioned) and saved as
  a new capture. A wrong NIP (`63Cx`, showing the tries left) or a blocked PIN (`6983`) stops the
  flow at once: every failure burns a try, 3 failures block the PIN. CHANGE/RESET of the PIN,
  INTERNAL AUTHENTICATE and GENERATE AC stay refused by the card gate. The PIN only travels to
  the card; it is never logged or kept and the buffers are zeroed after the exchange.
  The APDU console has the matching explicit toggle **PERMITIR VERIFY NIP en claro** (only the
  plaintext VERIFY shape is let through; other PIN/cryptogram commands are still refused).
- **CAPTURAS**: every read is saved and can be reopened from the list (Calypso and NDEF views are
  rebuilt from the capture's blobs).
- **CONFIGURACIÓN** (stored in SharedPreferences as JSON; pure round trip unit-tested):
  - toggles: AID sweep, record sweep outside the AFL (SFI 1..31 × 16), GET DATA sweep,
    transaction log, Calypso, NDEF;
  - **terminal profile** editor: one `TAG = HEX` per line (`9A`/`9F21`/`9F37` = `AUTO` for live
    date/time/random UN; every tag of the GPO PDOL, GPO/CDOL values, TTQ, capabilities, merchant,
    MCC, terminal id, IFD serial, sequence…); overrides `Emv.defaultProfile()`;
  - custom **AIDs** (`HEX = Nombre`, added to the sweep; GlobalPlatform ISD stays excluded);
  - custom **APDU presets** (`NOMBRE = HEX`, appended to the console strip);
  - custom **flag regexes** (searched in addition to the built-in ones);
  - **CA public keys for ODA** (`RID INDICE MODULO_HEX EXPONENTE [etiqueta]`): the issuer
    certificate (tag 90/9F32/92, index 8F) is recovered and hash-checked against the key;
  - project info, delete captures, about. `RESTABLECER` returns to factory values.

## Discovery order (important)

1. PPSE (kept as a blob), then PSE directory — the applications the card advertises.
2. Each discovered application: SELECT → GPO (PDOL from the terminal profile, default 1.00 MXN,
   TTQ 36000000) → READ RECORD by AFL → optional record sweep → GET DATA sweep (9F36 ATC, 9F13,
   9F17, 9F4F, 9F4D, 9F50, 9F51, 9F52, 9F5C, 9F6E, 9F7F CPLC, 0101, 0102, BF0C) → transaction log.
3. Public AID dictionary (+ the user's AIDs) for whatever was not listed, **excluding
   GlobalPlatform card manager / ISD** (`A00000000101`, `A0000001510000`): on JCOP cards selecting
   the ISD leaves it selected until the card is reset and every later SELECT returns 6A82.
4. Non-EMV NFC: Calypso (`1TIC.ICA`, `0ETP.ICA`, `3MTR.ICA`; record sweeps by SFI, SV Get
   `00 7C 00 09 1E` / `00 7C 00 07 21`) and NDEF Type 4 (`D2760000850101`, CC file E103, NDEF
   file, NLEN + chunks). Everything read is stored as `CALYPSO:…` / `NDEF:…` blobs.

## Export to EMVy Controller (desktop)

`Android/data/cc.lab217.emvy/files/emvy/emvy-tpv/`:

- `project.json` — manifest (name `emvy-tpv`, reader `Clip_Total_3`).
- `captures/<stamp>-<uid|atr>.json` — EMVy `CardDump` (`atr, atr_info, reader, applications[],
  blobs[]`; per app `aid, label, scheme, source, aip, afl, cardholder, records, get_data`;
  `via`/`uid`/`atqa`/`atqb`/`ats` live inside `atr_info`). Loads with
  `emvy.session.model.CardDump.from_json`; `tlvs_from_dump` and `analyze.assess` work on it.
  Calypso/NDEF/SIM data ride as blobs and are re-decoded by the app itself.
- `sessions/<sid>.json` — EMVy `LogSession` (8-hex sid, exchanges, t_ms, notes).
- `sessions/sessions.hexlog` — PC/SC style lines `<ms>  C/R  [<sid>]  <hex>`.
- `sim/<stamp>-sim.json` — raw SIM dump JSON from the helper.

Pull with `adb pull /sdcard/Android/data/cc.lab217.emvy/files/emvy/emvy-tpv`.

## Limits

- Read-only: no card emulation, no GENERATE AC, no INTERNAL AUTHENTICATE (DDA/CDA), no terminal
  fuzzing, no card writing, no SIM writing (no PIN/PUK handling: the SIM must be unlocked). The
  only card command that changes state is the offline plaintext VERIFY (a wrong try is consumed).
- The readers work at APDU level: non-ISO-DEP cards (MIFARE Classic, Type 2, FeliCa) are detected
  but not decoded.
- GPO failures are reported as-is: the CTF card used for testing answers PPSE/SELECT/GET DATA but
  rejects the GPO with 6985, so its records are not readable through a standard GPO.
- Calypso: free-read surface only (saldo, logs, ticketing files); `3MTR/0003` needs a secure
  session (operator SAM). The 2010 event log has no public layout: raw hex + candidate timestamps.
- SIM via rootd needs `labrootd` running and `simhelper.jar` installed; after reboot start it again
  (`cd /data/local/tmp/lab && ./labrootd`). The SIM screen's chip-slot reader needs a card in the chip slot that powers up
  (on the lab unit the slot currently answers ICC_OPEN 0xF7C4).
- Verified on the lab unit (2026-12-21): no-card path, SAM probe, console (SAM open error),
  contactless Type B card without EMV AIDs, contact JCOP chip (every SELECT 6A81), the CTF
  contactless card (PPSE two apps, FCI label, GPO 6985, GET DATA 9F36/9F13/9F17, AID sweep without
  ISD); SIM via rootd (info + 16 files + 2 MF + 5 AIDs); settings save/restore; new launcher icon.
  The complete EMV data path (GPO ok → AFL records → cardholder data → log) is covered by JVM tests
  with a scripted card; Calypso/NDEF/SIM-chip decoders are covered by JVM tests with real reference
  values / scripted cards; a physical Calypso or NDEF tag read and a GPO-accepting payment card are
  still pending.

## Build and test

```
source tools/env.sh                     # or export JAVA_HOME / ANDROID_HOME as in the repo docs
tools/build.sh apps/emvy                # assembleDebug
cd apps/emvy && ./gradlew --no-daemon testDebugUnitTest   # 26 JVM tests (CoreTest 13 + ExtraTest 13)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Layout: `app/src/main/java/cc/lab217/emvy/` — `Hex`, `Tags`, `Tlv`, `Apdu` (transceiver + card
gate), `Aids`, `Track`, `Bits`/`Cvm`/`Oda`/`Analyze`, `Search`, `Emv` (flow), `Calypso`, `Ndef`,
`Sim` (decoders) + `SimChip` (contact-slot SIM reader), `Auth` (NIP authorization and deep
re-read), `Settings`, `Model` (CardDump), `Agent`,
`Reader` (scan/console/PIN/SAM/receipt/SIM-via-chip), `Store` (EMVy project),
`ApduMutations`, `MainActivity` (UI). Tests in `app/src/test/.../CoreTest.kt` and `ExtraTest.kt`.

The look follows the house palette: near black, cream text, one orange accent, hard edges, Chakra
Petch (SIL OFL 1.1, `licenses/ChakraPetch-OFL.txt`).


## Status (2026-12-22) · 0.6.0 (EMVy AR lab build)

- **Own package id**: `cc.lab217.emvyar`, label **EMVy AR**; the 0.3.0 build stays as EMVy
  Controller (`cc.lab217.emvy`), so both can be installed on the terminal.
- **Home**: tiles grouped by LECTURA / HERRAMIENTAS / TERMINAL, with the Lab Master bridge state.
- **PED · LLAVES** (`PED · LLAVES` tile, `Ped.kt`): inventory of the keys the secure processor
  has loaded (key types and indices, KCV, KSN per DUKPT group), random, and operations with the
  loaded DUKPT keys — MAC DUKPT (133), DUKPT DES (141) with group/type/mode/IV/data — plus a raw
  POSIL console. It goes through the agent's `ped` op → `labrootd` → `/dev/socket/posild`
  (posrelay refuses PED ids for apps). **Read/use only**: no write, erase or key-management op
  is exposed; DUKPT consumes a KSN step, returned in the answer. Measured on the unit: TIK 7/1
  and DUKPT group 1 loaded; PED_CALC_DES needs a TLK that is not loaded (0xFED2).
- **Offline data authentication** (`Oda.kt`, `Capk.kt`): the app ships the scheme CA public keys
  (CAPK) extracted from the stock payment app's tables, every entry checked against its
  published SHA-1; a key typed in CONFIGURACIÓN still wins. With an application in hand the
  check is the whole chain CA → issuer → card (`Oda.verifyChain`: issuer key recovery and
  signature, ICC key, SSAD), otherwise the single issuer-certificate check. The static data to
  authenticate is built from the AFL (`offlineAuth` record counts) as Book 2 describes.
- **Terminal parameters per AID** (`AidParams.kt`): the profile an acquirer configures for each
  AID (taken from the stock tables) is used to build the GPO, so the card answers what it
  answers to a real terminal instead of a generic profile.
- **Terminal-profile sweep** (`Sweep.kt`): reads one AID several times, each with a different
  terminal profile (no PIN pad, contactless CVM limit, TTQ, …), and reports what changed in the
  AFL, CVM list and records. Same commands as a normal read.
- Measured on the unit: EMVy AR 0.6.0 installed next to EMVy Controller; PED inventory,
  MAC DUKPT and DUKPT DES through the agent; CAPK-based ODA on a real payment card.
