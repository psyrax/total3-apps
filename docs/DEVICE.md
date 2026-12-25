# Device facts: Clip Total 3 (Kozen K1352) on AOSP 15

Everything here was measured on 2026-12-20 over `adb` on one unit running the "lab" AOSP image
installed by `~/Code/total3-backup-kit`. Each fact names the command that produced it. `$S` is the
unit's adb serial (`adb devices -l`); it is not written here because per-unit identifiers stay
out of git. Re-measure after any image change and update the date.

Read this first: **the device has no standard Android NFC.** An app cannot use `android.nfc`.
All card readers sit behind the manufacturer's secure processor. See "Card readers".

## Identity and platform

| Fact | Value | Command |
|---|---|---|
| Vendor model | Kozen K1352, board `r2351_kozen_b1_payclip` | `adb -s $S shell getprop ro.product.vendor.model`, `ro.product.board` |
| Model as apps see it | `AOSP on ARM64`, device `generic_arm64`, `Build.MANUFACTURER` = `unknown` | `getprop ro.product.model`; probe app |
| SoC | MediaTek, `ro.board.platform=mt6768`, `ro.hardware=mt8786` | `getprop` |
| Android | 15, API 35, security patch 2025-04-05 | `getprop ro.build.version.release`, `.sdk`, `.security_patch` |
| System image | GSI `Android/aosp_arm64/generic_arm64:15/BP1A.250405.005.C1`, build type `user`, `ro.debuggable=1` | `getprop ro.build.fingerprint`, `ro.build.type` |
| Vendor image | `Kozen/K1352/K1352:15/AP3A.240905.015.A2`, vendor API level 202404 | `getprop ro.vendor.build.fingerprint`, `ro.vendor.api_level` |
| ABIs | `arm64-v8a, armeabi-v7a, armeabi` (zygote64_32) | `getprop ro.product.cpu.abilist` |
| Lowest target SDK an APK may have | 28 | `getprop ro.build.version.min_supported_target_sdk` |
| SELinux | Enforcing | `adb -s $S shell getenforce` |
| adb shell identity | `uid=2000(shell)`, context `u:r:shell:s0` (no root unless `adb root` is used; this repo does not use it) | `adb -s $S shell id` |
| Active slot | `_a` | `getprop ro.boot.slot_suffix` |

## Hardware an app can use through standard Android APIs

| Fact | Value | Command |
|---|---|---|
| Screen | 720 x 1600 px, 280 dpi (about 411 x 914 dp), 60 Hz, portrait | `wm size`, `wm density`, `dumpsys display` |
| RAM | 3.9 GB total | `cat /proc/meminfo` |
| Storage | `/data` 48 GB, 46 GB free | `df -h /data` |
| Cameras | 2 (back and front), autofocus, flash | `dumpsys media.camera`, `pm list features` |
| Radios | Wi-Fi, Bluetooth and BLE, cellular data (LTE), GPS | `pm list features` |
| USB | host and accessory | `pm list features` |
| Sensors | accelerometer, gyroscope, compass, light, proximity | `pm list features` |
| WebView | `com.android.webview` present | `pm list packages` |
| Google Play services | none (plain AOSP) | `pm list packages` |
| Preinstalled extras | `com.clip.postest` ("POS Test", from the lab image) | `pm list packages -f` |

The full feature list is the output of `adb -s $S shell pm list features`. It has **no**
`android.hardware.nfc*` entry and no `android.hardware.fingerprint`.

## Card readers and other payment peripherals

### What does not exist

| Check | Result | Command |
|---|---|---|
| NFC feature | absent | `pm list features \| grep -i nfc` prints nothing |
| NFC system service | `Can't find service: nfc` | `adb -s $S shell dumpsys nfc` |
| NFC HAL | none in `/vendor/bin/hw`, none in the VINTF manifests | `ls /vendor/bin/hw`, `grep -ri nfc /vendor/etc/vintf /odm/etc/vintf` |
| From inside an app | `hasSystemFeature(FEATURE_NFC)` = false, `NfcAdapter.getDefaultAdapter()` = null | probe app (`apps/knownfc`, version `0.0.1-probe`), logcat tag `knownfc` |

The package `com.android.nfc` exists only because the GSI ships it; with no HAL it never starts.
`android.hardware.se.omapi.uicc` is the SIM secure element, not a card reader.

### What exists: everything hangs off the secure processor ("SP")

The readers are wired to a separate secure microcontroller, not to the Android SoC. Android talks
to it over a serial line.

```
card readers, printer, PIN pad
        |
   secure processor (SP)
        | /dev/ttyS1, 921600 baud
   xc-posild   (manufacturer daemon, root, context u:r:xc-posild:s0; serves root/system/radio only)
        | /dev/socket/posild
   posrelay    (from the lab image, uid system; one client at a time)
        | /dev/socket/posrelay
   com.clip.postest   (the only app allowed today)
```

