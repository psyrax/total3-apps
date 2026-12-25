# Apps

One row per app for the Clip Total 3. Apps here share one base (`tools/`, `docs/DEVICE.md`,
`shared/`); an app kept in another repository reuses it the same way.

| App | Package | Repo | Maintained by | Status |
|---|---|---|---|---|
| Sigint (knowNFC for Android) | `cc.iwakura.knownfc` | `apps/knownfc` in this repo | this repository | 2026-12-22: `0.6.5`. Reads contactless (Type A and B, DESFire without keys, MIFARE Classic with a 2,509-key dictionary, Type 2, ISO 15693), contact chip (with offline authentication), and magnetic stripe, prints receipts. Lab features: offline PIN check on the chip, raw APDU console, EMVy export, themes, dictionary option. Needs the image to admit it to the readers. |
| Wired (Wi-Fi access point) | `cc.iwakura.wired` | `apps/wired` in this repo | this repository | 2026-12-21: `0.1.2`, installed by the image as a privileged app. On/off, name, passphrase, band and QR verified on the unit; a real client browsing is not verified yet. |
| Layer (LTE cells) | `cc.iwakura.layer` | `apps/layer` in this repo | this repository | 2026-12-25: `0.1.0`. Lists the LTE cells the terminal's modem sees and follows one live. List and live view verified on the unit as an ordinary app. Searching other operators' networks needs a privileged install; the modem's search itself was measured with a shell probe. |
| POS Test | `com.clip.postest` | `~/Code/total3-backup-kit/sources/app` | firmware owner | Ships in the lab image. The only app allowed to use the readers today. Not ours. |
| EMVy Controller TPV | `cc.lab217.emvy` (lab build: `cc.lab217.emvyar`, "EMVy AR") | `apps/emvy` in this repo | Lab217 (Glitchboi-sudo) | 2026-12-22: `0.6.0`. EMV, contactless and SIM/USIM reader for the terminal: discovery, TLV explorer, CVM/AIP/ODA (bundled CAPK table, CA→issuer→card chain), flags, APDU console with mutations, NIP authorization (one offline plaintext VERIFY per application, then a deep re-read), SAM/PSAM probe, PED inventory and DUKPT operations with the loaded keys (never writes), per-AID terminal parameters, profile sweep, Calypso, NDEF Type 4 and EMVy export. Reaches the readers through the POSIL agent of [Lab Master](https://github.com/Glitchboi-sudo/lab-master) (separate repository, not included here) and `labrootd` for the SIM and the PED. |

## Starting a new app from this base

1. `tools/setup.sh` (idempotent; installs the pinned JDK and Android SDK in `~/Library`).
2. Copy the Gradle skeleton of `apps/knownfc` (wrapper, `settings.gradle.kts`, `build.gradle.kts`,
   `gradle.properties`) and change the namespace and application id.
3. `tools/build.sh <app-dir>`, `tools/install.sh -s <serial> --launch <apk>`,
   `tools/logcat.sh -s <serial> -p <package>`.
4. Read `docs/DEVICE.md` before designing anything that touches a card reader, the printer or the
   front display: those are not standard Android peripherals on this device.
