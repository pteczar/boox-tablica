#!/usr/bin/env python3
"""Integration checks for the tablet tools slice (server side): highlighter, notes, arrows.

Usage:  python tools/tablet_test.py [host:port]    (default 127.0.0.1:18080)

Runs against a live server (adb forward tcp:18080 tcp:8080) and prints PASS/FAIL lines.
Uses only the standard library. Everything this script creates is deleted again at the end.

Covered:
  1. stream ver frame == v16-20261220-ttools
  2. tablet highlighter stroke: POST /api/ev {hl:1, tool:'hl', a:0.35, w:12} -> {ok,id};
     SSE start frame carries a≈0.35, hl:1, tool:'hl'; GET /api/strokes lists it with a/hl;
     {t:'e',cid} -> end frame
  3. note add (empty text) -> {ok,id}; arrow add with attach {a:note, b:null} -> {ok,id};
     arrow add frame + GET /api/objects: attach.a == note id, endpoint a snapped to the note
     bbox border (edgePoint, MARGIN 6), free end untouched
  4. note text flow: POST /api/note {op:'set', text:'test z tabletu'} -> note set frame;
     {op:'del', ids:[note]} -> notedel frame; the arrow stays with a dangling attach
  5. POST /api/del {ids:[arrowId]} -> gone from /api/objects
  6. cleanup: hl stroke deleted via /api/del, nothing left behind
Tolerances: floats ±0.2.
"""
import json
import re
import sys
import threading
import time
import urllib.error
import urllib.request

