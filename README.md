# total3-apps

Android apps for a Clip Total 3 terminal (Kozen K1352, MT6768) running AOSP 15.

**Want to run them on your own unit?** Read [`docs/INSTALL.md`](docs/INSTALL.md) first: the apps
need a device image built to admit them, not just an APK.

## Screens

All four are from the device itself. The card is a made-up one the app's self-test generates
(`--ez selftest true`); no real card appears in these images.

<p>
  <img src="docs/screenshots/home.png" width="200" alt="Home: reader status and the scan button">
  <img src="docs/screenshots/scan.png" width="200" alt="Scan view while the reader waits for a card">
  <img src="docs/screenshots/card.png" width="200" alt="A read card: payment details with the number truncated">
  <img src="docs/screenshots/receipt.png" width="200" alt="Receipt preview before printing">
</p>

- `apps/knownfc/`: Sigint, knowNFC for Android: reads and decodes cards with the terminal's readers.
- `apps/wired/`: Wired, the terminal as a Wi-Fi access point.
- `apps/layer/`: Layer, the LTE cells the terminal's modem sees, with a live signal view.
- `apps/emvy/`: EMVy Controller TPV, an EMV, contactless and SIM reader for the terminal. It
  reaches the readers through the POSIL agent of
  [Lab Master](https://github.com/Glitchboi-sudo/lab-master), a separate repository: the agent
  and its `labrootd` helper are not included here.
- `third_party/knowNFC`: the desktop app whose decoders Sigint compiles, pinned as a submodule.
- `docs/DEVICE.md`: measured facts about the device. Read it first: the card readers are not
  standard Android NFC.
- `docs/icons/`: the apps' adaptive icons as SVG (background, foreground, monochrome); the
  drawables in each app are generated from them with `tools/svg-to-vector.py`.
- `docs/signing/`: the signing identity shared by apps that need the card readers.
- `docs/APPS.md`: app index, status, and how to start a new app from this base.
- `tools/`: idempotent scripts shared by every app.
- `shared/`: modules reused across apps. Today: `posil`, the client for the card readers, the
  printer and the front display.

## Tools

| Script | What it does |
|---|---|
| `tools/setup.sh [--dry-run]` | Installs the pinned JDK (`~/Library/Java/JavaVirtualMachines`) and Android SDK (`~/Library/Android/sdk`), verifying checksums. Accepts the Android SDK licenses. |
| `source tools/env.sh` | Exports `JAVA_HOME`, `ANDROID_HOME` and `PATH` for the pinned toolchain. |
| `tools/build.sh <app-dir> [gradle args]` | Runs the app's Gradle wrapper (default `assembleDebug`). |
| `tools/build-rust.sh <crate-dir> <jniLibs-dir>` | Cross-compiles a Rust `cdylib` for arm64 with the pinned NDK. |
| `tools/install.sh -s <serial> [--launch] [--dry-run] <apk>` | Installs on one device, printing who is in the foreground first. Never uninstalls. |
| `tools/export-public.sh <dir> \| --dry-run` | Writes a publishable copy of the repository, without house-internal files or history. Publishes nothing. |
| `tools/svg-to-vector.py <svg> <xml>` | Converts a simple SVG (paths, rects, translate/scale groups) into an Android VectorDrawable; fails on anything else. |
| `tools/logcat.sh -s <serial> [-p <package>] [-t <seconds>]` | Saves logcat to `data/` (git-ignored). |

Versions are pinned in `tools/versions.conf`. Google's SDK manager reports anonymous usage
metrics by default; see its `--no-metrics` flag if that matters.

Device access is `adb` only, always with an explicit serial. Card dumps and identifiers go in
`data/`, which is git-ignored.

## License

GPL-3.0-or-later (see `LICENSE`), the license of knowNFC, whose code Sigint includes.
