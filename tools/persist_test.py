#!/usr/bin/env python3
"""End-to-end persistence check for the BOOX whiteboard server (#20).

Usage:  python tools/persist_test.py [host:port]     (default 127.0.0.1:18080)

Flow:
  1. GET / must return 200; read the "ver" frame from GET /stream (max 1.5 s)
     and print the UI version string.
  2. Create one web stroke via POST /api/ev ("s" with 2 points, two "p" frames,
     "e") and one sticky note via POST /api/note (op "add"), remembering the
     stroke id / first point / colour and the note id.
  3. Sleep 3.5 s so the debounced flush (2 s after the last mutation) fires.
  4. Restart the app over adb: force-stop (onPause blocking flush), start
     .MainActivity, wait ~7 s, re-create the port forward.
  5. GET /api/notes (retried up to 10 s while the server comes back) must return
     the note with the SAME id and text. A fresh /stream snapshot (frames with
     "sn":1, max 2 s; supports both per-stroke "start" frames and compact
     "snap" chunks) must contain the stroke with the remembered id, first point
     and colour.
  6. Prints PASS/FAIL lines, a summary and exits 0 only if every check passed.
     The board.json size via `run-as` is printed for information only.

Environment: adb at the Android SDK default location (or on PATH), device
serial e5775c75, debug build of pl.teczar.onyxspike so `run-as` works, and the
app's HTTP port forwarded to the host (default 18080 -> tablet 8080).

Standard library only (urllib, json, subprocess, time, ...).
"""
import json
import os
import re
import subprocess
import sys
import threading
import time
import traceback
import urllib.error
import urllib.request
from urllib.parse import urlsplit

ADB = os.path.expanduser("~/AppData/Local/Android/Sdk/platform-tools/adb.exe")
if not os.path.exists(ADB):
    ADB = "adb"
SERIAL = "e5775c75"
PKG = "pl.teczar.onyxspike"
ACTIVITY = PKG + "/.MainActivity"
BOARD_REL = "files/board/board.json"

NOTE_TEXT = "persist test"
NOTE_BODY = {
    "op": "add",
    "uid": "ptest",
    "cid": "ptest-1",
    "pg": 0,
    "x": 500,
    "y": 500,
    "w": 220,
    "h": 140,
    "c": "#1b6ef3",
    "text": NOTE_TEXT,
}

STROKE_COLOUR = "#1b6ef3"
STROKE_FIRST_POINT = (123.4, 234.5)
STROKE_POINTS = (STROKE_FIRST_POINT, (133.4, 244.5), (143.4, 254.5), (153.4, 264.5))
POINT_TOLERANCE = 0.06          # server rounds coordinates to 0.1

FLUSH_WAIT_S = 3.5
RESTART_WAIT_S = 7.0
READY_WAIT_S = 10.0
VER_STREAM_S = 1.5
SNAP_STREAM_S = 2.0

BASE = "http://" + (sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1:18080")
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond)))
    line = ("PASS " if cond else "FAIL ") + name
    if detail:
        line += " - " + short(str(detail), 180)
    print(line, flush=True)


def short(text, limit=140):
    text = " ".join(str(text).split())
    if len(text) > limit:
        return text[:limit - 3] + "..."
    return text


# --------------------------------------------------------------------- HTTP

def http_get(url, timeout=3.0):
    """Returns (status_or_None, body_bytes, error_text)."""
    req = urllib.request.Request(url, method="GET", headers={
        "Cache-Control": "no-cache",
        "User-Agent": "persist_test/1.0",
    })
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read(), None
    except urllib.error.HTTPError as e:
        try:
            body = e.read()
        except Exception:
            body = b""
        return e.code, body, None
    except Exception as e:
        return None, b"", "%s: %s" % (type(e).__name__, e)


def post_json(path, obj, timeout=5.0):
    """POST a JSON object; returns (status_or_None, response_text)."""
    data = json.dumps(obj).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, method="POST", headers={
        "Content-Type": "application/json",
        "User-Agent": "persist_test/1.0",
    })
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        try:
            text = e.read().decode("utf-8", "replace")
        except Exception:
            text = ""
        return e.code, text
    except Exception as e:
        return None, "%s: %s" % (type(e).__name__, e)


def parse_obj(text):
    """Parses a JSON object from text; returns dict or None."""
    try:
        value = json.loads(text)
    except Exception:
        return None
    return value if isinstance(value, dict) else None


