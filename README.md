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

`python3 host/hwtest.py install` does the same and also gives the app its own extra access:
all-files access (reports in `/sdcard/hwtest`), and `DUMP` + usage-stats access so the battery
log can read batterystats without root.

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

## Battery log (overnight drain)

Answers "what drew how much while I slept". Main screen → **Battery log ›**.

1. Charge to 100 %. While still plugged in, open Battery log, pick when to stop
   (default: at plug-in) and tap **Start when unplugged** (or `hwtest.py batlog start`
   over adb while the cable is in).
2. Unplug and leave the phone. Recording starts at unplug (checked once a minute while armed).
3. In the morning plug in (that ends it) or tap **Stop and analyse**. Then read the report on
   the phone, or `python3 host/hwtest.py batlog pull`.

How it records, cheaply: a sample every 15 min from an exact while-idle alarm (level, charge
counter, current, voltage, temperature, screen, doze, airplane, Wi-Fi, network, RAT, signal);
no wake lock loop, no foreground service. At start `dumpsys batterystats --reset` (app with DUMP,
or root) and a snapshot of `/sys/class/wakeup` (root); at the end one `dumpsys batterystats -c`
and a second snapshot. A charging job ends the recording right at plug-in; a reboot re-arms it.

Report (`/sdcard/hwtest/batlog-<time>.json/.txt`, `batlog-latest.*`):
- plain summary first: drain mAh, mAh/h, %/h; screen off / AOD / on; floor (lowest 30-min
  screen-off window) vs average; CPU awake %, wake-ups/h; mobile radio time, signal, RAT;
  top 5 apps by mobile radio time, by wake-ups, by wake lock time; top kernel wakeup reasons;
  the app's own share;
- drain split by screen state and by connectivity (Wi-Fi connected / cellular only / radio off),
  using the batterystats history (charge, screen, radio state over time); per hour table;
- per app (by package name): wake lock time, alarm and network wake-ups, mobile radio time,
  mobile/Wi-Fi bytes, CPU, GPS, sensors, foreground service, jobs, top wake lock tag;
- kernel: wakeup reasons, wake locks, `/sys/class/wakeup` deltas; modem; awake; all samples.

Attribution is by time and counts, not by batterystats' per-app mAh: without a
`power_profile.xml` those estimates are meaningless. mAh come only from the fuel gauge.
Without root and without DUMP only the drain and the sampled states are reported.

```bash
python3 host/hwtest.py batlog start [--minutes 480]   # arms if the phone is charging
python3 host/hwtest.py batlog status
python3 host/hwtest.py batlog stop                     # or plug in
python3 host/hwtest.py batlog pull
```

## Fast charge check

Main screen → **Fast charge ›**. Needs root (read-only: nothing is written to sysfs).

Battery below 80 %, tap **Start**, plug in the charger and cable to check (or start with it
plugged), keep the screen open. Samples every 2 s for 60 s after plug-in: charger type,
PD/Xiaomi verification, charge pump state, battery current/voltage/watts, input power, the
framework's max charging current × voltage (what the lockscreen "charging rapidly" label uses).
Then reads the charging services' state, `dumpsys battery`, charger/PD/verify dmesg lines and
related avc denials. **Share** sends the text report.

Verdict: *Fast charge active* (`pd_authentication=1` and `cp_master/online=1`), *Charge pump
active, adapter not Xiaomi-verified*, *Adapter verified, charge pump off*, *Xiaomi adapter not
verified* (PD seen, `pd_authentication=0`) or *Plain charger / cable limit*. The sign of
`bms/current_now` while charging is detected from the samples, not assumed.

Report: `/sdcard/hwtest/fastcharge-<time>.txt/.json` and `fastcharge-latest.*`. From a computer:

```bash
python3 host/hwtest.py fastcharge            # start, wait, pull, print
python3 host/hwtest.py fastcharge --pull-only
```

`pd_adapter/adapter_id` and `adapter_svid` are read once at the end (each read queries the adapter
over PD). The charger driver logs every sysfs read; those echoes are left out of the dmesg section.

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
- The battery log names apps by package name (that is its purpose); wake lock and alarm tags
  pass the same redaction filter (account names, numbers, addresses). Its only state change is
  the batterystats reset at start (the system's battery usage history starts over).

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
  batlog/            battery log: recorder (alarms, job, adb receiver), analysis, screen
  fastcharge/        fast charge check: sampler, verdict, report, screen
  ShareProvider.kt   read-only provider for the Share button
host/hwtest.py       install / run / pull / show / diff / batlog / fastcharge
```
