#!/usr/bin/env python3
"""Android Sensor Lab V1.0 - session data validator (stdlib only).

Usage:
    python tools/validate_session.py <session_dir> [--json-out report.json]

Validates directory structure, CSV headers, row counts, manifest hash and
timestamp/clock invariants of a recorded session. Exit code 0 = all checks
passed (warnings allowed), 1 = at least one failure.
"""
import csv
import hashlib
import json
import os
import sys

FAILS = []
WARNS = []
CHECKS = []


def check(cond, name, detail=""):
    CHECKS.append((bool(cond), name, detail))
    if not cond:
        FAILS.append(name + ((" :: " + detail) if detail else ""))
    return bool(cond)


def warn(cond, name, detail=""):
    if not cond:
        WARNS.append(name + ((" :: " + detail) if detail else ""))


SENSOR_HEADER_PREFIX = ["seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos", "accuracy"]
GNSS_LOCATION_HEADER = [
    "seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos",
    "provider", "utc_time_millis", "elapsed_realtime_nanos_native",
    "latitude_deg", "longitude_deg", "altitude_ellipsoid_m", "has_altitude",
    "msl_altitude_m", "has_msl_altitude", "msl_altitude_accuracy_m",
    "speed_mps", "has_speed", "bearing_deg", "has_bearing",
    "bearing_accuracy_deg", "has_bearing_accuracy",
    "accuracy_horizontal_m", "has_horizontal_accuracy",
    "accuracy_vertical_m", "has_vertical_accuracy",
    "speed_accuracy_mps", "has_speed_accuracy",
    "is_mock", "satellite_count", "satellites_used_in_fix", "ttff_millis",
]
CAMERA_HEADER = [
    "seq", "receive_nanos", "session_elapsed_nanos", "camera_id",
    "image_timestamp_ns", "timestamp_source", "timestamp_source_known", "lens_facing",
    "hardware_level", "format", "width", "height", "file_rel_path", "file_bytes",
    "capture_result_timestamp_ns", "capture_result_timestamp_available", "capture_result_matched",
    "exposure_time_ns", "exposure_time_available", "sensitivity_iso", "sensitivity_available",
    "frame_duration_ns", "frame_duration_available", "rolling_shutter_skew_ns",
    "rolling_shutter_skew_available", "ae_state", "af_state", "request_id",
]
EVENT_HEADER = ["seq", "timestamp_ns", "receive_nanos", "session_elapsed_nanos", "severity", "code", "detail"]


def read_csv(path):
    with open(path, "r", encoding="utf-8", newline="") as f:
        rows = list(csv.reader(f))
    if not rows:
        return [], []
    return rows[0], rows[1:]


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()