Evidence: `getprop posild.libargs` = `-d /dev/ttyS1 -c /sys/devices/platform/sp_pay/pay_rst`;
`getprop persist.sys.posil.sp.baudrate` = `921600`; `ps -A -Z | grep -E 'posild|posrelay'`;
`cat /system/etc/init/posrelay.rc`; `cat /proc/net/unix | grep pos`.

The protocol between an app and the daemon ("POSIL") is documented by the firmware project in
`~/Code/total3-backup-kit/sources/posrelay/README.md` and implemented in Java in
`~/Code/total3-backup-kit/sources/app/src/com/clip/postest/posil/`. That repo is read-only for
app sessions. The table below is taken from those sources; the firmware runbook
(`docs/EVERY_UNIT.md`, step E2) says print, chip, swipe, tap and front display were each
exercised on the unit with the POS Test app. **None of them has been exercised by this repo yet.**

| Peripheral | POSIL commands | What it gives an app |
|---|---|---|
| Contactless reader ("PICC") | 64 open, 65 detect, 66 APDU, 67 remove, 68 close | ISO 14443 Type A and Type B detection: UID, ATQA, SAK, ATS. Then ISO-DEP command/response APDUs. Detect is polled about once a second. |
| Chip reader, contact ("ICC") | 96 detect, 97 open (returns the ATR), 98 APDU, 99 close, 100 select slot | ISO 7816 APDUs to the card in the customer slot (slot 0). Slots 1..N are SAM sockets; how many are fitted is unknown. |
| Magnetic stripe ("MSR") | 33 open, 34 close, 35 get data; event 4129 on swipe | Tracks 1 to 3 as text. The firmware project's rule: track data is always masked and never logged. Three status LEDs (`red_msr`, `green_msr`, `blue_msr`). |
| Thermal printer | 48 check, 49 set parameters, 50 print, 51 feed | 384 dots wide, 1 bit per pixel raster, sent in chunks of at most 20 lines. |
| Front (customer) display | none: written directly to `/dev/xcspilcm` | ST77921 panel, 172 x 378, RGB565 big-endian, one 130032-byte write per frame. |
| PIN pad ("PED") and keys | blocked | `posrelay` refuses these commands. Out of scope for every app. |

Not known yet, to be measured once an app of ours is allowed through:

- Whether the contactless reader can send raw (non ISO-DEP) frames. Without them, MIFARE Classic
  sectors, Type 2 tags (Ultralight, NTAG) and FeliCa (Suica) can be detected but not read. The
  manufacturer's detect call accepts more modes (`10`-`13`, `20`-`23`) than the ones verified
  (`0`, `1`, `A`, `B`); what they select is undocumented.
- Whether the reader detects Type B and FeliCa cards in practice.

### Why an ordinary app cannot reach the readers today

Three gates, all in the system image. Changing any of them is a firmware change, which belongs to
the owner of `total3-backup-kit`, not to app sessions.

| Gate | Current value | Command |
|---|---|---|
| Relay allow-list | only `com.clip.postest` | `adb -s $S shell cat /system/etc/posrelay.allow` |
| SELinux app domain | `user=_app seinfo=posclient name=com.clip.postest domain=pos_client_app` (package name **and** signing certificate must match) | `grep -n pos_client /system/etc/selinux/plat_seapp_contexts` |
| Fallback for untrusted apps | not installed | `grep -ci 'untrusted.*posrelay' /system/etc/selinux/mapping/202404.compat.cil` prints 0 |

Measured from an ordinary app (`cc.iwakura.knownfc`, domain `untrusted_app`), which only opened
the socket and closed it:

```
I/knownfc: feature android.hardware.nfc: false
I/knownfc: NfcAdapter.getDefaultAdapter: null (no NFC service)
I/knownfc: posrelay socket: refused: Permission denied
avc: denied { write } for name="posrelay" scontext=u:r:untrusted_app:s0:c119,c256,c512,c768
     tcontext=u:object_r:posrelay_socket:s0 tclass=sock_file permissive=0 app=cc.iwakura.knownfc
```

Reproduce: `tools/build.sh apps/knownfc`, then
`tools/install.sh -s $S --launch apps/knownfc/app/build/outputs/apk/debug/app-debug.apk`, then
`adb -s $S logcat -d | grep -E 'knownfc|avc:.*posrelay'`.

## Rules for every app session

- One device, shared. Check who is on screen before installing or launching
  (`tools/install.sh` prints the foreground package). Do not uninstall other sessions' apps.