def is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


# -------------------------------------------------------------------- adb

def adb(args, timeout=30):
    """Runs adb with the device serial; returns (returncode, stdout, stderr)."""
    cmd = [ADB, "-s", SERIAL] + list(args)
    try:
        p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                           timeout=timeout)
        return (p.returncode,
                p.stdout.decode("utf-8", "replace"),
                p.stderr.decode("utf-8", "replace"))
    except Exception as e:
        return -1, "", "%s: %s" % (type(e).__name__, e)


def board_size():
    """Informational: size of board.json on the device via run-as; never raises."""
    attempts = (
        (["shell", "run-as", PKG, "stat", "-c", "%s", BOARD_REL], r"(\d+)"),
        (["shell", "run-as", PKG, "ls", "-l", BOARD_REL], r"\s(\d+)\s+\d{4}-\d{2}-\d{2}\s"),
        (["shell", "run-as", PKG, "wc", "-c", BOARD_REL], r"(\d+)"),
    )
    last = "no attempt"
    for args, pattern in attempts:
        rc, out, err = adb(args, timeout=20)
        text = (out or "") + ("\n" + err if err and err.strip() else "")
        if rc == 0:
            m = re.search(pattern, text)
            if m:
                size = int(m.group(1))
                return size, "%d bytes" % size
        last = short(text) or ("exit %s" % rc)
    return None, "unavailable (%s)" % last


# ------------------------------------------------------------------ stream

class StreamCapture(threading.Thread):
    """Reads /stream for a fixed budget and collects parsed SSE data frames."""

    def __init__(self, base, seconds):
        super().__init__(daemon=True)
        self.base = base
        self.seconds = max(0.2, float(seconds))
        self.frames = []
        self.status = None
        self.connect_error = None
        self.stop = False
        self._opened = threading.Event()
        self._deadline = 0.0

    def run(self):
        req = urllib.request.Request(self.base + "/stream", headers={
            "Accept": "text/event-stream",
            "Cache-Control": "no-cache",
            "User-Agent": "persist_test/1.0",
        })
        try:
            resp = urllib.request.urlopen(req, timeout=self.seconds + 1.0)
        except Exception as e:
            self.connect_error = "%s: %s" % (type(e).__name__, e)
            self._opened.set()
            return
        try:
            self.status = resp.status
            self._deadline = time.monotonic() + self.seconds
            self._opened.set()
            sock = None
            try:
                sock = resp.fp.raw._sock          # CPython urllib internals, best effort
            except Exception:
                sock = None
            data_lines = []
            while not self.stop and time.monotonic() < self._deadline:
                if sock is not None:
                    rem = self._deadline - time.monotonic()
                    if rem <= 0:
                        break
                    try:
                        sock.settimeout(max(0.05, rem))
                    except Exception:
                        sock = None
                try:
                    raw = resp.readline()
                except Exception:
                    break                          # socket timeout at the budget end
                if not raw:
                    break                          # server closed the stream
                line = raw.decode("utf-8", "replace").rstrip("\r\n")
                if not line:
                    if data_lines:
                        payload = "\n".join(data_lines)
                        data_lines = []
                        try:
                            obj = json.loads(payload)
                        except Exception:
                            obj = None
                        if isinstance(obj, dict):
                            self.frames.append(obj)
                    continue
                if line.startswith(":"):
                    continue                       # keep-alive comment
                field, _, value = line.partition(":")
                if field == "data":
                    if value.startswith(" "):
                        value = value[1:]
                    data_lines.append(value)
        except Exception:
            pass
        finally:
            try:
                resp.close()
            except Exception:
                pass


def collect_stream(base, seconds, connect_wait=10.0):
    """Opens /stream, retrying refused connections every 0.5 s until connect_wait."""
    deadline = time.monotonic() + max(0.0, connect_wait)
    while True:
        cap = StreamCapture(base, seconds)
        cap.start()
        cap._opened.wait(seconds + 2.0)
        if cap.status is not None:
            cap.join(seconds + 0.6)
            cap.stop = True
            cap.join(0.3)
            return cap
        cap.stop = True
        if time.monotonic() >= deadline:
            return cap
        time.sleep(0.5)