BASE = "http://" + (sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1:18080")
RESULTS = []
TOL = 0.2

# ---- §4.4 reference implementation (same numbers as BoardServer / viewer / tablet) ----
MARGIN = 6.0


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


def close(a, b, tol=TOL):
    try:
        return abs(float(a) - float(b)) <= tol
    except (TypeError, ValueError):
        return False


def edge_point(b, tx, ty):
    """Border point of bbox b (expanded by MARGIN) along centre -> (tx, ty)."""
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


def on_border(b, x, y, tol=0.01):
    """True when (x, y) sits on the bbox border expanded by MARGIN."""
    cx = b["x"] + b["w"] / 2.0
    cy = b["y"] + b["h"] / 2.0
    hw = b["w"] / 2.0 + MARGIN
    hh = b["h"] / 2.0 + MARGIN
    r = max(abs(x - cx) / hw, abs(y - cy) / hh)
    return abs(r - 1.0) <= tol


def main():
    stamp = str(int(time.time() * 1000))[-6:]
    uid = "tabtest"

    sse = SseReader()
    sse.start()

    # --- 1. version frame ---
    ver = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "ver"), None))
    check("stream carries ver frame", ver is not None, ver)
    if ver:
        vv = viewer_ver()
        check("ver == viewer VER (" + str(vv) + ")", bool(vv) and ver.get("v") == vv, ver.get("v"))

    # --- 2. tablet highlighter stroke ---
    hid_cid = "ht-" + stamp
    idx = len(sse.frames)
    st, body = post("/api/ev", {"t": "s", "cid": hid_cid, "uid": uid, "pg": 0, "c": "#E68A00",
                                "w": 12.0, "hl": 1, "tool": "hl", "a": 0.35,
                                "pts": [[100, 100], [200, 100]]})
    res = jobj(body)
    hid = res.get("id")
    check("hl s -> 200 {ok,id}", st == 200 and res.get("ok") is True
          and isinstance(hid, int) and not isinstance(hid, bool), body)

    start = wait_for(lambda: next((f for f in sse.frames[idx:]
                                   if f.get("t") == "start" and f.get("id") == hid), None))
    check("hl start frame broadcast", start is not None)
    if start:
        check("hl start carries a≈0.35 and hl:1 (tool:'hl')",
              close(start.get("a"), 0.35) and start.get("hl") == 1 and start.get("tool") == "hl",
              {k: start.get(k) for k in ("a", "hl", "tool", "w", "c")})
        check("hl start keeps colour/w/pg", start.get("c") == "#E68A00" and close(start.get("w"), 12.0)
              and start.get("pg") == 0, {k: start.get(k) for k in ("c", "w", "pg")})

    idx = len(sse.frames)
    st, _ = post("/api/ev", {"t": "e", "cid": hid_cid})
    end = wait_for(lambda: next((f for f in sse.frames[idx:]
                                 if f.get("t") == "end" and f.get("id") == hid), None))
    check("hl e frame broadcast", st == 200 and end is not None)

    strokes = get_json("/api/strokes")
    hs = next((s for s in strokes.get("strokes", []) if s.get("id") == hid), None)
    check("GET /api/strokes lists the hl stroke with a≈0.35 and hl==1",
          bool(hs) and close(hs.get("a"), 0.35) and hs.get("hl") == 1,
          hs and {k: hs.get(k) for k in ("id", "a", "hl", "w", "c")})

    # --- 3. note add + arrow add with attach (snap to bbox border) ---
    n_cid = "tn-" + stamp
    idx = len(sse.frames)
    st, body = post("/api/note", {"op": "add", "uid": uid, "cid": n_cid, "pg": 0, "x": 100, "y": 100,
                                  "w": 220, "h": 140, "c": "#1B6EF3", "text": ""})
    res = jobj(body)
    nid = res.get("id")
    check("note add -> 200 {ok,id}", st == 200 and res.get("ok") is True
          and isinstance(nid, int) and not isinstance(nid, bool), body)
    nf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "note" and f.get("op") == "add" and f.get("id") == nid), None))
    check("note add frame broadcast (id, cid, geometry, empty text)",
          bool(nf) and nf.get("cid") == n_cid and nf.get("pg") == 0
          and close(nf.get("x"), 100.0) and close(nf.get("y"), 100.0)
          and close(nf.get("w"), 220.0) and close(nf.get("h"), 140.0)
          and nf.get("c") == "#1B6EF3" and nf.get("text") == "", nf)

    note = next((n for n in get_json("/api/objects").get("notes", []) if n.get("id") == nid), None)
    check("note listed in /api/objects", note is not None, note)
    bbox = {"x": note["x"], "y": note["y"], "w": note["w"], "h": note["h"]} if note else \
        {"x": 100.0, "y": 100.0, "w": 220.0, "h": 140.0}
    exp_a = edge_point(bbox, 420.0, 300.0)

    a_cid = "ta-" + stamp
    idx = len(sse.frames)
    st, body = post("/api/obj", {"op": "add", "k": "arrow", "x1": 300, "y1": 300, "x2": 420, "y2": 300,
                                 "c": "#111111", "w": 3.0, "pg": 0,
                                 "attach": {"a": nid, "b": None}, "uid": uid, "cid": a_cid})
    res = jobj(body)
    aid = res.get("id")
    check("arrow add -> 200 {ok,id}", st == 200 and res.get("ok") is True
          and isinstance(aid, int) and not isinstance(aid, bool), body)

    af = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "obj" and f.get("op") == "add" and f.get("id") == aid), None))
    check("arrow add frame is a full arrow with attach {a:note, b:null}",
          bool(af) and af.get("k") == "arrow" and af.get("attach") == {"a": nid, "b": None}
          and af.get("c") == "#111111" and close(af.get("w"), 3.0) and af.get("pg") == 0, af)
    check("arrow add frame: endpoint a snapped to the note border, free end b kept",
          bool(af) and close(af.get("x1"), exp_a[0]) and close(af.get("y1"), exp_a[1])
          and on_border(bbox, af.get("x1", 0), af.get("y1", 0))
          and close(af.get("x2"), 420.0) and close(af.get("y2"), 300.0),
          (af and {k: af.get(k) for k in ("x1", "y1", "x2", "y2")}, exp_a))

    o = get_json("/api/objects")
    ao = next((x for x in o.get("objects", []) if x.get("id") == aid), None)
    check("/api/objects: arrow has attach.a == note id and x1/y1 on the note's border",
          bool(ao) and ao.get("k") == "arrow" and (ao.get("attach") or {}).get("a") == nid
          and (ao.get("attach") or {}).get("b") is None
          and close(ao.get("x1"), exp_a[0]) and close(ao.get("y1"), exp_a[1])
          and on_border(bbox, ao.get("x1", 0), ao.get("y1", 0))
          and close(ao.get("x2"), 420.0) and close(ao.get("y2"), 300.0), (ao, exp_a))

    # --- 4. note text flow: set -> set frame; del -> notedel, arrow keeps dangling attach ---
    idx = len(sse.frames)
    st, body = post("/api/note", {"op": "set", "uid": uid, "id": nid, "text": "test z tabletu"})
    check("note set -> {ok:true}", st == 200 and jobj(body) == {"ok": True}, body)
    sf = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "note" and f.get("op") == "set" and f.get("id") == nid), None))
    check("note set frame carries the new text",
          bool(sf) and sf.get("text") == "test z tabletu" and close(sf.get("w"), 220.0), sf)
    o = get_json("/api/objects")
    nn = next((n for n in o.get("notes", []) if n.get("id") == nid), None)
    check("/api/objects: note text updated", bool(nn) and nn.get("text") == "test z tabletu", nn)
    a_before = next((x for x in o.get("objects", []) if x.get("id") == aid), None)

    idx = len(sse.frames)
    st, body = post("/api/note", {"op": "del", "uid": uid, "ids": [nid]})
    check("note del -> {ok:true}", st == 200 and jobj(body) == {"ok": True}, body)
    nd = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "notedel" and nid in (f.get("ids") or [])), None))
    check("notedel frame broadcast with the note id", bool(nd) and nd.get("ids") == [nid], nd)
    o = get_json("/api/objects")
    nn = next((n for n in o.get("notes", []) if n.get("id") == nid), None)
    a_after = next((x for x in o.get("objects", []) if x.get("id") == aid), None)
    check("note gone, arrow stays with dangling attach.a == note id",
          nn is None and bool(a_after) and (a_after.get("attach") or {}).get("a") == nid
          and (a_after.get("attach") or {}).get("b") is None, (nn, a_after))
    check("dangling arrow endpoints frozen after note del",
          bool(a_before) and bool(a_after)
          and all(close(a_after.get(k), a_before[k]) for k in ("x1", "y1", "x2", "y2")),
          (a_before, a_after))

    # --- 5. delete the arrow ---
    idx = len(sse.frames)
    st, body = post("/api/del", {"ids": [aid], "uid": uid})
    check("del arrow -> 200 ok", st == 200 and body.strip() == "ok", body)
    dl = wait_for(lambda: next((f for f in sse.frames[idx:]
                                if f.get("t") == "del" and aid in (f.get("ids") or [])), None))
    o = get_json("/api/objects")
    check("arrow del broadcast and gone from /api/objects",
          bool(dl) and not any(x.get("id") == aid for x in o.get("objects", [])), dl)

    # --- 6. cleanup: delete the hl stroke, leave the board as found ---
    idx = len(sse.frames)
    st, body = post("/api/del", {"ids": [hid], "uid": uid})
    check("cleanup: del hl stroke -> 200 ok", st == 200 and body.strip() == "ok", body)
    wait_for(lambda: next((f for f in sse.frames[idx:]
                           if f.get("t") == "del" and hid in (f.get("ids") or [])), None))
    o = get_json("/api/objects")
    strokes = get_json("/api/strokes")
    left = [s["id"] for s in strokes.get("strokes", []) if s.get("id") == hid] + \
           [n["id"] for n in o.get("notes", []) if n.get("id") == nid] + \
           [x["id"] for x in o.get("objects", []) if x.get("id") in (aid, hid)]
    check("cleanup left nothing behind", not left, left)

    passed = sum(1 for _, ok in RESULTS if ok)
    print("\n%d/%d checks passed" % (passed, len(RESULTS)))
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
