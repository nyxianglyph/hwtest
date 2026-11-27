#!/usr/bin/env python3
"""Host helper for the HW Test app.

  hwtest.py install [APK]            install (with all runtime permissions granted)
  hwtest.py run [options]            run all checks via `am instrument`, then pull the report
  hwtest.py pull [-o DIR]            pull the latest report (json + txt)
  hwtest.py show REPORT.json         print summary and FAIL list
  hwtest.py diff A.json B.json       compare two runs (status changes, value changes)
  hwtest.py batlog start [--minutes N]   battery log: start now, or arm (starts at unplug) if charging
  hwtest.py batlog status|stop|disarm    control it; stop writes the report
  hwtest.py batlog pull [-o DIR]         pull batlog-latest.json/.txt and print the summary
  hwtest.py batlog show FILE.json|txt    print a pulled battery log

Standard library only. Use -s SERIAL to pick a device (or ANDROID_SERIAL).
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time

PKG = "dev.nyxian.hwtest"
RUNNER = f"{PKG}/.HwInstrumentation"
# Report folders on the phone, in the order the app prefers them.
REMOTE_DIRS = ["/sdcard/hwtest", "/sdcard/Documents/hwtest", f"/sdcard/Android/data/{PKG}/files/reports"]
HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_APK = os.path.join(HERE, "..", "app", "build", "outputs", "apk", "debug", "app-debug.apk")


def adb(args, serial=None, check=True, capture=True, timeout=None):
    cmd = ["adb"] + (["-s", serial] if serial else []) + args
    r = subprocess.run(cmd, capture_output=capture, text=True, timeout=timeout)
    if check and r.returncode != 0:
        sys.exit(f"adb {' '.join(args)} failed:\n{r.stderr or r.stdout}")
    return r.stdout if capture else ""


def cmd_install(a):
    apk = a.apk or DEFAULT_APK
    if not os.path.exists(apk):
        sys.exit(f"APK not found: {apk} (build with ./gradlew assembleDebug)")
    print(adb(["install", "-r", "-g", apk], a.serial).strip())
    # The app's own extra access: /sdcard/hwtest reports, and batterystats without root (battery log).
    for c in (["appops", "set", PKG, "MANAGE_EXTERNAL_STORAGE", "allow"], ["pm", "grant", PKG, "android.permission.DUMP"],
              ["pm", "grant", PKG, "android.permission.INTERACT_ACROSS_USERS"],
              ["appops", "set", PKG, "GET_USAGE_STATS", "allow"]):
        adb(["shell"] + c, a.serial, check=False)


def adb_cat(serial, path):
    r = subprocess.run(["adb"] + (["-s", serial] if serial else []) + ["exec-out", "cat", path], capture_output=True)
    return r.stdout.decode("utf-8", "replace") if r.returncode == 0 else ""


def pull_latest(serial, out_dir, label=None):
    os.makedirs(out_dir, exist_ok=True)
    data, base = "", None
    for d in REMOTE_DIRS:
        data = adb_cat(serial, f"{d}/latest.json")
        if data.strip().startswith("{"):
            base = d
            break
    if base is None:
        # Fallback: internal copy via run-as (debug build).
        data = adb(["exec-out", "run-as", PKG, "cat", "files/reports/latest.json"], serial, check=False)
        if not data.strip().startswith("{"):
            sys.exit("could not pull report (no run yet?)")
    rep = json.loads(data)
    d = rep.get("device", {})
    stamp = rep.get("started", "")[:19].replace(":", "").replace("-", "").replace("T", "-")
    name = "-".join(x for x in [d.get("device", "dev"), (label or d.get("build_id", "")).replace(" ", "_"), stamp] if x)
    js = os.path.join(out_dir, name + ".json")
    with open(js, "w") as f:
        f.write(data)
    txt = os.path.join(out_dir, name + ".txt")
    t = adb_cat(serial, f"{base}/latest.txt") if base else ""
    with open(txt, "w") as f:
        f.write(t or render_text(rep))
    if base:
        lg = adb_cat(serial, f"{base}/latest.log")
        if lg:
            with open(os.path.join(out_dir, name + ".log"), "w") as f:
                f.write(lg)
    return js, txt


def cmd_pull(a):
    js, txt = pull_latest(a.serial, a.out, a.label)
    print(f"saved {js}\n      {txt}")


def cmd_run(a):
    extra = []
    for k, v in (("interactive", a.interactive), ("disruptive", a.disruptive), ("mobile_data", a.mobile_data), ("biometric", a.biometric)):
        if v is not None:
            extra += ["-e", k, "true" if v else "false"]
    if a.only:
        extra += ["-e", "only", a.only]
    if a.skip:
        extra += ["-e", "skip", a.skip]
    if a.user_timeout:
        extra += ["-e", "user_timeout", str(a.user_timeout)]
    if a.install:
        cmd_install(a)
    print("Running all checks on the phone (keep the screen on and unlocked)...", flush=True)
    t0 = time.time()
    out = adb(["shell", "am", "instrument", "-w"] + extra + [RUNNER], a.serial, check=False, timeout=30 * 60)
    for line in out.splitlines():
        if line.startswith("HWTEST") or line.startswith("FAIL:") or line.startswith("REPORT:"):
            print(line)
    if "HWTEST DONE" not in out:
        print(out)
        sys.exit("run did not finish")
    print(f"finished in {time.time() - t0:.0f} s")
    js, txt = pull_latest(a.serial, a.out, a.label)
    print(f"saved {js}\n      {txt}")
    # `am instrument` ends the app process; reopen it so the phone shows the finished report.
    adb(["shell", "am", "start", "-n", f"{PKG}/.MainActivity"], a.serial, check=False)
    show(js)


def load(p):
    with open(p) as f:
        return json.load(f)


def render_text(rep):
    lines = [f"{r['status']:<10} {r['id']:<34} {r.get('reason', '')}" for r in rep.get("results", [])]
    return "\n".join(lines) + "\n"


def show(path):
    rep = load(path)
    d = rep["device"]
    print(f"\n{d.get('manufacturer')} {d.get('model')} ({d.get('device')})  Android {d.get('android')}  {d.get('build_display')}")
    print(f"privilege: {rep['privilege']['tier']}   duration: {rep.get('duration_s')} s")
    print("summary: " + "  ".join(f"{k} {v}" for k, v in rep["summary"].items()))
    fails = [r for r in rep["results"] if r["status"] == "FAIL"]
    if fails:
        print("\nFAIL:")
        for r in fails:
            print(f"  {r['id']}: {r.get('reason', '')}")
    users = [r for r in rep["results"] if r["status"] == "NEEDS-USER"]
    if users:
        print("\nNEEDS-USER:")
        for r in users:
            print(f"  {r['id']}: {r.get('reason', '')}")


def cmd_show(a):
    show(a.report)


def flat(v, prefix=""):
    """Flattens nested dicts to dotted keys; lists stay as values."""
    out = {}
    if isinstance(v, dict):
        for k, x in v.items():
            out.update(flat(x, f"{prefix}.{k}" if prefix else k))
    else:
        out[prefix] = v
    return out


def fmt(v, n=90):
    s = json.dumps(v, ensure_ascii=False) if not isinstance(v, str) else v
    return s if len(s) <= n else s[: n - 1] + "…"


# Values that change on every run and only add noise to a diff.
NOISY = {"ms", "duration_ms", "open_ms", "capture_ms", "first_frame_ms", "keygen_ms", "ttff_ms", "time_ms", "age_s", "first", "last",
         "values_seen", "reaction_ms", "current_now_ua_samples", "current_avg_ua", "charge_counter_uah", "energy_counter_nwh",
         "seq_read_cached_mbps", "bench_multi_wall_ms", "scan_ms", "first_result_ms", "detect_ms", "best_rssi", "events", "rate_hz",
         "uptime_s", "silence_dbfs", "tone_dbfs", "mean_luma", "jpeg_kb", "file_kb", "zone_temps", "hal_temperatures", "freq",
         "avail_mb", "cached_mb", "swap_free_mb", "data_free_gb", "temperature_c", "voltage_mv", "level_pct", "capacity_pct"}


def cmd_diff(a):
    A, B = load(a.a), load(a.b)
    da, db = A["device"], B["device"]
    print(f"A: {da.get('device')} {da.get('build_display')} ({A.get('started')}, privilege {A['privilege']['tier']})")
    print(f"B: {db.get('device')} {db.get('build_display')} ({B.get('started')}, privilege {B['privilege']['tier']})")
    for k in sorted(set(da) | set(db)):
        if k in ("uptime_s",):
            continue
        if da.get(k) != db.get(k):
            print(f"  device.{k}: {fmt(da.get(k), 60)} -> {fmt(db.get(k), 60)}")
    print("summary A: " + "  ".join(f"{k} {v}" for k, v in A["summary"].items()))
    print("summary B: " + "  ".join(f"{k} {v}" for k, v in B["summary"].items()))
    ra = {r["id"]: r for r in A["results"]}
    rb = {r["id"]: r for r in B["results"]}
    order = list(ra) + [i for i in rb if i not in ra]

    print("\n== Status changes ==")
    worse = {"PASS": 0, "SKIP": 1, "NEEDS-USER": 1, "FAIL": 2}
    n = 0
    for i in order:
        x, y = ra.get(i), rb.get(i)
        sa = x["status"] if x else "-"
        sb = y["status"] if y else "-"
        if sa != sb:
            n += 1
            mark = "  "
            if x and y:
                mark = "!!" if worse.get(sb, 0) > worse.get(sa, 0) else "ok"
            reason = (y or x).get("reason", "")
            print(f"{mark} {i:<40} {sa:>10} -> {sb:<10} {fmt(reason, 70)}")
    if n == 0:
        print("   (none)")

    print("\n== Value changes ==")
    n = 0
    for i in order:
        x, y = ra.get(i), rb.get(i)
        if not x or not y:
            continue
        va, vb = flat(x.get("values", {})), flat(y.get("values", {}))
        lines = []
        for k in sorted(set(va) | set(vb)):
            if not a.all and k.split(".")[-1] in NOISY or (not a.all and k.split(".")[0] in NOISY):
                continue
            p, q = va.get(k), vb.get(k)
            if p == q:
                continue
            if isinstance(p, list) and isinstance(q, list):
                sp, sq = [json.dumps(e) for e in p], [json.dumps(e) for e in q]
                add = [e for e in sq if e not in sp]
                rem = [e for e in sp if e not in sq]
                if not add and not rem:
                    continue
                if add:
                    lines.append(f"    {k}: + {fmt(', '.join(add), 150)}")
                if rem:
                    lines.append(f"    {k}: - {fmt(', '.join(rem), 150)}")
            elif isinstance(p, (int, float)) and isinstance(q, (int, float)) and not isinstance(p, bool) and not isinstance(q, bool):
                if not a.all and p != 0 and abs(q - p) / abs(p) < a.tolerance:
                    continue
                lines.append(f"    {k}: {p} -> {q} ({'+' if q - p >= 0 else ''}{round(q - p, 2)})")
            else:
                lines.append(f"    {k}: {fmt(p, 60)} -> {fmt(q, 60)}")
        if lines:
            n += 1
            print(f"  {i}")
            print("\n".join(lines))
    if n == 0:
        print("   (none)")

    only_a = [i for i in ra if i not in rb]
    only_b = [i for i in rb if i not in ra]
    if only_a or only_b:
        print("\n== Checks only in one report ==")
        for i in only_a:
            print(f"  only A: {i} ({ra[i]['status']})")
        for i in only_b:
            print(f"  only B: {i} ({rb[i]['status']})")


def batlog_cmd(serial, cmd, extra=()):
    out = adb(["shell", "am", "broadcast", "-n", f"{PKG}/.batlog.BatLogCmd", "--es", "cmd", cmd] + list(extra), serial, check=False, timeout=180)
    data = out.split('data="', 1)[1].rsplit('"', 1)[0] if 'data="' in out else out.strip()
    return data


def batlog_pull(serial, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    for d in REMOTE_DIRS[:2]:
        data = adb_cat(serial, f"{d}/batlog-latest.json")
        if data.strip().startswith("{"):
            break
    else:
        data = adb(["exec-out", "run-as", PKG, "cat", "files/batlog/reports/batlog-latest.json"], serial, check=False)
        d = None
        if not data.strip().startswith("{"):
            sys.exit("no battery log report on the phone yet")
    rep = json.loads(data)
    stamp = rep.get("started", "")[:16].replace(":", "").replace("-", "").replace("T", "-")
    name = f"{rep.get('device', {}).get('device', 'dev')}-batlog-{stamp}"
    js = os.path.join(out_dir, name + ".json")
    with open(js, "w") as f:
        f.write(data)
    txt = os.path.join(out_dir, name + ".txt")
    t = adb_cat(serial, f"{d}/batlog-latest.txt") if d else ""
    with open(txt, "w") as f:
        f.write(t or "\n".join(rep.get("summary", [])) + "\n")
    return js, txt


def batlog_show(path):
    if path.endswith(".json"):
        rep = load(path)
        txt = os.path.splitext(path)[0] + ".txt"
        if os.path.exists(txt):
            path = txt
        else:
            print("\n".join(rep.get("summary", [])))
            return
    with open(path) as f:
        text = f.read()
    # Header + summary + the drain tables; the rest stays in the file.
    cut = text.find("\nAPPS ")
    print(text if cut < 0 else text[:cut] + f"\n... full report: {path}")


def cmd_batlog(a):
    if a.action == "start":
        extra = ["--ei", "minutes", str(a.minutes)]
        if a.interval:
            extra += ["--ei", "interval_s", str(a.interval)]
        print(batlog_cmd(a.serial, "start", extra))
    elif a.action in ("stop", "status", "disarm"):
        print(batlog_cmd(a.serial, a.action))
    elif a.action == "pull":
        js, txt = batlog_pull(a.serial, a.out)
        print(f"saved {js}\n      {txt}\n")
        batlog_show(js)
    elif a.action == "show":
        if not a.file:
            sys.exit("batlog show FILE.json|txt")
        batlog_show(a.file)


def cmd_fastcharge(a):
    """Fast charge check: start on the phone (unless --pull-only), wait for the report, pull it, print the top."""
    def latest():
        for d in REMOTE_DIRS[:2]:
            t = adb_cat(a.serial, f"{d}/fastcharge-latest.txt")
            if t.startswith("HW Test"):
                return t
        return adb(["exec-out", "run-as", PKG, "cat", "files/fastcharge/fastcharge-latest.txt"], a.serial, check=False)
    before = latest() if not a.pull_only else None
    if not a.pull_only:
        print(batlog_cmd(a.serial, "fastcharge"))
        print("plug the charger in now if it is not; waiting for the report (up to ~3 min) ...")
        deadline = time.time() + 200
        while time.time() < deadline:
            time.sleep(5)
            t = latest()
            if t.startswith("HW Test") and t != before:
                break
        else:
            sys.exit("no new report; check the phone")
    t = latest()
    if not t.startswith("HW Test"):
        sys.exit("no fast charge report on the phone yet")
    os.makedirs(a.out, exist_ok=True)
    m = re.search(r"Started (\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)", t)
    stamp = "".join(m.groups()[:3]) + "-" + "".join(m.groups()[3:]) if m else time.strftime("%Y%m%d-%H%M")
    path = os.path.join(a.out, f"fastcharge-{stamp}.txt")
    with open(path, "w") as f:
        f.write(t)
    cut = t.find("\nRAW VALUES")
    print(t if cut < 0 else t[:cut])
    print(f"saved {path}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("-s", "--serial", default=os.environ.get("ANDROID_SERIAL"))
    sub = p.add_subparsers(dest="cmd", required=True)

    i = sub.add_parser("install"); i.add_argument("apk", nargs="?"); i.set_defaults(fn=cmd_install)

    r = sub.add_parser("run")
    r.add_argument("-o", "--out", default="reports")
    r.add_argument("--label", help="name part for the saved file (default: build id)")
    r.add_argument("--install", action="store_true", help="install the APK first")
    r.add_argument("--apk")
    r.add_argument("--only", help="comma-separated check id prefixes, e.g. wifi,bt,camera")
    r.add_argument("--skip", help="comma-separated check id prefixes to skip")
    r.add_argument("--user-timeout", type=int, help="seconds to wait for user actions (default 25)")
    for name in ("interactive", "disruptive", "mobile-data", "biometric"):
        g = r.add_mutually_exclusive_group()
        g.add_argument(f"--{name}", dest=name.replace("-", "_"), action="store_true", default=None)
        g.add_argument(f"--no-{name}", dest=name.replace("-", "_"), action="store_false")
    r.set_defaults(fn=cmd_run)

    pl = sub.add_parser("pull"); pl.add_argument("-o", "--out", default="reports"); pl.add_argument("--label"); pl.set_defaults(fn=cmd_pull)
    sh = sub.add_parser("show"); sh.add_argument("report"); sh.set_defaults(fn=cmd_show)
    d = sub.add_parser("diff")
    d.add_argument("a"); d.add_argument("b")
    d.add_argument("--all", action="store_true", help="also show noisy per-run values")
    d.add_argument("--tolerance", type=float, default=0.25, help="ignore numeric changes below this fraction (default 0.25)")
    d.set_defaults(fn=cmd_diff)

    b = sub.add_parser("batlog", help="overnight battery log")
    b.add_argument("action", choices=["start", "status", "stop", "disarm", "pull", "show"])
    b.add_argument("file", nargs="?")
    b.add_argument("--minutes", type=int, default=0, help="stop after N minutes (default: at plug-in)")
    b.add_argument("--interval", type=int, help="sample interval in seconds (default 900)")
    b.add_argument("-o", "--out", default="reports")
    b.set_defaults(fn=cmd_batlog)

    fc = sub.add_parser("fastcharge", help="fast charge check (60 s after plug-in), pull and print the report")
    fc.add_argument("--pull-only", action="store_true", help="only pull the latest report")
    fc.add_argument("-o", "--out", default="reports")
    fc.set_defaults(fn=cmd_fastcharge)

    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