- Always pass the serial (`-s`). Other Android devices on the host belong to other agents.
- `adb` only: no `adb root`, no `remount`, no reboot into special modes, no flashing.
- `posrelay` serves one client at a time and closes a second one at once. Two apps cannot use the
  readers together; close the session when the app leaves the foreground.

## Front display and printer from an ordinary app (measured 2026-12-20)

Sigint 0.3.0 (`untrusted_app`) tried both on the current image; both are refused by SELinux:

- `/dev/xcspilcm` (front display): `open failed: EACCES`, `avc: denied { write } … tcontext=u:object_r:sublcm_device:s0 tclass=chr_file`. The node is mode 0666, so the gate is the policy alone.
- `posrelay` (printer, card readers): `Permission denied`, as recorded above.

Both open once the image puts the app in the `pos_client_app` domain. Code that is ready for that
day: `shared/posil` (POSIL client, printer job, front display frame packing; `./gradlew :posil:testDebugUnitTest`).

## With the image that admits an app (measured 2026-12-20, after the reflash)

The unit now runs the image built with `--pos-app cc.iwakura.knownfc` (firmware project, branch
`pos-apps`). Measured with Sigint 0.4.0, `targetSdk` 35, signed with the stable key:

- `adb -s $S shell ps -AZ | grep knownfc` → `u:r:pos_client_app:s0:c120,c256,c512,c768`. The
  domain applies with `targetSdk` 35; no need to lower it.
- The relay accepts the app: logcat `posrelay: client uid … (cc.iwakura.knownfc) accepted`,
  `posild: connected, POSIL version 4`, `SP state 3`.
- **Contactless reading works.** A payment card was read end to end through `PICC_OPEN`,
  `PICC_DETECT [1,0]` and 26 APDUs in about 7 s, and decoded as a complete capture.
