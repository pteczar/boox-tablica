#!/usr/bin/env python3
"""Integration checks for the object layer (docs/design-select-move.md STEP 1 + STEP 2, server side).

Usage:  python tools/obj_test.py [host:port]    (default 127.0.0.1:18080)

Runs against a live server (adb forward tcp:18080 tcp:8080) and prints PASS/FAIL lines.
Uses only the standard library. Expects a quiescent board (no other writer while it runs):
the `.seq +1` checks are exact. Everything this script creates is deleted again at the end.

Covered acceptance criteria (design §9, step 1, server-side ones):
  1. move -> {"ok":true,"n":1}; /api/objects .seq +1; exactly one "obj move" frame, zero "pt" frames
  2. ids:[999999] -> n:0, .seq unchanged; dx:9000 -> clamped dx, objects stay inside [-500,8000]^2
  4. marquee multi-id -> a single "obj move" frame carrying every id
  5. note resize via POST /api/obj {"op":"set"} -> a "note" set frame with the new w/h
  3.4 del scans strokes + notes + objects in one "del" frame
  8.1 snapshot order: notes -> objects -> strokes (sn:1); stroke pts shifted in place
  plus: GET /api/objects shape, /api/objects vs /api/obj prefix routing, 400/413 handling.

Step 2 (arrows, §4 / §9 step 2):
  add k:arrow with attach -> {ok:id}, attach validated (unknown or arrow ids -> null), endpoints
  snapped to the bbox borders (MARGIN 6 outside); set on an arrow re-snaps attached ends, an
  identical retry burns no seq, dragging an end > SNAP away detaches and dragging it back
  re-attaches; moving an attached note puts the new endpoints of the arrow in `upd` of the same
  single move frame (moving an unattached object yields no upd); moving an arrow together with
  its attached note keeps the offset and re-attaches; del of an attached note is one `del` frame
  only with the arrow endpoints frozen, and a later set detaches; the 301st object -> 507
  too_many_objects; restart restores endpoints + attach via board.json.

Restart check: uses adb like tools/persist_test.py (serial e5775c75, debug build, port forward).
It runs automatically when adb sees the device and the target is a local forwarded port; set
OBJ_TEST_RESTART=0 to skip it, OBJ_TEST_SERIAL / OBJ_TEST_ADB to override.
"""
import json
import math
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from urllib.parse import urlsplit

BASE = "http://" + (sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1:18080")
RESULTS = []

# ---- restart support (same adb setup as tools/persist_test.py) ----
ADB = os.environ.get("OBJ_TEST_ADB") or os.path.expanduser(
    "~/AppData/Local/Android/Sdk/platform-tools/adb.exe")
if not os.path.exists(ADB):
    ADB = "adb"
SERIAL = os.environ.get("OBJ_TEST_SERIAL", "e5775c75")
PKG = "pl.teczar.onyxspike"
ACTIVITY = PKG + "/.MainActivity"
RESTART_MODE = os.environ.get("OBJ_TEST_RESTART", "auto")
FLUSH_WAIT_S = 2.6          # debounce is 2 s after the last mutation
RESTART_WAIT_S = 12.0

# ---- §4.4 reference implementation (same numbers as BoardServer / viewer / tablet) ----
MARGIN = 6.0


def adb(args, timeout=30):
    try:
        p = subprocess.run([ADB, "-s", SERIAL] + list(args), stdout=subprocess.PIPE,
                           stderr=subprocess.PIPE, timeout=timeout)
        return (p.returncode, p.stdout.decode("utf-8", "replace"),
                p.stderr.decode("utf-8", "replace"))
    except Exception as e:
        return -1, "", "%s: %s" % (type(e).__name__, e)


def restart_possible():
    if RESTART_MODE == "0":
        return False, "OBJ_TEST_RESTART=0"
    parts = urlsplit(BASE)
    if parts.hostname not in ("127.0.0.1", "localhost"):
        return False, "BASE is not a local forwarded port"
    rc, out, err = adb(["get-state"], timeout=10)
    if rc != 0 or "device" not in out:
        return False, "adb device %s not ready: %s" % (SERIAL, (out + " " + err).strip()[:80])
    return True, ""


def restart_app(port, timeout=RESTART_WAIT_S):
    adb(["shell", "am", "force-stop", PKG])
    adb(["shell", "am", "start", "-n", ACTIVITY])
    adb(["forward", "tcp:%d" % port, "tcp:8080"])
    t0 = time.time()
    while time.time() - t0 < timeout:
        try:
            o = get_json("/api/objects", timeout=2)
            if isinstance(o, dict) and isinstance(o.get("objects"), list):
                return True, "up after %.1f s" % (time.time() - t0)
        except Exception:
            pass
        time.sleep(0.5)
    return False, "no answer in %.1f s" % timeout


def jround(v):
    """Java Math.round(v*10)/10 (floor(x+0.5), 0.1 world units) — server r1 / viewer r1."""
    return math.floor(float(v) * 10.0 + 0.5) / 10.0


def edge_point(b, tx, ty):
    cx = b["x"] + b["w"] / 2.0
    cy = b["y"] + b["h"] / 2.0
    dx = tx - cx
    dy = ty - cy
    if abs(dx) < 1e-6 and abs(dy) < 1e-6:
        return [cx, cy]
    hw = b["w"] / 2.0 + MARGIN
    hh = b["h"] / 2.0 + MARGIN
    k = min(hw / max(1e-6, abs(dx)), hh / max(1e-6, abs(dy)))
    return [cx + dx * k, cy + dy * k]


def arrow_ends(a, bbox_of):
    """§4.4 pure function: bbox_of(id) -> note/shape {x,y,w,h} or None (dangling/inert)."""
    at = a.get("attach") or {}
    A = bbox_of(at.get("a")) if at.get("a") else None
    B = bbox_of(at.get("b")) if at.get("b") else None
    x1, y1, x2, y2 = a["x1"], a["y1"], a["x2"], a["y2"]
    cA = [A["x"] + A["w"] / 2.0, A["y"] + A["h"] / 2.0] if A else [x1, y1]
    cB = [B["x"] + B["w"] / 2.0, B["y"] + B["h"] / 2.0] if B else [x2, y2]
    if A:
        x1, y1 = edge_point(A, cB[0] if B else x2, cB[1] if B else y2)
    if B:
        x2, y2 = edge_point(B, cA[0] if A else x1, cA[1] if A else y1)
    return [jround(x1), jround(y1), jround(x2), jround(y2)]


def bbox_map(o):
    """id -> {x,y,w,h} for every live note and shape (arrows never attach to arrows/strokes)."""
    m = {n["id"]: {"x": n["x"], "y": n["y"], "w": n["w"], "h": n["h"]}
         for n in o.get("notes", [])}
    for x in o.get("objects", []):
        if x.get("k") != "arrow":
            m[x["id"]] = {"x": x["x"], "y": x["y"], "w": x["w"], "h": x["h"]}
    return m


def objs_by_id(o):
    return {x["id"]: x for x in o.get("objects", [])}


def ends_close(got, exp, tol=0.051):
    try:
        vals = [float(got["x1"]), float(got["y1"]), float(got["x2"]), float(got["y2"])]
    except (KeyError, TypeError, ValueError):
        return False
    return all(abs(vals[i] - float(exp[i])) <= tol for i in range(4))


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond)))
    print(("PASS " if cond else "FAIL ") + name + ((" — " + str(detail)) if detail else ""))


