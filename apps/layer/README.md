# Layer: the LTE cells the Clip Total 3's modem sees

Shows the LTE cells around the terminal with their signal, so you can walk with it and find
where reception is best. It uses only the terminal's own modem, through Android's public
telephony API: no extra hardware, no network access, nothing stored.

Status (2026-12-25), version `0.1.0`: runs on the unit as an ordinary app. The list and the live
view are verified there; the search for other networks is verified only through a shell probe
(below), because the app itself needs a privileged install to run it.

## Screens

- **Cells:** one row per LTE cell: operator (only known for the cell in use, as a rule), band,
  frequency, PCI, signal (RSRP, dBm) and the age of the reading. The cell in use comes first.
- **Live:** one cell followed: the signal as a big number, a bar, the last 60 seconds and how
  often the cell showed up in that minute; then every field the modem gave.
- **Other networks:** a search for cells of any operator, with results as they arrive and a stop
  button. See the limits below.

## What Android allows

| | Ordinary app | Privileged app |
|---|---|---|
| Cells the modem already sees (`requestCellInfoUpdate`) | yes, with the location permission and location switched on | yes |
| Search for other networks (`requestNetworkScan`) | no | yes, with `MODIFY_PHONE_STATE` |

The second row is from the AOSP 15 source (`TelephonyManager.requestNetworkScan`:
`MODIFY_PHONE_STATE` or carrier privileges, and `ACCESS_FINE_LOCATION`). `MODIFY_PHONE_STATE` is
a signature or privileged permission, so the search needs the system image to install Layer as a
privileged app and list that permission for it, the way it does for Wired (`docs/INSTALL.md`).
Installed as an ordinary app, Layer works and says the search is not available.

The search takes the modem off its own network while it listens: mobile data may stop for up to
three minutes. Layer asks before starting, never starts one by itself, stops it when the app
leaves the screen, and never registers on another network.

## Privacy

Cell identifiers (TAC, cell id, PCI, channel) say where a device is. Layer has no `INTERNET`
permission, keeps nothing on disk and logs only counts and states, never an identifier. The
tests and the self-test use made-up cells (operator code `001-01`, the test network). Do not
commit, paste or publish real readings or screenshots of them.

## Build, install, test

```
tools/build.sh apps/layer                          # debug APK
tools/build.sh apps/layer :app:testDebugUnitTest   # 15 host tests of the cell model
tools/install.sh -s <serial> --launch apps/layer/app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell am start -n cc.iwakura.layer/.MainActivity --ez selftest true   # made-up cells
adb -s <serial> logcat -d -s layer
```

## Measured on the unit (2026-12-25, AOSP 15, ordinary install)

- The app starts in the `untrusted_app` domain; with the location permission granted and
  location on, `requestCellInfoUpdate` answers every 5-second request with a fresh reading.
- At the place and time of the test the modem reported **one** LTE cell, the one in use, with
  every field (operator, PCI, channel, TAC, cell id, RSRP, RSRQ, SNR) except the bandwidth.
  No neighbour cells were reported; whether it ever reports them is not known.
- The modem names the band as `0`. Layer ignores that and works the band out from the channel.
- The search screen says, as designed, that an ordinary install cannot search.
- Settings › SIM › "Automatically select network" off lists other operators (checked by hand
  by the owner), so the modem can search.

### What the search returns (shell probe)

`probe/ScanProbe.java` runs one `requestNetworkScan` from `adb shell` with `app_process`; the
shell identity holds `MODIFY_PHONE_STATE`. It is a measurement tool, not part of the app: it is
pushed, run once and deleted. It prints the operator code, the band, which fields came and the
signal, never a TAC, cell id, PCI or channel.

- One pass over every LTE band took **25 seconds** and reported complete.
- **10 cells, 5 of them LTE: one per operator**, five operators. This is a search for networks,
  not a survey of every cell: do not expect several cells of one operator.
- Each LTE entry carries PCI, a real channel (they fall in bands 7, 26 and 28), TAC, cell id,
  RSRP, RSRQ and SNR. Three operators came on band 26 with the same signal level, which looks
  like one shared cell announced under three codes; not confirmed.
- Mobile data answered again within seconds of the end, and network selection stayed automatic.

```
javac -source 17 -target 17 -cp $ANDROID_HOME/platforms/android-36/android.jar -d out apps/layer/probe/ScanProbe.java
$ANDROID_HOME/build-tools/36.0.0/d8 --min-api 35 --lib $ANDROID_HOME/platforms/android-36/android.jar --output scan-probe.jar out/*.class
adb -s <serial> push scan-probe.jar /data/local/tmp/
adb -s <serial> shell 'CLASSPATH=/data/local/tmp/scan-probe.jar app_process /system/bin ScanProbe 120'
adb -s <serial> shell rm /data/local/tmp/scan-probe.jar
```

## Not verified

- The search from inside the app (needs the privileged install), stopping one half way, and the
  search screen with real results.
- Neighbour cells in the list, and the live view while walking.
- Behaviour without a SIM, in airplane mode, with location off and with the permission denied:
  written, not exercised on the unit.

## Layout

- `Cells.kt`: the cell model, LTE channel-to-band/frequency table (3GPP TS 36.101), list order,
  merging of search results, and the one-minute history. No `android.*` types; host-tested.
- `Modem.kt`: the telephony calls and their failure modes.
- `MainActivity.kt`: the three screens. `SelfTest.kt`: the made-up cells.