- **Front display works** from the app: about 30 ms per frame write to `/dev/xcspilcm` (≈ 12 fps
  with the app's pacing; 97 frames in 7.9 s).
- **The printer works**: a 384x2419 receipt printed in 3.8 s (128 chunks, `print result: ok`).
- A **Type B** card (a Mexico City transit card) is detected with mode 0. Its DETECT data uses
  the Type A layout with other contents: type `0x42`, a 4-byte identifier, TLV `0x41` holding the
  12-byte ATQB (`50`, identifier, application data, protocol info) and TLV `0x42` ending in `0x80`,
  which is not a SAK. Treat every Type B card as ISO-DEP.
- **A Type B card reads over APDUs**: the transit card above, 9 APDUs, complete capture.
- **The contact chip slot works**: `ICC_SELECT_SLOT [00]`, `ICC_DETECT`, `ICC_OPEN` (13-byte ATR)
  and 29 APDUs in 1.1 s for a payment card, complete capture. That chip has no usable
  `1PAY.SYS.DDF01` directory, so its application was found by SELECT from a list of public AIDs.
  posrelay does not touch `nfc_mode` on this path.
- **The magnetic stripe reader works**: `MAGCARD_OPEN`, `MAGCARD_GET_DATA` polled every 2 s, and a
  swipe arrived 4 s later with track 1 only (56 bytes; tracks 2 and 3 empty on that swipe), from
  which the card number was parsed. Whether the data came by the poll or by event 4129 was not
  recorded.
- Not yet measured: `ICC_DETECT` with an empty slot followed by a contactless read is the normal
  path and works, but the empty-slot code itself was not recorded; non-ISO-DEP cards.

Things an app must get right, each learned from a failure on the unit:

- **Hang up with `shutdownInput()` and `shutdownOutput()` before `close()`.** A plain
  `LocalSocket.close()` while another thread is blocked reading does not release the descriptor;
  the relay keeps the session and answers `busy: rejecting` to the same app's next connection.
- **Do not reconnect within about 100 ms of closing.** The daemon resets the new connection
  (`posrelay: recv from posild: Connection reset by peer`), and for a few seconds after that the
  relay logs `connect /dev/socket/posild failed (Connection refused)` and retries by itself (4
  attempts, about 4 s). Retry a rejected connection with a pause, and avoid "is it reachable"
  probes right before the real connection.
- **Every connection costs the next one a wait, even an empty one.** After a session ends the
  daemon refuses connections for a while; the relay retries by itself (250, 500, 1000, 2000 ms…)
  and greets the client only once it gets through, about 6 s in the worst case seen. Wait 20 s
  for the greeting, and do not open the socket just to check access more than once per process.
- **Hard links are denied to apps** (`avc: denied { link } … tclass=file`), in the app's own data
  directory too. Publish files with a rename.
- posrelay logs `nfc_mode: open …/omnivision_tcm.0/nfc_mode failed: No such file or directory`
  before `PICCARD_OPEN` on this unit. The read worked regardless; reported to the firmware owner.

## Hotspot and tethering (measured 2026-12-20)

- The system hotspot works (Settings › Hotspot & tethering): interface `ap0`, `dumpsys tethering`
  shows `ap0 - TetheredState` with the mobile interface `ccmni0` as upstream, although the carrier
  configuration says `isDunRequired: true`. No client was connected, so internet through the
  hotspot is not yet verified.
- Radio: 2.4 GHz channels 1-13 and 5 GHz channels 36-48 and 149-165, 16 clients at most, WPA3-SAE
  and automatic channel selection. `STA + AP Concurrency Supported: false`: the hotspot and a
  Wi-Fi client connection cannot run together.
- `cmd wifi start-softap` and `stop-softap` are refused to the adb shell on this `user` build.
- From an ordinary app (`apps/wired`): `TetheringManager.startTethering` is a blocked hidden API,
  with or without the modify-settings app-op; `WifiManager.getSoftApConfiguration` and
  `registerSoftApCallback` throw `SecurityException`. `registerTetheringEventCallback` works.
- Kernel 6.6 (GKI): policy routing, NAT masquerade, TUN and WireGuard are built in.
- As a privileged app (`/system/priv-app`, `TETHER_PRIVILEGED` + `OVERRIDE_WIFI_CONFIG`, hidden-API
  exemption; measured 2026-12-21): `startTethering`, `stopTethering`, `getSoftApConfiguration` and
  `setSoftApConfiguration` all work. 2.4 GHz came up at 2412 and 2457 MHz, 5 GHz at 5805 MHz. The
  hotspot switches itself off after 10 minutes without clients (`mIdleShutdownTimeoutMillis=600000`).
  An update installed over the system app with `adb install -r` keeps the privileged permissions.

## Cellular modem from an app (measured 2026-12-25)

Measured with `apps/layer` and its shell probe; see `apps/layer/README.md` for the commands.
No cell identifier is written here: they say where the unit is.

- An ordinary app with `ACCESS_FINE_LOCATION` and location switched on gets the modem's cell
  list (`TelephonyManager.requestCellInfoUpdate`); a request every 5 seconds was answered with a
  fresh reading each time. One LTE cell (the serving one) was reported, with operator, PCI,
  channel, TAC, cell id, RSRP, RSRQ and SNR; bandwidth unavailable; no neighbours at that time.
- `CellIdentityLte.getBands()` returns `0` on this modem. Work the band out from the channel.
- `TelephonyManager.requestNetworkScan` needs `MODIFY_PHONE_STATE` (signature or privileged) plus
  location, per the AOSP 15 source: an ordinary app cannot call it. `com.android.shell` holds
  that permission, so a probe run with `app_process` from `adb shell` can.
- A one-shot scan of every LTE band completed in 25 seconds and returned 10 cells, 5 of them
  LTE, one per operator, each with PCI, channel, TAC, cell id, RSRP, RSRQ and SNR. Mobile data
  and automatic network selection were back right after.
- A bare `app_process` must call the hidden `ActivityThread.initializeMainlineModules()` before
  using telephony managers; without it `requestNetworkScan` returns null (logcat:
  `TelephonyScanManager: requestNetworkScan NPE`).

## Lab image open to every app (measured 2026-12-25)

The firmware project reflashed the unit with a lab image whose relay runs as `posrelay -P` and
whose policy lets ordinary apps reach the relay socket and the front display. This replaces the
three gates described above for lab images; a clean image keeps them (firmware project's word,
not measured here).

Measured with Sigint 0.6.5 rebuilt under a package name the image never registered
(`cc.iwakura.knownfc.probe`) and signed with the Android debug key
(`CN=Android Debug`, not the project certificate):

- `adb -s $S shell ps -A -o ARGS | grep posrelay` → `posrelay -P`.
- The process runs as `u:r:untrusted_app:s0:…`, not `pos_client_app`.
- logcat: `posrelay: client uid … (cc.iwakura.knownfc.probe) accepted`, then
  `connected to /dev/socket/posild … proxying`, `POSIL version 4`, `SP state 3`.
- One 25-second scan with no card: `frames c->d 93 d->c 97 blocked 0`, the app reports "no card
  detected", and the front display took 333 frames at 29 ms per write. No SELinux denial for
  the app in logcat.
- The self-test passes (`apdus=26 saved=true`).
- The released Sigint, signed with the project key, now runs as `untrusted_app` too (it was
  `pos_client_app` before this image); the relay accepts it and its self-test passes.
- Not measured: a read of a real card from the debug-signed build, and the printer.

Unchanged: Android refuses an unsigned APK and refuses an update signed with another key, and
Wired, preinstalled as a privileged app, only takes updates signed like the copy in the image.
`MODIFY_PHONE_STATE` is still not granted to an ordinary app (`apps/layer` logs
`canSearch=false`).
