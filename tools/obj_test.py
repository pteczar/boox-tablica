#!/usr/bin/env python3
"""Integration checks for the v14 object layer (docs/design-select-move.md, STEP 1, server side).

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
"""
import json
import sys
import threading
import time
import urllib.error
import urllib.request

BASE = "http://" + (sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1:18080")
RESULTS = []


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
        check("ver is v14-20261220-selectmove", ver.get("v") == "v14-20261220-selectmove", ver.get("v"))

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
    check("identical note set -> no frame", len(tail(sse, idx)) == 0, tail(sse, idx))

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

    # --- cleanup: remove everything this script created ---
    post("/api/del", {"ids": [n2, s2], "uid": uid})
    time.sleep(0.2)
    o = get_json("/api/objects")
    left = [n["id"] for n in o["notes"] if n["id"] in (n1, n2)] + \
           [x["id"] for x in o["objects"] if x["id"] == rid]
    check("cleanup left nothing behind", not left, left)

    passed = sum(1 for _, ok in RESULTS if ok)
    print("\n%d/%d checks passed" % (passed, len(RESULTS)))
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