def main(session_dir, json_out=None):
    print("=" * 72)
    print("Android Sensor Lab - session validation")
    print("session:", session_dir)
    print("=" * 72)

    check(os.path.isdir(session_dir), "session directory exists")
    required = ["metadata.json", "timebase.json", "session_manifest.json", "device_capabilities.json",
                "quality", "system"]
    for name in required:
        check(os.path.exists(os.path.join(session_dir, name)), "required entry: " + name)

    meta = {}
    try:
        meta = json.load(open(os.path.join(session_dir, "metadata.json"), encoding="utf-8"))
        check(meta.get("schema_version") == 1, "metadata.schema_version == 1")
        check(meta.get("capture_mode") == "foreground_only", "metadata.capture_mode == foreground_only")
    except Exception as e:
        check(False, "metadata.json parses", str(e))

    tb = {}
    try:
        tb = json.load(open(os.path.join(session_dir, "timebase.json"), encoding="utf-8"))
        check(isinstance(tb.get("start_elapsed_realtime_nanos"), int), "timebase.start_elapsed_realtime_nanos present")
        check(isinstance(tb.get("start_utc_millis"), int), "timebase.start_utc_millis present")
        check(bool(tb.get("notes")), "timebase.notes documented")
    except Exception as e:
        check(False, "timebase.json parses", str(e))

    manifest = {}
    try:
        manifest = json.load(open(os.path.join(session_dir, "session_manifest.json"), encoding="utf-8"))
        check(manifest.get("schema_version") == 1, "manifest.schema_version == 1")
        check("counters" in manifest and len(manifest["counters"]) > 0, "manifest.counters present")
    except Exception as e:
        check(False, "session_manifest.json parses", str(e))

    rows_per_file = manifest.get("rows_per_file", {})
    sha_expected = manifest.get("file_sha256", {})
    for rel in sorted(rows_per_file.keys() | sha_expected.keys()):
        path = os.path.join(session_dir, rel)
        if check(os.path.isfile(path), "manifest file exists: " + rel) and rel in sha_expected:
            check(sha256(path) == sha_expected[rel], rel + ": sha256 matches manifest")
    counters = {}
    for c in manifest.get("counters", []):
        counters[c.get("channel_key", "?") + "|" + c.get("modality", "?")] = c

    for modality in ("imu", "environment"):
        d = os.path.join(session_dir, modality)
        if not os.path.isdir(d):
            continue
        for fname in sorted(os.listdir(d)):
            if not fname.endswith(".csv"):
                continue
            rel = modality + "/" + fname
            path = os.path.join(d, fname)
            header, rows = read_csv(path)
            check(header[:5] == SENSOR_HEADER_PREFIX, rel + ": header prefix", str(header[:5]))
            check(len(rows) > 0, rel + ": has rows")
            if rows:
                seqs = [int(r[0]) for r in rows]
                ts = [int(r[1]) for r in rows]
                recv = [int(r[2]) for r in rows]
                check(all(b >= a for a, b in zip(seqs, seqs[1:])), rel + ": seq monotonic")
                check(all(b >= a for a, b in zip(ts, ts[1:])), rel + ": timestamps non-decreasing")
                check(all(r - t >= 0 for t, r in zip(ts, recv)), rel + ": receive >= sample timestamp")
                rate = 1e9 * (len(ts) - 1) / (ts[-1] - ts[0]) if len(ts) > 1 and ts[-1] > ts[0] else 0.0
                print("  %-38s rows=%6d rate=%8.2f Hz  first_ts=%d" % (rel, len(rows), rate, ts[0]))
                warn(rate > 0.5, rel + ": observed rate > 0.5 Hz", "%.3f" % rate)
                if rel in rows_per_file:
                    check(rows_per_file[rel] == len(rows), rel + ": manifest row count matches",
                          "%s vs %s" % (rows_per_file.get(rel), len(rows)))
                check(len(rows[0]) == len(header), rel + ": row width == header width",
                      "%s vs %s" % (len(rows[0]), len(header)))
            print("  %-38s columns=%d" % (rel, len(header)))

    gnss = os.path.join(session_dir, "gnss")
    if os.path.isdir(gnss):
        loc = os.path.join(gnss, "locations.csv")
        if os.path.exists(loc):
            header, rows = read_csv(loc)
            check(header == GNSS_LOCATION_HEADER, "gnss/locations.csv: header matches schema")
            print("  gnss/locations.csv rows=%d" % len(rows))
        for f in ("satellites.csv", "measurements.csv", "clock.csv", "nmea.csv"):
            p = os.path.join(gnss, f)
            if os.path.exists(p):
                header, rows = read_csv(p)
                print("  gnss/%-24s rows=%d columns=%d" % (f, len(rows), len(header)))
            else:
                warn(False, "gnss/" + f + " missing (optional, may be empty indoors)")

    cam = os.path.join(session_dir, "camera")
    camera_config = manifest.get("config") or {}
    if camera_config.get("enable_camera") and camera_config.get("camera_format") == "MP4":
        video = os.path.join(cam, "video.mp4")
        timing = os.path.join(cam, "video_capture.csv")
        if check(os.path.isfile(video), "camera/video.mp4 sealed"):
            check(os.path.getsize(video) > 0, "camera/video.mp4 nonempty")
            size = (manifest.get("bytes_per_file") or {}).get("camera/video.mp4")
            if size is not None:
                check(os.path.getsize(video) == size, "camera/video.mp4 size matches manifest")
        if check(os.path.isfile(timing), "camera/video_capture.csv exists"):
            header, rows = read_csv(timing)
            check(header == ["camera_frame_number", "sensor_timestamp_ns", "received_boottime_ns",
                             "exposure_ns", "sensitivity_iso"], "camera/video_capture.csv header")
            check(all(len(row) == len(header) for row in rows), "camera/video_capture.csv row widths")
            print("  video exposure metadata rows=%d (not paired with MP4 PTS)" % len(rows))
    frames = os.path.join(cam, "frames.csv")
    if os.path.exists(frames):
        header, rows = read_csv(frames)
        check(header == CAMERA_HEADER, "camera/frames.csv: header matches schema")
        print("  camera/frames.csv rows=%d" % len(rows))
        for r in rows:
            rec = dict(zip(header, r))
            rel = rec.get("file_rel_path", "")
            p = os.path.join(session_dir, rel) if rel else ""
            check(os.path.exists(p), "camera frame file exists: " + rel)
            if os.path.exists(p):
                check(os.path.getsize(p) == int(rec["file_bytes"]),
                      "camera frame size matches: " + rel,
                      "%d vs %s" % (os.path.getsize(p), rec["file_bytes"]))
            check(int(rec["image_timestamp_ns"]) > 0, "camera image_timestamp_ns > 0")
            check(int(rec["receive_nanos"]) - int(rec["image_timestamp_ns"]) >= 0,
                  "camera receive >= image timestamp", rel)

    events = os.path.join(session_dir, "system", "events.csv")
    if os.path.exists(events):
        header, rows = read_csv(events)
        check(header == EVENT_HEADER, "system/events.csv: header matches schema")
        print("  system/events.csv rows=%d" % len(rows))
        codes = {}
        for r in rows:
            codes[r[5]] = codes.get(r[5], 0) + 1
        print("  event codes:", json.dumps(codes, ensure_ascii=False))

    qjson = os.path.join(session_dir, "quality", "quality_report.json")
    if os.path.exists(qjson):
        try:
            q = json.load(open(qjson, encoding="utf-8"))
            check(q.get("schema_version") == 1, "quality_report.schema_version == 1")
            print("  quality channels=%d gnss_fixes=%s integrity_events=%s" % (
                len(q.get("channels", [])),
                q.get("gnss", {}).get("location_fixes"),
                q.get("integrity_events")))
        except Exception as e:
            check(False, "quality_report.json parses", str(e))
    else:
        check(False, "quality/quality_report.json exists")
    for name in ("quality_report.txt", "schema.json", "sensor_catalogue.json"):
        check(os.path.exists(os.path.join(session_dir, "quality", name)), "quality/" + name + " exists")

    for key, c in counters.items():
        offered = c.get("offered", 0)
        written = c.get("written", 0)
        dropped = c.get("dropped_queue_full", 0)
        errors = c.get("write_errors", 0)
        check(offered == written + dropped + errors,
              "counter sums for " + key,
              "offered=%s written=%s dropped=%s errors=%s" % (offered, written, dropped, errors))

    print("=" * 72)
    print("checks run: %d, failed: %d, warnings: %d" % (len(CHECKS), len(FAILS), len(WARNS)))
    for f in FAILS:
        print("  FAIL:", f)
    for w in WARNS:
        print("  WARN:", w)
    result = {"session": session_dir, "checks": len(CHECKS), "failures": FAILS, "warnings": WARNS,
              "manifest": {k: manifest.get(k) for k in ("session_id", "duration_seconds", "completed_cleanly")},
              "rows_per_file": rows_per_file}
    if json_out:
        with open(json_out, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=2)
        print("json report:", json_out)
    print("RESULT:", "PASS" if not FAILS else "FAIL")
    return 0 if not FAILS else 1


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    out = None
    if "--json-out" in sys.argv:
        out = sys.argv[sys.argv.index("--json-out") + 1]
    sys.exit(main(sys.argv[1], out))
