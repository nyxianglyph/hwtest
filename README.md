# HW Test

One-tap hardware and system test for Android 14+ phones. Every check runs in one go
(with a time limit each, never stopping on a failure) and the run ends in one report,
on screen and as JSON + text, so two runs (stock vs custom ROM, build N vs N+1) can be
diffed on a computer.

Each check reports **PASS / FAIL / SKIP / NEEDS-USER**, a reason and measured values.
Device-specific features degrade to SKIP, so the same APK runs on any phone.

## Build

Needs JDK 17 and an Android SDK with platform 36 (set `sdk.dir` in `local.properties`
or `ANDROID_HOME`). No Play services, no AndroidX: framework APIs only.

```bash
./gradlew assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

## Install

```bash
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

`-g` grants all runtime permissions up front. Without it the app asks on the first run;
checks whose permission is denied report SKIP.

## Run

**On the phone:** open *HW Test*, pick the options, tap **Run all**. The **Console** tab
streams every step like `apt` (check start, verdict, measured values, each privileged
command) with a progress bar at the bottom; the **Results** tab groups the checks by
area (tap a row for all values, tap a PASS/FAIL/SKIP/NEEDS-USER counter to filter).
A yellow banner asks for the few hand actions (hold an NFC tag, cover the top of the
screen); each waits 25 s and otherwise ends as NEEDS-USER. Opening the app shows the
last report.

**From a computer** (recommended; adds the shell tier, see below):

```bash
python3 host/hwtest.py run
```

This runs `am instrument`, waits for the report, pulls it (json, txt, console log) into
`reports/`, reopens the app on the phone so the result stays on screen, and prints the
summary with all FAIL items. Useful options:

| option | effect |
| --- | --- |
| `--no-interactive` | skip hand actions (they report NEEDS-USER) |
| `--no-disruptive` | do not cycle Bluetooth / Wi-Fi off and on |
| `--no-mobile-data` | do not bring up mobile data (~1 MB download) |
| `--biometric` | also show a fingerprint/face prompt |
| `--only wifi,bt,camera` / `--skip sys` | run a subset (check id prefixes) |
| `--label stock` | name part of the saved report |
| `--install` | install the APK before running |
| `-s SERIAL` | choose the device |

Raw adb equivalents:

```bash
adb shell am instrument -w -e interactive false dev.nyxian.hwtest/.HwInstrumentation
adb shell am start -n dev.nyxian.hwtest/.MainActivity --ez autorun true --ez disruptive false
```

The `am start` form runs with app privileges only (like a tap).

Keep the screen on and unlocked during a run: cameras need the app in the foreground.
A full run takes about 3–5 minutes (GNSS waits up to 90 s for a fix in the background).

## Compare two runs

```bash
python3 host/hwtest.py pull --label ourrom
python3 host/hwtest.py diff reports/degas-stock-….json reports/degas-ourrom-….json
python3 host/hwtest.py show reports/degas-ourrom-….json
```

`diff` lists status changes first (`!!` = got worse), then changed values (lists show
added/removed items, numbers within ±25 % and per-run noise such as timings are hidden;
use `--all` to see everything), then checks present in only one report.

Reports on the phone: **`/sdcard/hwtest/`** — `hwtest-<time>.json`, `.txt` (readable
report), `.log` (the console output) and `latest.*` copies. Writing there needs
"All files access" for HW Test: an adb run grants it automatically
(`appops set dev.nyxian.hwtest MANAGE_EXTERNAL_STORAGE allow`); on the phone, tap
"Use /sdcard/hwtest" under Options. Without it the app writes to
`/sdcard/Documents/hwtest/`. A copy always stays in the app's internal storage
(`adb exec-out run-as dev.nyxian.hwtest cat files/reports/latest.json`).

## Privilege tiers

| tier | how | adds |
| --- | --- | --- |
| app | tap or `am start` | all hardware checks |
| shell | `am instrument` from adb | IMS state, BT address check, BT/Wi-Fi cycle, codec info, SELinux denials, init services, crashes since boot, HAL lists, thermal HAL, battery service |
| root | grant `su` to HW Test in KernelSU/Magisk | everything above plus `dmesg`, tombstones, thermal zones, power-supply sysfs |

Without shell or root these checks SKIP, never FAIL. Root is used first when both exist.

## What is checked

Wi-Fi (state, link, scan per band, DNS, HTTP download from `speed.cloudflare.com`,
off/on + reconnect), cellular (SIM per slot, registration, network type, 5G display state,
signal, mobile data, IMS, eSIM), Bluetooth (adapter, LE scan, classic discovery, bonded
count, profile proxies, codec, off/on), NFC (adapter, OMAPI secure elements, tag read),
location (GNSS TTFF, satellites and bands, network location), cameras (characteristics,
open, preview fps, JPEG still, 1080p60 video with measured frame rate, torch), audio
(devices, speaker→mic tone loopback per mic, earpiece routing, headset, effects incl.
Dolby, media codecs), sensors (every sensor read for 3 s, proximity/light on hand
action), display (modes, HDR, brightness, measured refresh per mode), biometrics,
vibrator (capabilities, effect verified by accelerometer), battery, storage (incl.
32 MB write speed), RAM, CPU, thermal, USB, IR, Widevine, keystore attestation and
StrongBox, and the system section above.

Calls and SMS are never placed.

## Safety and privacy

- Bluetooth/Wi-Fi are toggled only by the off/on checks and restored to the previous
  state (with shell/root, Bluetooth is also switched on for the Bluetooth checks if it was
  off, and switched off again at the end); media volume is raised to 50 % for the loopback and restored. Nothing else is
  changed: no pairing, no partition writes, no user data deleted (only the app's own
  temp files and keystore keys).
- Reports never contain IMEI, phone numbers, ICCID, serials, MAC/Bluetooth addresses,
  SSIDs, account names or coordinates. These are not read at all where possible, and all
  free text (command output, error messages) passes a redaction filter.
  Third-party app names are not listed in crash counts.

## Layout

```
app/src/main/kotlin/dev/nyxian/hwtest/
  Core.kt            result model, check definition, context, helpers
  Runner.kt          phases, per-check timeout, restore actions
  Report.kt          JSON + text report
  Priv.kt            root (su) and shell (UiAutomation) command tiers
  Redact.kt          privacy filter
  MainActivity.kt    UI and autorun
  HwInstrumentation.kt  adb entry point
  checks/            one file per area
host/hwtest.py       install / run / pull / show / diff
```