def post(path, obj=None, raw=None, timeout=5):
    data = raw if raw is not None else json.dumps(obj).encode()
    req = urllib.request.Request(BASE + path, data=data, method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def get_json(path, timeout=5):
    with urllib.request.urlopen(BASE + path, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def viewer_ver():
    """UI version declared by the served viewer.html (invariant: stream ver == viewer VER; no literals)."""
    try:
        with urllib.request.urlopen(BASE + "/", timeout=3) as r:
            html = r.read().decode("utf-8", "replace")
        m = re.search(r"const VER = '([^']+)'", html)
        return m.group(1) if m else None
    except Exception:
        return None


def jobj(text):
    try:
        return json.loads(text) if text.startswith("{") else {}
    except Exception:
        return {}


class SseReader(threading.Thread):
    """Collects data frames (JSON) and their SSE ids from /stream."""

    def __init__(self):
        super().__init__(daemon=True)
        self.frames = []
        self.ids = {}
        self.stop = False

    def run(self):
        try:
            req = urllib.request.Request(BASE + "/stream")
            with urllib.request.urlopen(req, timeout=120) as r:
                cur_id = None
                for raw in r:
                    if self.stop:
                        break
                    line = raw.decode("utf-8", "replace").strip()
                    if line.startswith("id:"):
                        cur_id = line[3:].strip()
                    elif line.startswith("data:"):
                        try:
                            m = json.loads(line[5:].strip())
                        except Exception:
                            continue
                        m["_sse_id"] = cur_id
                        self.frames.append(m)
        except Exception:
            pass


def wait_for(fn, timeout=3.0):
    t0 = time.time()
    while time.time() - t0 < timeout:
        v = fn()
        if v:
            return v
        time.sleep(0.05)
    return None


def tail(sse, idx, t=None):
    fs = sse.frames[idx:]
    return [f for f in fs if f.get("t") == t] if t else fs


def move_frame(sse, idx):
    return wait_for(lambda: next((f for f in sse.frames[idx:]
                                  if f.get("t") == "obj" and f.get("op") == "move"), None))


def main():
    uid = "ot" + str(int(time.time() * 1000))[-6:]
    uid_err = uid + "e"

    sse = SseReader()
    sse.start()
    ver = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "ver"), None))
    check("stream carries ver frame", ver is not None, ver)
    if ver:
        vv = viewer_ver()
        check("ver == viewer VER (" + str(vv) + ")", bool(vv) and ver.get("v") == vv, ver.get("v"))

    # --- 0. GET /api/objects shape (and it is NOT swallowed by the /api/obj prefix) ---
    try:
        o = get_json("/api/objects")
        ok = isinstance(o.get("seq"), int) and isinstance(o.get("notes"), list) and isinstance(o.get("objects"), list)
    except Exception as e:
        o, ok = {}, False
    check("GET /api/objects -> {seq, notes, objects}", ok, sorted(o.keys()))

    # --- setup: one 3-point stroke, two notes ---
    cid = "c-" + uid
    st, body = post("/api/ev", {"t": "s", "cid": cid, "uid": uid, "pg": 0, "c": "#111111", "w": 3.0,
                                "pts": [[100.0, 100.0], [120.0, 110.0], [140.0, 120.0]]})
    sid = jobj(body).get("id")
    post("/api/ev", {"t": "e", "cid": cid})
    check("setup stroke created", bool(sid), body)

    def note_add(x, y):
        s, b = post("/api/note", {"op": "add", "uid": uid, "pg": 0, "x": x, "y": y, "w": 240.0, "h": 120.0,
                                  "c": "#1B6EF3", "text": "obj_test"})
        return jobj(b).get("id")

    n1 = note_add(200.0, 200.0)
    n2 = note_add(500.0, 200.0)
    check("setup notes created", bool(n1) and bool(n2), (n1, n2))
    time.sleep(0.2)

    # --- 1. move a stroke: ok n:1, .seq +1, exactly one obj move frame, zero pt frames ---
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    mc = "m_%s:1" % uid
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [sid], "dx": 10.0, "dy": 0.0, "cid": mc})
    res = jobj(body)
    check("move stroke -> {ok:true,n:1}", st == 200 and res.get("ok") is True and res.get("n") == 1, body)
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    check("exactly one obj move frame", len([f for f in tail(sse, idx, "obj") if f.get("op") == "move"]) == 1,
          [f.get("op") for f in tail(sse, idx, "obj")])
    check("zero pt frames during move", len(tail(sse, idx, "pt")) == 0, len(tail(sse, idx, "pt")))
    o = get_json("/api/objects")
    check("/api/objects .seq +1 after move", o["seq"] == seq0 + 1, (seq0, o["seq"]))
    if mv:
        check("move frame carries ids/dx/dy/uid/cid/ep/seq",
              mv.get("ids") == [sid] and mv.get("dx") == 10.0 and mv.get("dy") == 0.0
              and mv.get("uid") == uid and mv.get("cid") == mc
              and isinstance(mv.get("seq"), int) and mv.get("ep") is not None, mv)
        check("move frame seq == /api/objects .seq", mv.get("seq") == o["seq"], (mv.get("seq"), o["seq"]))

    # the stroke points really moved (fresh snapshot start frame x = 100 + 10)
    snap0 = SseReader()
    snap0.start()
    wait_for(lambda: next((f for f in snap0.frames if f.get("t") == "ver"), None))
    stf = wait_for(lambda: next((f for f in snap0.frames if f.get("t") == "start" and f.get("id") == sid), None), 4.0)
    check("stroke pts shifted server-side (snapshot start x=110.0)", bool(stf) and stf.get("x") == 110.0,
          stf and stf.get("x"))

    # --- 2. unknown id -> n:0, no seq, no frame ---
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [999999], "dx": 10.0, "dy": 0.0})
    check("unknown id -> {ok:true,n:0}", st == 200 and jobj(body) == {"ok": True, "n": 0}, body)
    o = get_json("/api/objects")
    check("unknown id -> .seq unchanged", o["seq"] == seq0, (seq0, o["seq"]))
    time.sleep(0.15)
    check("unknown id -> no obj frame", len(tail(sse, idx, "obj")) == 0)

    # --- 3a. dx 9000 -> MAX_MOVE cap 4000, object still inside the board box ---
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n1], "dx": 9000, "dy": 0})
    check("dx 9000 -> {ok:true,n:1}", st == 200 and jobj(body).get("n") == 1, body)
    mv = move_frame(sse, idx)
    check("dx 9000 -> frame dx clamped to 4000.0", bool(mv) and mv.get("dx") == 4000.0, mv and mv.get("dx"))
    o = get_json("/api/objects")
    note = next((n for n in o["notes"] if n["id"] == n1), None)
    check("note moved to x=4200.0, x+w=4440.0 inside [-500,8000]",
          bool(note) and note["x"] == 4200.0 and note["x"] + note["w"] == 4440.0 and note["x"] + note["w"] <= 8000.0, note)

    # --- 3b. union clamp: the next +4000 right only gets 8000 - 4440 = 3560 ---
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n1], "dx": 4000, "dy": 0})
    mv = move_frame(sse, idx)
    check("union clamp -> frame dx=3560.0", bool(mv) and mv.get("dx") == 3560.0, mv and mv.get("dx"))
    o = get_json("/api/objects")
    note = next((n for n in o["notes"] if n["id"] == n1), None)
    check("note sits at x=7760.0 with x+w=8000.0 (inside the box)",
          bool(note) and note["x"] == 7760.0 and note["x"] + note["w"] == 8000.0
          and note["x"] >= -500.0 and note["y"] >= -500.0 and note["y"] + note["h"] <= 8000.0, note)

    # --- 3c. at the right edge a further +100 is refused: n:0, no seq, no frame ---
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n1], "dx": 100, "dy": 0})
    check("blocked at the right edge -> {ok:true,n:0}", st == 200 and jobj(body) == {"ok": True, "n": 0}, body)
    check("blocked move -> .seq unchanged", get_json("/api/objects")["seq"] == seq0)
    time.sleep(0.15)
    check("blocked move -> no obj frame", len(tail(sse, idx, "obj")) == 0)

    # --- 4. marquee: three ids in one request = one obj move frame, still zero pt frames ---
    idx = len(sse.frames)
    p0 = len(tail(sse, 0, "pt"))
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n1, n2, sid], "dx": -5.0, "dy": 3.0,
                                 "cid": "m_%s:2" % uid})
    check("multi-id move -> {ok:true,n:3}", st == 200 and jobj(body) == {"ok": True, "n": 3}, body)
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    mvs = [f for f in tail(sse, idx, "obj") if f.get("op") == "move"]
    check("multi-id move -> exactly one obj frame with 3 ids",
          len(mvs) == 1 and sorted(mvs[0].get("ids") or []) == sorted([n1, n2, sid]), [f.get("ids") for f in mvs])
    check("multi-id move -> zero pt frames", len(tail(sse, 0, "pt")) == p0)
    o = get_json("/api/objects")
    g1 = next((n for n in o["notes"] if n["id"] == n1), None)
    g2 = next((n for n in o["notes"] if n["id"] == n2), None)
    check("both notes shifted by (-5,+3)",
          bool(g1) and bool(g2) and g1["x"] == 7755.0 and g1["y"] == 203.0
          and g2["x"] == 495.0 and g2["y"] == 203.0, (g1, g2))

    # --- 5. note resize through POST /api/obj {"op":"set"} -> a "note" set frame ---
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "set", "uid": uid, "id": n2, "x": 495.0, "y": 203.0, "w": 320.0, "h": 170.0})
    check("note set via /api/obj -> {ok:true}", st == 200 and jobj(body) == {"ok": True}, body)
    nf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "note" and f.get("op") == "set" and f.get("id") == n2), None))
    check("note set frame carries the new w/h", bool(nf) and nf.get("w") == 320.0 and nf.get("h") == 170.0, nf)
    o = get_json("/api/objects")
    g2 = next((n for n in o["notes"] if n["id"] == n2), None)
    check("/api/objects shows the new note size", bool(g2) and g2["w"] == 320.0 and g2["h"] == 170.0, g2)
    time.sleep(0.15)
    check("no obj frame for a note set", len(tail(sse, idx, "obj")) == 0, [f.get("op") for f in tail(sse, idx, "obj")])

    # identical geometry retry -> ok, no seq, no frame
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "set", "uid": uid, "id": n2, "x": 495.0, "y": 203.0, "w": 320.0, "h": 170.0})
    check("identical note set -> {ok:true}, no seq", st == 200 and jobj(body) == {"ok": True}
          and get_json("/api/objects")["seq"] == seq0, body)
    time.sleep(0.15)
    check("identical note set -> no frame",
          not [f for f in tail(sse, idx) if f.get("t") not in ("view", "cur", "ver")],
          tail(sse, idx))

    # --- 6. add a rect (the obj kinds are accepted in step 1) + snapshot order ---
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "add", "k": "rect", "uid": uid, "pg": 0, "x": 40.0, "y": 60.0,
                                 "w": 300.0, "h": 180.0, "c": "#1B6EF3", "f": 0.15})
    rid = jobj(body).get("id")
    check("add rect -> {ok:true,id:N}", st == 200 and bool(rid), body)
    af = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "add" and f.get("id") == rid), None))
    check("obj add frame is a full rect",
          bool(af) and af.get("k") == "rect" and af.get("x") == 40.0 and af.get("y") == 60.0
          and af.get("w") == 300.0 and af.get("h") == 180.0 and af.get("c") == "#1B6EF3"
          and af.get("f") == 0.15 and af.get("ep") is not None, af)
    o = get_json("/api/objects")
    ro = next((x for x in o["objects"] if x["id"] == rid), None)
    check("/api/objects lists the rect (k, w, f, border bw)",
          bool(ro) and ro.get("k") == "rect" and ro.get("w") == 300.0 and ro.get("h") == 180.0
          and ro.get("f") == 0.15 and ro.get("bw") == 2.0, ro)

    snap = SseReader()
    snap.start()
    wait_for(lambda: next((f for f in snap.frames if f.get("t") == "ver"), None))
    time.sleep(0.8)
    sn = [f for f in snap.frames if f.get("sn") == 1]
    types = [f.get("t") for f in sn]

    def first(t):
        return types.index(t) if t in types else -1

    def last(t):
        return len(types) - 1 - types[::-1].index(t) if t in types else -1

    check("snapshot carries notes, objects and strokes", first("note") >= 0 and first("obj") >= 0 and first("start") >= 0,
          types[:6])
    check("snapshot order: notes -> objects -> strokes",
          first("note") >= 0 and last("note") < first("obj") and last("obj") < first("start"), types)
    check("snapshot re-emits the note with sn:1",
          any(f.get("t") == "note" and f.get("id") == n2 and f.get("sn") == 1 for f in sn))
    check("snapshot re-emits the rect with sn:1",
          any(f.get("t") == "obj" and f.get("id") == rid and f.get("op") == "add" and f.get("sn") == 1 for f in sn))
    stf = next((f for f in sn if f.get("t") == "start" and f.get("id") == sid), None)
    check("snapshot stroke start x=105.0 (100 +10 -5)", bool(stf) and stf.get("x") == 105.0, stf and stf.get("x"))

    # --- 7. del scans strokes, notes and objects in one frame (design §3.4) ---
    idx = len(sse.frames)
    st, body = post("/api/del", {"ids": [n1, rid, sid], "uid": uid})
    check("del -> ok", st == 200 and body.strip() == "ok", body)
    dl = wait_for(lambda: next((f for f in sse.frames[idx:] if f.get("t") == "del" and rid in (f.get("ids") or [])), None))
    time.sleep(0.15)
    dfs = tail(sse, idx, "del")
    check("exactly one del frame", len(dfs) == 1, len(dfs))
    check("del frame covers note + rect + stroke",
          bool(dl) and sorted(dl.get("ids") or []) == sorted([n1, rid, sid]), dl)
    o = get_json("/api/objects")
    check("deleted note gone from /api/objects", not any(n["id"] == n1 for n in o["notes"]))
    check("deleted rect gone from /api/objects", not any(x["id"] == rid for x in o["objects"]))
    check("untouched note still listed", any(n["id"] == n2 for n in o["notes"]), [n["id"] for n in o["notes"]])

    # --- 8. malformed / oversized requests ---
    st, body = post("/api/obj", {"op": "move", "ids": [n2], "dx": 1, "dy": 0})
    check("move without uid -> 400 bad_obj", st == 400 and jobj(body).get("err") == "bad_obj", (st, body))
    st, body = post("/api/obj", {"op": "frobnicate", "uid": uid_err})
    check("unknown op -> 400 bad_obj", st == 400 and jobj(body).get("err") == "bad_obj", (st, body))

    cid2 = "c2-" + uid_err
    st, body = post("/api/ev", {"t": "s", "cid": cid2, "uid": uid_err, "pg": 0, "c": "#111111", "w": 3.0,
                                "pts": [[10.0, 10.0], [20.0, 20.0]]})
    s2 = jobj(body).get("id")
    post("/api/ev", {"t": "e", "cid": cid2})
    st, body = post("/api/obj", {"op": "set", "uid": uid_err, "id": s2, "x": 1.0, "y": 2.0})
    check("set on a stroke -> 400 bad_obj", st == 400 and jobj(body).get("err") == "bad_obj", (st, body))
    st, body = post("/api/obj", raw=json.dumps({"op": "move", "uid": uid_err, "ids": [s2], "dx": 1, "dy": 0,
                                                "pad": "x" * 4200}).encode())
    check("/api/obj body > 4096 B -> 413", st == 413, st)

    # ============================ STEP 2: arrows (design §4 / §9 step 2) ============================
    n3 = note_add(100.0, 500.0)
    n4 = note_add(600.0, 500.0)
    check("arrow setup notes created", bool(n3) and bool(n4) and n3 != n4, (n3, n4))
    time.sleep(0.15)

    # --- arrow add with attach: reply {ok,id}, frame full, endpoints snapped to both bbox borders ---
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": 100.0, "y1": 560.0, "x2": 500.0, "y2": 560.0,
                      "attach": {"a": n3, "b": n4}}, bm.get)
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "add", "k": "arrow", "uid": uid, "pg": 0,
                                 "x1": 100.0, "y1": 560.0, "x2": 500.0, "y2": 560.0,
                                 "c": "#111111", "w": 3.0, "attach": {"a": n3, "b": n4}})
    res = jobj(body)
    aid = res.get("id")
    check("add arrow with attach -> {ok:true,id:N}", st == 200 and res.get("ok") is True
          and isinstance(aid, int) and not isinstance(aid, bool), body)
    af = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "add" and f.get("id") == aid), None))
    check("arrow add frame is a full arrow (k, x1..y2, c, w, attach, ep)",
          bool(af) and af.get("k") == "arrow" and af.get("c") == "#111111" and af.get("w") == 3.0
          and af.get("attach") == {"a": n3, "b": n4} and af.get("ep") is not None
          and af.get("pg") == 0, af)
    check("arrow endpoints snapped to both bbox borders (MARGIN 6: 346,560 -> 594,560)",
          bool(af) and abs(af.get("x1", 0) - 346.0) <= 0.051 and abs(af.get("y1", 0) - 560.0) <= 0.051
          and abs(af.get("x2", 0) - 594.0) <= 0.051 and abs(af.get("y2", 0) - 560.0) <= 0.051
          and ends_close(af, exp), (af, exp))
    o = get_json("/api/objects")
    a1 = objs_by_id(o).get(aid)
    check("/api/objects lists the arrow with k:arrow and attach",
          bool(a1) and a1.get("k") == "arrow" and a1.get("attach") == {"a": n3, "b": n4}
          and ends_close(a1, exp), a1)

    # attach validation on add: an arrow id and an unknown id both become null; endpoints kept
    st, body = post("/api/obj", {"op": "add", "k": "arrow", "uid": uid, "pg": 0,
                                 "x1": 900.0, "y1": 900.0, "x2": 1000.0, "y2": 900.0,
                                 "c": "#1B6EF3", "w": 4.0, "attach": {"a": aid, "b": 987654}})
    a2 = jobj(body).get("id")
    o = get_json("/api/objects")
    a2o = objs_by_id(o).get(a2)
    check("arrow add: arrow/unknown attach ids -> null, endpoints unchanged",
          st == 200 and isinstance(a2, int) and bool(a2o)
          and a2o.get("attach") == {"a": None, "b": None}
          and ends_close(a2o, [900.0, 900.0, 1000.0, 900.0]), a2o)
    post("/api/del", {"ids": [a2], "uid": uid})

    # snapshot round-trip: arrows are re-emitted with attach and sn:1
    snap2 = SseReader()
    snap2.start()
    wait_for(lambda: next((f for f in snap2.frames if f.get("t") == "ver"), None))
    sfa = wait_for(lambda: next((f for f in snap2.frames if f.get("t") == "obj"
                                 and f.get("op") == "add" and f.get("id") == aid
                                 and f.get("sn") == 1), None), 4.0)
    check("snapshot re-emits the arrow with attach (sn:1)",
          bool(sfa) and sfa.get("attach") == {"a": n3, "b": n4} and ends_close(sfa, exp), sfa)
    snap2.stop = True
    time.sleep(0.2)

    # --- arrow set: drag end b > SNAP away -> attach.b null, other end re-snapped ---
    o = get_json("/api/objects")
    a1 = objs_by_id(o)[aid]
    set_body = {"op": "set", "uid": uid, "id": aid, "x1": 100.0, "y1": 560.0,
                "x2": 700.0, "y2": 560.0, "attach": {"a": n3, "b": None}}
    idx = len(sse.frames)
    st, body = post("/api/obj", set_body)
    sf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "set" and f.get("id") == aid), None))
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": 100.0, "y1": 560.0, "x2": 700.0, "y2": 560.0,
                      "attach": {"a": n3, "b": None}}, bm.get)
    a1n = objs_by_id(o).get(aid)
    check("arrow set: drag end > SNAP detaches (attach.b null), full obj set frame",
          st == 200 and jobj(body) == {"ok": True} and bool(sf) and sf.get("k") == "arrow"
          and sf.get("attach") == {"a": n3, "b": None} and "x1" in sf and "y2" in sf, (body, sf))
    check("arrow set: attached end snapped to border, free end at the drag point",
          bool(sf) and ends_close(sf, exp) and bool(a1n) and ends_close(a1n, exp)
          and a1n.get("attach") == {"a": n3, "b": None}, (sf, a1n, exp))

    # identical retry -> ok, no seq, no frame
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = post("/api/obj", set_body)
    time.sleep(0.15)
    check("identical arrow set -> {ok:true}, no seq, no frame",
          st == 200 and jobj(body) == {"ok": True} and get_json("/api/objects")["seq"] == seq0
          and not [f for f in tail(sse, idx) if f.get("t") not in ("view", "cur", "ver")],
          (body, seq0, get_json("/api/objects")["seq"], [f.get("t") for f in tail(sse, idx)]))

    # --- drag end back within SNAP -> re-attaches and snaps to the bbox border ---
    o = get_json("/api/objects")
    a1 = objs_by_id(o)[aid]
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "set", "uid": uid, "id": aid,
                                 "x1": a1["x1"], "y1": a1["y1"], "x2": 720.0, "y2": 560.0,
                                 "attach": {"a": n3, "b": n4}})
    sf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "set" and f.get("id") == aid), None))
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": a1["x1"], "y1": a1["y1"], "x2": 720.0, "y2": 560.0,
                      "attach": {"a": n3, "b": n4}}, bm.get)
    a1n = objs_by_id(o).get(aid)
    check("arrow set: drag back re-attaches (attach.b = n4) and snaps to its border",
          st == 200 and bool(sf) and sf.get("attach") == {"a": n3, "b": n4}
          and bool(a1n) and a1n.get("attach") == {"a": n3, "b": n4}
          and ends_close(a1n, exp) and abs(a1n.get("x2", 0) - 594.0) <= 0.051, (sf, a1n, exp))
    time.sleep(0.2)

    # --- move an unattached note: no upd ---
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n2], "dx": 5.0, "dy": 0.0})
    mv = move_frame(sse, idx)
    check("move unattached note -> n:1 and no upd in the move frame",
          st == 200 and jobj(body) == {"ok": True, "n": 1} and bool(mv) and not mv.get("upd"),
          (body, mv))

    # --- move the attached note: single obj move frame with upd for the arrow endpoints ---
    o = get_json("/api/objects")
    a1 = objs_by_id(o)[aid]
    n3o = next((n for n in o["notes"] if n["id"] == n3), None)
    idx = len(sse.frames)
    p0pts = len(tail(sse, idx, "pt"))
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n3], "dx": 50.0, "dy": 0.0,
                                 "cid": "m_%s:ar1" % uid})
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": a1["x1"], "y1": a1["y1"], "x2": a1["x2"], "y2": a1["y2"],
                      "attach": {"a": n3, "b": n4}}, bm.get)
    n3n = next((n for n in o["notes"] if n["id"] == n3), None)
    a1n = objs_by_id(o).get(aid)
    upds = (mv or {}).get("upd") or []
    u = next((x for x in upds if x.get("id") == aid), None)
    mvs = [f for f in tail(sse, idx, "obj") if f.get("op") == "move"]
    check("move attached note -> one obj move frame, upd carries the arrow's new endpoints",
          st == 200 and jobj(body) == {"ok": True, "n": 1} and bool(mv) and len(mvs) == 1
          and mv.get("ids") == [n3] and mv.get("dx") == 50.0 and mv.get("dy") == 0.0
          and len(upds) == 1 and bool(u) and ends_close(u, exp)
          and len(tail(sse, idx, "pt")) == p0pts,
          (st, len(mvs), len(upds), u, exp, p0pts, len(tail(sse, idx, "pt")), mv))
    check("move attached note -> note +50, arrow stored endpoints match the reference",
          bool(n3o) and bool(n3n) and n3n["x"] == n3o["x"] + 50.0 and n3n["y"] == n3o["y"]
          and bool(a1n) and ends_close(a1n, exp) and a1n.get("attach") == {"a": n3, "b": n4},
          (n3n, a1n, exp))
    time.sleep(0.15)

    # --- multi-selection arrow + its attached note: one frame, offset kept, re-attached ---
    o = get_json("/api/objects")
    a1 = objs_by_id(o)[aid]
    n3o = next((n for n in o["notes"] if n["id"] == n3), None)
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [n3, aid], "dx": 20.0, "dy": -10.0,
                                 "cid": "m_%s:ar2" % uid})
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": a1["x1"] + 20.0, "y1": a1["y1"] - 10.0,
                      "x2": a1["x2"] + 20.0, "y2": a1["y2"] - 10.0,
                      "attach": {"a": n3, "b": n4}}, bm.get)
    n3n = next((n for n in o["notes"] if n["id"] == n3), None)
    a1n = objs_by_id(o).get(aid)
    mvs = [f for f in tail(sse, idx, "obj") if f.get("op") == "move"]
    upds = (mv or {}).get("upd") or []
    check("move arrow + attached note -> one frame with 2 ids, offset consistent and re-attached",
          st == 200 and jobj(body) == {"ok": True, "n": 2} and bool(mv) and len(mvs) == 1
          and sorted(mvs[0].get("ids") or []) == sorted([n3, aid])
          and bool(n3o) and bool(n3n) and n3n["x"] == n3o["x"] + 20.0 and n3n["y"] == n3o["y"] - 10.0
          and bool(a1n) and ends_close(a1n, exp) and a1n.get("attach") == {"a": n3, "b": n4},
          (body, mvs, n3n, a1n, exp))
    check("move arrow + attached note -> upd entries match the stored arrow endpoints",
          bool(a1n) and len(upds) == 1 and upds[0].get("id") == aid
          and ends_close(upds[0], [a1n["x1"], a1n["y1"], a1n["x2"], a1n["y2"]]), (upds, a1n))
    time.sleep(0.2)

    # --- del of the attached note: one del frame, arrow endpoints frozen, dead attach kept ---
    o = get_json("/api/objects")
    before = objs_by_id(o)[aid]
    idx = len(sse.frames)
    st, body = post("/api/del", {"ids": [n3], "uid": uid})
    dl = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "del" and n3 in (f.get("ids") or [])), None))
    time.sleep(0.2)
    o = get_json("/api/objects")
    after = objs_by_id(o).get(aid)
    frames_after = [f.get("t") for f in tail(sse, idx)]
    check("del attached note -> exactly one del frame, no extra note/obj frames",
          st == 200 and bool(dl) and (dl.get("ids") or []) == [n3]
          and len(tail(sse, idx, "del")) == 1 and len(tail(sse, idx, "obj")) == 0
          and len(tail(sse, idx, "note")) == 0
          and not any(n["id"] == n3 for n in o["notes"]), frames_after)
    check("del attached note -> arrow endpoints frozen, dangling attach id kept",
          bool(after) and ends_close(after, [before["x1"], before["y1"], before["x2"], before["y2"]])
          and after.get("attach") == {"a": n3, "b": n4}, (before, after))

    # --- later set on that arrow detaches the dead end (no attach key: the server clears the
    #     dangling id itself and broadcasts the cleaned attach; §4.5) ---
    cur = after
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "set", "uid": uid, "id": aid,
                                 "x1": 420.0, "y1": cur["y1"], "x2": 700.0, "y2": cur["y2"]})
    sf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "set" and f.get("id") == aid), None))
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": 420.0, "y1": cur["y1"], "x2": 700.0, "y2": cur["y2"],
                      "attach": {"a": None, "b": n4}}, bm.get)
    af2 = objs_by_id(o).get(aid)
    check("later set on the arrow detaches the deleted target (attach.a null) + full set frame",
          st == 200 and bool(sf) and sf.get("k") == "arrow"
          and sf.get("attach") == {"a": None, "b": n4}
          and bool(af2) and af2.get("attach") == {"a": None, "b": n4}
          and ends_close(af2, exp), (sf, af2, exp))
    time.sleep(0.15)

    # --- arrows attach to shapes too (rect): snapping against the shape bbox ---
    idx = len(sse.frames)
    st, rbody = post("/api/obj", {"op": "add", "k": "rect", "uid": uid, "pg": 0,
                                  "x": 900.0, "y": 300.0, "w": 100.0, "h": 80.0,
                                  "c": "#1E9E52", "f": 0.15})
    r2 = jobj(rbody).get("id")
    st2, abody = post("/api/obj", {"op": "add", "k": "arrow", "uid": uid, "pg": 0,
                                   "x1": 900.0, "y1": 400.0, "x2": 1200.0, "y2": 400.0,
                                   "c": "#111111", "w": 3.0, "attach": {"a": r2, "b": None}})
    a3 = jobj(abody).get("id")
    o = get_json("/api/objects")
    bm = bbox_map(o)
    a3o = objs_by_id(o).get(a3)
    exp = arrow_ends({"x1": 900.0, "y1": 400.0, "x2": 1200.0, "y2": 400.0,
                      "attach": {"a": r2, "b": None}}, bm.get)
    check("arrow attaches to a shape (rect) and snaps to its bbox border",
          st == 200 and st2 == 200 and isinstance(r2, int) and isinstance(a3, int)
          and bool(a3o) and a3o.get("attach") == {"a": r2, "b": None}
          and ends_close(a3o, exp), (rbody, abody, a3o, exp))

    # moving the attached shape also carries the arrow's new endpoints in the same move frame
    a3o = objs_by_id(get_json("/api/objects"))[a3]
    time.sleep(0.15)
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "move", "uid": uid, "ids": [r2], "dx": 10.0, "dy": 5.0})
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    o = get_json("/api/objects")
    bm = bbox_map(o)
    exp = arrow_ends({"x1": a3o["x1"], "y1": a3o["y1"], "x2": a3o["x2"], "y2": a3o["y2"],
                      "attach": {"a": r2, "b": None}}, bm.get)
    a3n = objs_by_id(o).get(a3)
    upds = (mv or {}).get("upd") or []
    check("move attached shape (rect) -> upd carries the arrow's new endpoints",
          st == 200 and jobj(body) == {"ok": True, "n": 1} and bool(mv) and len(upds) == 1
          and upds[0].get("id") == a3 and ends_close(upds[0], exp)
          and bool(a3n) and ends_close(a3n, exp) and a3n.get("attach") == {"a": r2, "b": None},
          (body, mv, a3n, exp))

    # --- 301st object -> 507 too_many_objects (fill to exactly 300 first; rotated uids: 30 req/s each) ---
    o = get_json("/api/objects")
    have = len(o.get("objects") or [])
    need = max(0, 300 - have)
    added = []
    for i in range(need):
        st, rbody = post("/api/obj", {"op": "add", "k": "rect", "uid": "%s-f%02d" % (uid, i % 16),
                                      "pg": 0, "x": 20.0, "y": 20.0, "w": 20.0, "h": 20.0,
                                      "c": "#111111", "f": 0.0}, timeout=10)
        fid = jobj(rbody).get("id")
        if st == 200 and isinstance(fid, int):
            added.append(fid)
    o = get_json("/api/objects")
    check("board holds 300 objects before the cap test",
          bool(rbody) and len(o.get("objects") or []) == 300 and len(added) == need,
          (have, need, len(added), len(o.get("objects") or [])))
    seq0 = o["seq"]
    st, rbody = post("/api/obj", {"op": "add", "k": "rect", "uid": uid + "-x", "pg": 0,
                                  "x": 30.0, "y": 30.0, "w": 20.0, "h": 20.0,
                                  "c": "#111111", "f": 0.0})
    check("301st object -> 507 too_many_objects, no seq",
          st == 507 and jobj(rbody).get("ok") is False
          and jobj(rbody).get("err") == "too_many_objects"
          and get_json("/api/objects")["seq"] == seq0, (st, rbody))
    if added:
        post("/api/del", {"ids": added, "uid": uid + "-fd"}, timeout=15)
    time.sleep(0.2)
    o = get_json("/api/objects")
    left_fill = [x["id"] for x in o.get("objects", []) if x["id"] in set(added)]
    check("filler objects deleted again", len(o.get("objects") or []) == have and not left_fill,
          (len(o.get("objects") or []), have, left_fill[:5]))

    # --- restart: endpoints + attach restored from board.json ---
    o_pre = get_json("/api/objects")
    a1_pre = objs_by_id(o_pre).get(aid)
    a3_pre = objs_by_id(o_pre).get(a3)
    can_restart, why = restart_possible()
    if not can_restart:
        print("SKIP restart/board.json round-trip check — " + why)
    else:
        time.sleep(FLUSH_WAIT_S)
        port = urlsplit(BASE).port or 80
        ok, detail = restart_app(port)
        check("restart: app restarted and server answered", ok, detail)
        if ok:
            o_post = get_json("/api/objects")
            a1p = objs_by_id(o_post).get(aid)
            a3p = objs_by_id(o_post).get(a3)
            n4p = next((n for n in o_post.get("notes", []) if n["id"] == n4), None)
            r2p = objs_by_id(o_post).get(r2)
            check("restart: note, rect and both arrows restored with the same ids",
                  bool(n4p) and bool(r2p) and bool(a1p) and bool(a3p),
                  (bool(n4p), bool(r2p), bool(a1p), bool(a3p)))
            check("restart: arrow attach survives board.json round-trip",
                  bool(a1p) and a1p.get("attach") == {"a": None, "b": n4}
                  and bool(a3p) and a3p.get("attach") == {"a": r2, "b": None},
                  (a1p and a1p.get("attach"), a3p and a3p.get("attach")))
            check("restart: arrow endpoints restored exactly",
                  bool(a1_pre) and bool(a1p)
                  and ends_close(a1p, [a1_pre["x1"], a1_pre["y1"], a1_pre["x2"], a1_pre["y2"]])
                  and bool(a3_pre) and bool(a3p)
                  and ends_close(a3p, [a3_pre["x1"], a3_pre["y1"], a3_pre["x2"], a3_pre["y2"]]),
                  (a1_pre, a1p, a3_pre, a3p))
            sse2 = SseReader()
            sse2.start()
            ver2 = wait_for(lambda: next((f for f in sse2.frames if f.get("t") == "ver"), None))
            check("restart: stream ver == viewer VER",
                  bool(ver2) and ver2.get("v") == viewer_ver(),
                  ver2 and ver2.get("v"))
            sfa2 = wait_for(lambda: next((f for f in sse2.frames if f.get("t") == "obj"
                                          and f.get("op") == "add" and f.get("id") == aid
                                          and f.get("sn") == 1), None), 4.0)
            check("restart: snapshot re-emits the arrow with attach (sn:1)",
                  bool(sfa2) and sfa2.get("k") == "arrow"
                  and sfa2.get("attach") == {"a": None, "b": n4}, sfa2)
            sse2.stop = True

    # --- cleanup: remove everything this script created ---
    post("/api/del", {"ids": [n2, s2, n4, aid, a3, r2], "uid": uid + "-cl"})
    time.sleep(0.3)
    o = get_json("/api/objects")
    gone_ids = {n1, n2, n3, n4, rid, r2, aid, a2, a3}
    left = [n["id"] for n in o.get("notes", []) if n["id"] in gone_ids] + \
           [x["id"] for x in o.get("objects", []) if x["id"] in gone_ids]
    check("cleanup left nothing behind", not left, left)

    passed = sum(1 for _, ok in RESULTS if ok)
    print("\n%d/%d checks passed" % (passed, len(RESULTS)))
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