def extract_snapshot_strokes(frames):
    """id -> {x, y, c} (first point) from snapshot frames ("sn":1).

    Supports both shapes: per-stroke "start" frames flagged "sn":1 (v10-v12
    style replay) and compact "snap" chunk frames with a "strokes" array whose
    points are a flat [x0,y0,x1,y1,...] list (design A7).
    """
    out = {}
    for f in frames:
        if f.get("sn") != 1:
            continue
        kind = f.get("t")
        if kind == "snap":
            strokes = f.get("strokes")
            if isinstance(strokes, list):
                for s in strokes:
                    if not isinstance(s, dict):
                        continue
                    sid = s.get("id")
                    if sid is None:
                        continue
                    pts = s.get("pts")
                    if isinstance(pts, list) and len(pts) >= 2:
                        x, y = pts[0], pts[1]
                    else:
                        x, y = s.get("x"), s.get("y")
                    out[sid] = {"x": x, "y": y, "c": s.get("c")}
        elif kind == "start":
            sid = f.get("id")
            if sid is not None:
                out[sid] = {"x": f.get("x"), "y": f.get("y"), "c": f.get("c")}
    return out


# -------------------------------------------------------------------- main

def main():
    port = 18080
    try:
        parts = urlsplit(BASE)
        if parts.port:
            port = parts.port
    except Exception:
        pass

    print("INFO base=%s adb=%s serial=%s" % (BASE, ADB, SERIAL), flush=True)

    # ---- 1. viewer page + UI version from the stream prelude
    status, body, err = http_get(BASE + "/")
    check("GET / returns 200", status == 200,
          "status=%s%s" % (status, " " + err if err else ""))

    cap = collect_stream(BASE, VER_STREAM_S, connect_wait=5.0)
    ver = next((f for f in cap.frames if f.get("t") == "ver"), None)
    version = None
    if ver is not None:
        version = ver.get("v") or ver.get("ver")
    check("stream delivers ver frame", ver is not None,
          ("UI version: %s" % version) if ver is not None
          else (cap.connect_error or "no ver frame in %.1f s" % VER_STREAM_S))

    # ---- 2. create one web stroke: s (2 pts), 2 p frames, e
    cid = "ptest-%d" % int(time.time() * 1000)
    p0, p1, p2, p3 = STROKE_POINTS
    status, body = post_json("/api/ev", {
        "t": "s", "cid": cid, "uid": "ptest", "pg": 0,
        "c": STROKE_COLOUR, "w": 3.0,
        "pts": [[p0[0], p0[1]], [p1[0], p1[1]]],
    })
    res = parse_obj(body) or {}
    stroke_id = res.get("id")
    start_ok = status == 200 and res.get("ok") is True and is_int(stroke_id)
    check("stroke start returns id", start_ok, "id=%r status=%s body=%s" % (stroke_id, status, short(body)))
    if not is_int(stroke_id):
        stroke_id = None

    for idx, (off, pt) in enumerate(((2, p2), (3, p3)), 1):
        status, body = post_json("/api/ev", {
            "t": "p", "cid": cid, "off": off, "pts": [[pt[0], pt[1]]],
        })
        res = parse_obj(body) or {}
        check("p frame %d accepted" % idx,
              status == 200 and res.get("ok") is True,
              "status=%s body=%s" % (status, short(body)))

    status, body = post_json("/api/ev", {"t": "e", "cid": cid})
    res = parse_obj(body) or {}
    check("e frame accepted", status == 200 and res.get("ok") is True,
          "status=%s body=%s" % (status, short(body)))

    # ---- 2b. create one sticky note
    status, body = post_json("/api/note", NOTE_BODY)
    res = parse_obj(body) or {}
    note_id = res.get("id")
    note_ok = status == 200 and res.get("ok") is True and is_int(note_id)
    check("note add returns id", note_ok, "id=%r status=%s body=%s" % (note_id, status, short(body)))
    if not is_int(note_id):
        note_id = None

    # ---- 3. debounce window (2 s after last mutation)
    print("INFO sleeping %.1f s for debounced flush" % FLUSH_WAIT_S, flush=True)
    time.sleep(FLUSH_WAIT_S)
    _, detail = board_size()
    print("INFO board.json after flush: %s" % detail, flush=True)

    # ---- 4. restart the app via adb
    rc, out, err = adb(["shell", "am", "force-stop", PKG])
    check("adb force-stop", rc == 0, short((out + " " + err).strip()))

    rc, out, err = adb(["shell", "am", "start", "-n", ACTIVITY])
    started = rc == 0 and "Error" not in (out + err)
    check("adb start %s" % ACTIVITY, started, short((out + " " + err).strip()))

    print("INFO waiting %.1f s for app start + board load" % RESTART_WAIT_S, flush=True)
    time.sleep(RESTART_WAIT_S)

    fwd = "tcp:%d" % port
    rc, out, err = adb(["forward", fwd, "tcp:8080"])
    check("adb forward %s tcp:8080" % fwd, rc == 0, short((out + " " + err).strip()))

    # ---- 5a. GET /api/notes, retried while the server comes back
    notes = None
    last_err = "timeout"
    ready_s = None
    t0 = time.monotonic()
    deadline = t0 + READY_WAIT_S
    while time.monotonic() < deadline:
        status, body, err = http_get(BASE + "/api/notes", timeout=1.5)
        if status == 200:
            obj = parse_obj(body.decode("utf-8", "replace"))
            if obj is not None and isinstance(obj.get("notes"), list):
                notes = obj["notes"]
                ready_s = time.monotonic() - t0
                break
            last_err = "bad body: %s" % short(body.decode("utf-8", "replace"), 60)
        else:
            last_err = err or ("status=%s" % status)
        time.sleep(0.5)

    check("GET /api/notes reachable after restart",
          notes is not None,
          ("after %.1f s, %d note(s)" % (ready_s, len(notes))) if notes is not None else last_err)

    found = None
    if notes is not None and note_id is not None:
        found = next((n for n in notes
                      if isinstance(n, dict) and n.get("id") == note_id), None)
    check("note survives restart with same id", found is not None,
          "expected id=%r, notes=%s" % (note_id,
                                        "None" if notes is None else [n.get("id") for n in notes if isinstance(n, dict)]))
    if found is not None:
        check("note text preserved", found.get("text") == NOTE_TEXT, "text=%r" % (found.get("text"),))
    else:
        check("note text preserved", False, "note id=%r not found" % (note_id,))

    # ---- 5b. fresh /stream snapshot ("sn":1)
    cap = collect_stream(BASE, SNAP_STREAM_S, connect_wait=READY_WAIT_S)
    snap_frames = [f for f in cap.frames if f.get("sn") == 1]
    check("GET /stream reachable after restart", cap.status == 200,
          "status=%s%s" % (cap.status,
                           " " + cap.connect_error if cap.connect_error else
                           " frames=%d snapshot=%d" % (len(cap.frames), len(snap_frames))))

    snap = extract_snapshot_strokes(cap.frames)
    rec = snap.get(stroke_id) if stroke_id is not None else None
    check("snapshot contains stroke id=%r" % (stroke_id,), rec is not None,
          "snapshot strokes=%d, snapshot frames=%d, all frames=%d"
          % (len(snap), len(snap_frames), len(cap.frames)))

    if rec is not None:
        try:
            dx = abs(float(rec.get("x")) - p0[0])
            dy = abs(float(rec.get("y")) - p0[1])
            point_ok = dx <= POINT_TOLERANCE and dy <= POINT_TOLERANCE
        except (TypeError, ValueError):
            point_ok = False
        check("snapshot stroke first point matches",
              point_ok,
              "got (%r, %r), expected (%s, %s)" % (rec.get("x"), rec.get("y"), p0[0], p0[1]))
        colour_ok = isinstance(rec.get("c"), str) and rec["c"].lower() == STROKE_COLOUR.lower()
        check("snapshot stroke colour matches", colour_ok,
              "got %r, expected %s" % (rec.get("c"), STROKE_COLOUR))
    else:
        check("snapshot stroke first point matches", False, "stroke not in snapshot")
        check("snapshot stroke colour matches", False, "stroke not in snapshot")

    # ---- 6. informational board.json size after restart + summary
    _, detail = board_size()
    print("INFO board.json after restart: %s" % detail, flush=True)

    passed = sum(1 for _, ok in RESULTS if ok)
    total = len(RESULTS)
    print("\n%d/%d checks passed" % (passed, total), flush=True)
    return 0 if total > 0 and passed == total else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except Exception as exc:
        print("FAIL unexpected error: %s: %s" % (type(exc).__name__, exc), flush=True)
        traceback.print_exc()
        sys.exit(1)
