# Layer: the LTE cells the Clip Total 3's modem sees

Shows the LTE cells around the terminal with their signal, so you can walk with it and find
where reception is best. It uses only the terminal's own modem, through Android's public
telephony API: no extra hardware, no network access, nothing stored.

Status (2026-12-25), version `0.1.0`: **written and host-tested; never run on a unit or an
emulator.** The device was not connected when this was built, so everything under "Not verified"
below is still open.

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

## Not verified

- Anything on a device: that the app starts, that `requestCellInfoUpdate` returns cells on this
  AOSP 15 with this MediaTek modem, which fields neighbour cells carry, and how often the modem
  really refreshes (the app asks every 5 seconds and shows each reading's age).
- The whole search: whether this modem supports it, which fields it returns, how long it takes
  and whether mobile data comes back afterwards. It needs the privileged install first.
- The cheapest check that the modem can search at all needs no code: Settings › Network &
  internet › SIM › switch off "Automatically select network" and see whether other operators are
  listed. Choose none and switch automatic selection back on.

## Layout

- `Cells.kt`: the cell model, LTE channel-to-band/frequency table (3GPP TS 36.101), list order,
  merging of search results, and the one-minute history. No `android.*` types; host-tested.
- `Modem.kt`: the telephony calls and their failure modes.
- `MainActivity.kt`: the three screens. `SelfTest.kt`: the made-up cells.
