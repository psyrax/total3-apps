# Running these apps on your own Clip Total 3

Read this first: **an APK alone is not enough.** These apps only do something useful on a Clip
Total 3 (Kozen K1352) that runs the custom AOSP 15 image, built so that it admits them. On the
stock firmware, or on plain AOSP, they install but cannot reach the hardware:

| App | What the image must do for it |
|---|---|
| Sigint (`cc.iwakura.knownfc`) | Ship the `posrelay` service and let the app reach the card readers and printer. A **lab** image (since 2026-12-25) lets any installed app through, signed with any key; a **clean** image admits an app by package name **and** signing certificate. |
| Wired (`cc.iwakura.wired`) | Install the app as a privileged system app with `TETHER_PRIVILEGED` and `OVERRIDE_WIFI_CONFIG`, plus a hidden-API exemption. |

Why: the terminal has no standard Android NFC (its readers sit behind a secure processor), and
Android reserves hotspot control for system apps. `DEVICE.md` has the measurements.

Flashing a payment terminal is at your own risk and can leave the unit unusable. Use a unit you
own, and only cards you own: Sigint is a lab tool, and since 0.6.0 it can send a PIN to a chip,
send raw commands and export full card data (see `apps/knownfc/README.md`). It does not write,
clone or emulate cards.

## Path A: install the released APKs (recommended)

1. Download the APKs from this repository's releases.
2. Check that they carry the project's signing certificate:

   ```
   apksigner verify --print-certs sigint.apk
   ```

   SHA-256 must be
   `ED:A6:F8:34:DD:38:4A:57:4E:7A:2B:48:6D:4D:01:26:7D:DE:E0:12:9E:C1:0D:C4:D7:00:49:1D:31:DE:98:E4`
   (the certificate itself is in `signing/total3apps-cert.hex`).
3. Build the device image: see "The image" below. A lab image needs nothing registered for
   Sigint; a clean image must admit that certificate.
4. Flash the image, then:
   - Sigint: `adb -s <serial> install sigint.apk`.
   - Wired: it is already inside the image as a system app. Later versions signed with the same
     certificate install over it with `adb install` and keep their privileges.

## Path B: build the apps yourself

You sign with your own key. On a lab image that is enough for Sigint and EMVy: any key works,
the debug key included. On a clean image, and for Wired on either, the image must admit
**your** certificate instead of the project's.

Requirements: macOS on Apple silicon or Linux on x86_64 for `tools/setup.sh` (its downloads are
pinned per host in `tools/versions.conf`; any other host install JDK 21 and the SDK packages
listed there yourself and export `JAVA_HOME` and `ANDROID_HOME`), plus
[rustup](https://rustup.rs) for Sigint's native core.

```
git clone --recurse-submodules <this repository>
cd total3-apps
tools/setup.sh                              # pinned JDK and Android SDK/NDK, checksummed
tools/build.sh apps/knownfc                 # Sigint (builds the Rust core first)
tools/build.sh apps/wired assembleRelease   # Wired, the build an image installs
```

Without the project's keystore the build signs with your machine's Android debug key and says so
(`signing: debug key`). For anything you keep, create your own keystore and point the build at
it; the password is read from the environment and never printed:

```
keytool -genkeypair -keystore my.jks -storetype PKCS12 -alias total3apps -keyalg RSA -keysize 3072 -validity 10950
export T3_KEYSTORE=$PWD/my.jks
read -rs T3_KEYSTORE_PASSWORD && export T3_KEYSTORE_PASSWORD     # typed, not echoed
tools/build.sh apps/knownfc
apksigner verify --print-certs apps/knownfc/app/build/outputs/apk/debug/app-debug.apk   # your SHA-256
```

The alias must be `total3apps` (the Gradle files name it). Give that SHA-256 to the image build.

**State on 2026-12-21:** a fresh `git clone --recurse-submodules` of this repository builds
Sigint and passes its tests (checked on a Mac with the pinned toolchain). The knowNFC commit it
pins lives on knowNFC's `sigint/pulso-suica` branch, not on its `main`. Wired does not need the
submodule.

Tests that need no hardware:

```
tools/build.sh apps/knownfc :posil:testDebugUnitTest
tools/build.sh apps/wired :app:testDebugUnitTest
(cd apps/knownfc/core && cargo test)
```

## The image

The image is built with a separate kit, not with this repository.

[total3-backup-kit](https://github.com/qwert1234-1/total3-backup-kit) backs up a unit, builds
the AOSP 15 image and flashes it. Follow its own documentation (`README.md`,
`docs/EVERY_UNIT.md`, `docs/NEW_UNIT_RUNBOOK.md`, `docs/HARD_RULES.md`): you need a backup of
**your** unit first, because the manufacturer's daemon and libraries come out of it and are not
redistributed. `posrelay` and its SELinux policy are part of the kit.

**State on 2026-12-20:** the two build options these apps need are not in the kit's `main` branch
yet. `--pos-app` is in an open pull request and `--priv-app` has not been published. Until they
are merged there, this section describes what the build will look like, not something you can
run from `main`.

Admitting Sigint to the readers on a **clean** image (the app is installed with adb; the image
only learns its identity). A lab image built from the kit on or after 2026-12-25 skips this:
its relay runs open (`posrelay -P`) and its policy lets ordinary apps reach it.

```
# the certificate as one line of hex DER (for the released APK it is docs/signing/total3apps-cert.hex)
apksigner verify --print-certs-pem app.apk | sed -n '/BEGIN CERTIFICATE/,/END CERTIFICATE/p' \
  | openssl x509 -outform DER | od -An -tx1 | tr -d ' \n' > cert.hex

./provision.sh build --unit <unit> --profile lab --carrier <carrier.json> \
  --factory-arg=--pos-app --factory-arg=cc.iwakura.knownfc:cert.hex
```

Installing Wired as a privileged app (the build refuses an APK that is debuggable or whose
privileged permissions differ from the list given):

```
./provision.sh build --unit <unit> --profile lab --carrier <carrier.json> \
  --factory-arg=--priv-app \
  --factory-arg='cc.iwakura.wired:wired.apk:android.permission.TETHER_PRIVILEGED,android.permission.OVERRIDE_WIFI_CONFIG:hiddenapi'
```

Then flash as the kit documents. Both options can be given in one build.

Known limits: Wired cannot use the printer or the front display (it runs in the privileged-app
domain, not the one admitted to the readers), and sending hotspot clients through a VPN needs a
routing helper that the image does not have yet.
