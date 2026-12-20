#!/usr/bin/env python3
"""Integration checks for shape handling (docs/design-select-move.md §5, server side, v17).

Usage:  python tools/shapes_test.py [host:port]    (default 127.0.0.1:18080)

Runs against a live server (adb forward tcp:18080 tcp:8080) and prints PASS/FAIL lines.
Uses only the standard library (same style as tools/ev_test.py / tools/obj_test.py). Expects a
quiescent board: the ".seq unchanged" checks are exact. Everything this script creates is deleted
again at the end and the board's note/object id sets are compared with the ones found at start.

Covered (v17-20261220-shapes):
  1. stream ver == "v17-20261220-shapes"
  2. add k:rect -> {ok:true,id:N} + a full "obj add" frame with k:rect, x/y/w/h, c, default
     bw 2.0, f 0.15, rev 0 (the frame carries the identical field set as /api/objects and the
     snapshot: k,x,y,w,h,rev,c,bw,f)
  3. add k:ellipse (explicit bw 4.0 / f 0.35 round-trip)
  4. add k:line rev:1 (up-right) and rev:0; a line never carries f (add, set, list, snapshot)
  5. min clamp: w=5 -> 20 (add and set); max clamp: w=99999 -> 4000
  6. set: resize (x,y,w,h), style (c,bw,f), unknown keys ignored, rev ignored on a rect,
     f ignored on a line, an identical retry burns no seq and emits no frame
  7. move a shape: {ok:true,n:1}, one "obj move" frame, new x/y in /api/objects
  8. GET /api/objects lists every shape with the same fields as the frames
  9. snapshot re-emits every shape with sn:1 and the current geometry
 10. one POST /api/del removes shape + note + arrow in a single "del" frame
 11. cleanup leaves the board as it was found (same note/object id sets)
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

VER = "v17-20261220-shapes"
MIN_SHAPE = 20.0
MAX_SIDE = 4000.0

# Exact key sets — every shape output must carry the same fields (#v17 contract):
#   obj add/set frame  -> t,seq,ep,op,k,id,uid,pg + geom   (+ "sn":1 on a snapshot re-emission)
#   /api/objects entry -> id,k,uid,pg,seq       + geom
# geom = x,y,w,h,rev,c,bw[,f]  — f belongs to rect/ellipse only and is never emitted for a line.
FRAME_BASE = {"t", "seq", "ep", "op", "k", "id", "uid", "pg"}
OBJ_BASE = {"id", "k", "uid", "pg", "seq"}
GEOM_FILL = {"x", "y", "w", "h", "rev", "c", "bw", "f"}     # rect / ellipse
GEOM_LINE = {"x", "y", "w", "h", "rev", "c", "bw"}          # line: no f


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond)))
    print(("PASS " if cond else "FAIL ") + name + ((" - " + str(detail)) if detail else ""))


def post(path, obj=None, raw=None, timeout=5):
    data = raw if raw is not None else json.dumps(obj).encode()
    req = urllib.request.Request(BASE + path, data=data, method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def api(path, obj, timeout=5, gap=0.05):
    """POST + a small gap, so one uid stays well under the 30 req/s bucket."""
    st, body = post(path, obj, timeout=timeout)
    time.sleep(gap)
    return st, body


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


def objs_by_id(o):
    return {x["id"]: x for x in o.get("objects", [])}


def geom_set(kind):
    """Geometry/style key set expected for a shape kind (f exists for rect/ellipse only)."""
    return GEOM_FILL if kind in ("rect", "ellipse") else GEOM_LINE


class SseReader(threading.Thread):
    """Collects data frames (JSON) and their SSE ids from /stream."""

    def __init__(self):
        super().__init__(daemon=True)
        self.frames = []
        self.stop = False

    def run(self):
        try:
            req = urllib.request.Request(BASE + "/stream")
            with urllib.request.urlopen(req, timeout=120) as r:
                for raw in r:
                    if self.stop:
                        break
                    line = raw.decode("utf-8", "replace").strip()
                    if line.startswith("data:"):
                        try:
                            m = json.loads(line[5:].strip())
                        except Exception:
                            continue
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


def obj_frame(sse, idx, op=None, oid=None, timeout=3.0):
    def find():
        return next((f for f in sse.frames[idx:] if f.get("t") == "obj"
                     and (op is None or f.get("op") == op)
                     and (oid is None or f.get("id") == oid)), None)
    return wait_for(find, timeout)


def move_frame(sse, idx, timeout=3.0):
    return wait_for(lambda: next((f for f in sse.frames[idx:]
                                  if f.get("t") == "obj" and f.get("op") == "move"), None), timeout)


def main():
    uid = "st" + str(int(time.time() * 1000))[-6:]

    sse = SseReader()
    sse.start()
    ver = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "ver"), None))
    check("stream carries ver frame", ver is not None, ver)
    if ver:
        vv = viewer_ver()
        check("ver == viewer VER (" + str(vv) + ")", bool(vv) and ver.get("v") == vv, ver.get("v"))

    # --- 0. board as found + GET /api/objects shape (never swallowed by the /api/obj prefix) ---
    try:
        o = get_json("/api/objects")
        ok = (isinstance(o.get("seq"), int) and isinstance(o.get("notes"), list)
              and isinstance(o.get("objects"), list))
    except Exception as e:
        o, ok = {}, False
    check("GET /api/objects -> {seq, notes, objects}", ok, sorted(o.keys()))
    base_notes = set(n["id"] for n in o.get("notes", []))
    base_objs = set(x["id"] for x in o.get("objects", []))
    created = []                                   # every id this script creates

    # ============================ 1. add k:rect (defaults) ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "rect", "uid": uid, "pg": 0,
                                "x": 120.0, "y": 140.0, "w": 300.0, "h": 180.0, "c": "#1B6EF3"})
    res = jobj(body)
    rid = res.get("id")
    rid_ok = isinstance(rid, int) and not isinstance(rid, bool) and rid > 0
    check("add rect -> {ok:true,id:N}", st == 200 and res.get("ok") is True and rid_ok, body)
    if rid_ok:
        created.append(rid)
    af = obj_frame(sse, idx, "add", rid)
    check("rect add frame: k:rect, x/y/w/h, c, default bw 2.0 / f 0.15 / rev 0, uid, pg, seq, ep",
          bool(af) and af.get("k") == "rect" and af.get("x") == 120.0 and af.get("y") == 140.0
          and af.get("w") == 300.0 and af.get("h") == 180.0 and af.get("c") == "#1B6EF3"
          and af.get("bw") == 2.0 and af.get("f") == 0.15 and af.get("rev") == 0
          and af.get("uid") == uid and af.get("pg") == 0
          and isinstance(af.get("seq"), int) and af.get("ep") is not None, af)
    check("rect add frame has the full shape field set (k,x,y,w,h,rev,c,bw,f)",
          bool(af) and set(af.keys()) == FRAME_BASE | GEOM_FILL,
          (af and sorted(af.keys()), sorted(FRAME_BASE | GEOM_FILL)))
    o = get_json("/api/objects")
    ro = objs_by_id(o).get(rid)
    check("/api/objects lists the rect with the same fields (x,y,w,h,rev,c,bw,f)",
          bool(ro) and ro.get("k") == "rect" and ro.get("x") == 120.0 and ro.get("y") == 140.0
          and ro.get("w") == 300.0 and ro.get("h") == 180.0 and ro.get("rev") == 0
          and ro.get("c") == "#1B6EF3" and ro.get("bw") == 2.0 and ro.get("f") == 0.15
          and ro.get("uid") == uid and ro.get("pg") == 0 and isinstance(ro.get("seq"), int)
          and set(ro.keys()) == OBJ_BASE | GEOM_FILL, ro)

    # ============================ 2. add k:ellipse (explicit style) ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "ellipse", "uid": uid, "pg": 0,
                                "x": 460.0, "y": 140.0, "w": 220.0, "h": 120.0,
                                "c": "#1E9E52", "bw": 4.0, "f": 0.35})
    res = jobj(body)
    eid = res.get("id")
    eid_ok = isinstance(eid, int) and not isinstance(eid, bool) and eid > 0
    check("add ellipse -> {ok:true,id:N}", st == 200 and res.get("ok") is True and eid_ok, body)
    if eid_ok:
        created.append(eid)
    af = obj_frame(sse, idx, "add", eid)
    check("ellipse add frame: k:ellipse, geometry, c, bw 4.0, f 0.35, rev 0",
          bool(af) and af.get("k") == "ellipse" and af.get("x") == 460.0 and af.get("y") == 140.0
          and af.get("w") == 220.0 and af.get("h") == 120.0 and af.get("c") == "#1E9E52"
          and af.get("bw") == 4.0 and af.get("f") == 0.35 and af.get("rev") == 0
          and set(af.keys()) == FRAME_BASE | GEOM_FILL, af)
    o = get_json("/api/objects")
    eo = objs_by_id(o).get(eid)
    check("/api/objects lists the ellipse (k, bw, f)",
          bool(eo) and eo.get("k") == "ellipse" and eo.get("w") == 220.0 and eo.get("h") == 120.0
          and eo.get("c") == "#1E9E52" and eo.get("bw") == 4.0 and eo.get("f") == 0.35
          and eo.get("rev") == 0 and set(eo.keys()) == OBJ_BASE | GEOM_FILL, eo)

    # ============================ 3. add k:line, rev 1 (up-right) and rev 0 ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "line", "uid": uid, "pg": 0,
                                "x": 120.0, "y": 420.0, "w": 260.0, "h": 80.0, "rev": 1,
                                "c": "#111111", "bw": 3.0})
    res = jobj(body)
    l1 = res.get("id")
    l1_ok = isinstance(l1, int) and not isinstance(l1, bool) and l1 > 0
    check("add line rev:1 (up-right) -> {ok:true,id:N}",
          st == 200 and res.get("ok") is True and l1_ok, body)
    if l1_ok:
        created.append(l1)
    af = obj_frame(sse, idx, "add", l1)
    check("line add frame: k:line, x/y/w/h, rev 1, c, bw 3.0, no f",
          bool(af) and af.get("k") == "line" and af.get("x") == 120.0 and af.get("y") == 420.0
          and af.get("w") == 260.0 and af.get("h") == 80.0 and af.get("rev") == 1
          and af.get("c") == "#111111" and af.get("bw") == 3.0 and "f" not in af
          and set(af.keys()) == FRAME_BASE | GEOM_LINE, af)
    o = get_json("/api/objects")
    l1o = objs_by_id(o).get(l1)
    check("/api/objects lists the line with rev 1 and no f",
          bool(l1o) and l1o.get("k") == "line" and l1o.get("rev") == 1
          and l1o.get("bw") == 3.0 and l1o.get("w") == 260.0 and l1o.get("h") == 80.0
          and "f" not in l1o and set(l1o.keys()) == OBJ_BASE | GEOM_LINE, l1o)

    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "line", "uid": uid, "pg": 0,
                                "x": 460.0, "y": 420.0, "w": 200.0, "h": 120.0, "rev": 0,
                                "c": "#D92B2B", "bw": 2.0, "f": 0.9})
    res = jobj(body)
    l2 = res.get("id")
    l2_ok = isinstance(l2, int) and not isinstance(l2, bool) and l2 > 0
    check("add line rev:0 -> {ok:true,id:N}", st == 200 and res.get("ok") is True and l2_ok, body)
    if l2_ok:
        created.append(l2)
    af = obj_frame(sse, idx, "add", l2)
    check("line add frame: rev 0, k:line, and f is ignored (never emitted for a line)",
          bool(af) and af.get("k") == "line" and af.get("rev") == 0 and af.get("w") == 200.0
          and af.get("h") == 120.0 and af.get("c") == "#D92B2B" and af.get("bw") == 2.0
          and "f" not in af and set(af.keys()) == FRAME_BASE | GEOM_LINE, af)
    o = get_json("/api/objects")
    l2o = objs_by_id(o).get(l2)
    check("/api/objects line rev:0 has no f either",
          bool(l2o) and l2o.get("rev") == 0 and "f" not in l2o
          and set(l2o.keys()) == OBJ_BASE | GEOM_LINE, l2o)

    # ============================ 4. clamps on add: min 20 / max 4000 ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "rect", "uid": uid, "pg": 0,
                                "x": 120.0, "y": 620.0, "w": 5.0, "h": 5.0})
    res = jobj(body)
    rmin = res.get("id")
    rmin_ok = isinstance(rmin, int) and not isinstance(rmin, bool) and rmin > 0
    check("add rect w=5,h=5 (min clamp) -> {ok:true,id:N}",
          st == 200 and res.get("ok") is True and rmin_ok, body)
    if rmin_ok:
        created.append(rmin)
    af = obj_frame(sse, idx, "add", rmin)
    check("min clamp on add: w=5,h=5 -> w 20.0, h 20.0 in the add frame (and default c/bw/f)",
          bool(af) and af.get("w") == MIN_SHAPE and af.get("h") == MIN_SHAPE
          and af.get("c") == "#111111" and af.get("bw") == 2.0 and af.get("f") == 0.15
          and af.get("rev") == 0, af)
    o = get_json("/api/objects")
    rmino = objs_by_id(o).get(rmin)
    check("/api/objects: min-clamped rect stored as 20x20",
          bool(rmino) and rmino.get("w") == MIN_SHAPE and rmino.get("h") == MIN_SHAPE, rmino)

    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "add", "k": "rect", "uid": uid, "pg": 0,
                                "x": 200.0, "y": 2000.0, "w": 99999.0, "h": 99999.0})
    res = jobj(body)
    rmax = res.get("id")
    rmax_ok = isinstance(rmax, int) and not isinstance(rmax, bool) and rmax > 0
    check("add rect w=99999 (max clamp) -> {ok:true,id:N}",
          st == 200 and res.get("ok") is True and rmax_ok, body)
    if rmax_ok:
        created.append(rmax)
    af = obj_frame(sse, idx, "add", rmax)
    check("max clamp on add: w=99999 -> w 4000.0 (h too)",
          bool(af) and af.get("w") == MAX_SIDE and af.get("h") == MAX_SIDE, af)
    o = get_json("/api/objects")
    rmaxo = objs_by_id(o).get(rmax)
    check("/api/objects: max-clamped rect stored as 4000x4000",
          bool(rmaxo) and rmaxo.get("w") == MAX_SIDE and rmaxo.get("h") == MAX_SIDE, rmaxo)

    # ============================ 5. set: unknown keys / rev on a rect are ignored ============================
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "set", "uid": uid, "id": rid, "nosuchkey": 1, "zzz": "x"})
    time.sleep(0.15)
    check("set with unknown keys only -> {ok:true}, no seq, no frame",
          st == 200 and jobj(body) == {"ok": True} and get_json("/api/objects")["seq"] == seq0
          and len(tail(sse, idx, "obj")) == 0,
          (st, body, seq0, get_json("/api/objects")["seq"], [f.get("op") for f in tail(sse, idx, "obj")]))

    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "set", "uid": uid, "id": rid, "rev": 1})
    time.sleep(0.15)
    o = get_json("/api/objects")
    ro = objs_by_id(o).get(rid)
    check("set rev:1 on a rect is ignored (rev stays 0, no seq, no frame)",
          st == 200 and jobj(body) == {"ok": True} and o["seq"] == seq0
          and len(tail(sse, idx, "obj")) == 0 and bool(ro) and ro.get("rev") == 0,
          (body, o["seq"], seq0, ro))

    # ============================ 6. set: resize ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "set", "uid": uid, "id": rid,
                                "x": 120.0, "y": 140.0, "w": 400.0, "h": 240.0})
    check("set resize -> {ok:true}", st == 200 and jobj(body) == {"ok": True}, body)
    sf = obj_frame(sse, idx, "set", rid)
    check("set resize frame: full shape (op:set, k:rect, x/y/w/h 400x240, c, bw, f, rev)",
          bool(sf) and sf.get("k") == "rect" and sf.get("x") == 120.0 and sf.get("y") == 140.0
          and sf.get("w") == 400.0 and sf.get("h") == 240.0 and sf.get("c") == "#1B6EF3"
          and sf.get("bw") == 2.0 and sf.get("f") == 0.15 and sf.get("rev") == 0
          and sf.get("uid") == uid and isinstance(sf.get("seq"), int)
          and sf.get("ep") is not None and set(sf.keys()) == FRAME_BASE | GEOM_FILL, sf)
    o = get_json("/api/objects")
    ro = objs_by_id(o).get(rid)
    check("/api/objects shows the resized rect (400x240)",
          bool(ro) and ro.get("x") == 120.0 and ro.get("y") == 140.0
          and ro.get("w") == 400.0 and ro.get("h") == 240.0, ro)

    # ============================ 7. set: style c / bw / f ============================
    idx = len(sse.frames)
    style_body = {"op": "set", "uid": uid, "id": rid, "c": "#D92B2B", "bw": 6.0, "f": 0.25}
    st, body = api("/api/obj", style_body)
    sf = obj_frame(sse, idx, "set", rid)
    o = get_json("/api/objects")
    ro = objs_by_id(o).get(rid)
    check("set style (c,bw,f) -> frame with c:#D92B2B, bw 6.0, f 0.25 and geometry unchanged",
          st == 200 and jobj(body) == {"ok": True} and bool(sf) and sf.get("c") == "#D92B2B"
          and sf.get("bw") == 6.0 and sf.get("f") == 0.25 and sf.get("w") == 400.0
          and sf.get("h") == 240.0 and sf.get("x") == 120.0 and sf.get("y") == 140.0
          and bool(ro) and ro.get("c") == "#D92B2B" and ro.get("bw") == 6.0
          and ro.get("f") == 0.25, (body, sf, ro))

    # identical retry (style + geometry unchanged) -> ok, no seq, no frame
    seq0 = get_json("/api/objects")["seq"]
    idx = len(sse.frames)
    st, body = api("/api/obj", style_body)
    time.sleep(0.15)
    check("identical set retry -> {ok:true}, no seq, no frame",
          st == 200 and jobj(body) == {"ok": True} and get_json("/api/objects")["seq"] == seq0
          and len(tail(sse, idx, "obj")) == 0,
          (body, seq0, get_json("/api/objects")["seq"], [f.get("op") for f in tail(sse, idx, "obj")]))

    # ============================ 8. set: clamps (min on the ellipse, f ignored on the line) ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "set", "uid": uid, "id": eid,
                                "w": 5.0, "h": 5.0, "unknownExtra": [1, 2, 3]})
    sf = obj_frame(sse, idx, "set", eid)
    check("set min clamp on the ellipse: w=5,h=5 -> 20.0, style unchanged, unknown key ignored",
          st == 200 and bool(sf) and sf.get("k") == "ellipse" and sf.get("w") == MIN_SHAPE
          and sf.get("h") == MIN_SHAPE and sf.get("x") == 460.0 and sf.get("y") == 140.0
          and sf.get("c") == "#1E9E52" and sf.get("bw") == 4.0 and sf.get("f") == 0.35
          and sf.get("rev") == 0 and set(sf.keys()) == FRAME_BASE | GEOM_FILL, (body, sf))
    o = get_json("/api/objects")
    eo = objs_by_id(o).get(eid)
    check("/api/objects: ellipse stored as 20x20 after the set min clamp",
          bool(eo) and eo.get("w") == MIN_SHAPE and eo.get("h") == MIN_SHAPE, eo)

    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "set", "uid": uid, "id": l1, "f": 0.9, "bw": 5.0})
    sf = obj_frame(sse, idx, "set", l1)
    check("set f on a line is ignored: frame carries bw 5.0, rev 1, geometry, and no f",
          st == 200 and bool(sf) and sf.get("k") == "line" and sf.get("bw") == 5.0
          and sf.get("rev") == 1 and "f" not in sf and sf.get("x") == 120.0
          and sf.get("y") == 420.0 and sf.get("w") == 260.0 and sf.get("h") == 80.0
          and set(sf.keys()) == FRAME_BASE | GEOM_LINE, (body, sf))
    o = get_json("/api/objects")
    l1o = objs_by_id(o).get(l1)
    check("/api/objects: line keeps rev 1, bw 5.0, still no f",
          bool(l1o) and l1o.get("rev") == 1 and l1o.get("bw") == 5.0 and "f" not in l1o
          and set(l1o.keys()) == OBJ_BASE | GEOM_LINE, l1o)

    # ============================ 9. move a shape ============================
    idx = len(sse.frames)
    st, body = api("/api/obj", {"op": "move", "uid": uid, "ids": [rid], "dx": 10.0, "dy": -5.0,
                                "cid": "m_%s:1" % uid})
    res = jobj(body)
    check("move shape -> {ok:true,n:1}", st == 200 and res == {"ok": True, "n": 1}, body)
    mv = move_frame(sse, idx)
    time.sleep(0.15)
    mvs = [f for f in tail(sse, idx, "obj") if f.get("op") == "move"]
    check("move shape -> exactly one obj move frame with the id and the delta",
          bool(mv) and len(mvs) == 1 and mv.get("ids") == [rid] and mv.get("dx") == 10.0
          and mv.get("dy") == -5.0 and mv.get("uid") == uid, mvs)
    o = get_json("/api/objects")
    ro = objs_by_id(o).get(rid)
    check("/api/objects: rect moved to x 130.0 / y 135.0, size + style kept",
          bool(ro) and ro.get("x") == 130.0 and ro.get("y") == 135.0 and ro.get("w") == 400.0
          and ro.get("h") == 240.0 and ro.get("c") == "#D92B2B" and ro.get("bw") == 6.0
          and ro.get("f") == 0.25, ro)

    # ============================ 10. /api/objects lists every shape with the shared field set ============================
    o = get_json("/api/objects")
    by_id = objs_by_id(o)
    expect = [(rid, "rect"), (eid, "ellipse"), (l1, "line"), (l2, "line"), (rmin, "rect"), (rmax, "rect")]
    listed = all(k in by_id and by_id[k].get("k") == kind for k, kind in expect)
    check("/api/objects lists all six shapes with the right k", listed,
          [(k, by_id.get(k, {}).get("k")) for k, _ in expect])
    keyed = all(k in by_id and set(by_id[k].keys()) == OBJ_BASE | geom_set(kind)
                for k, kind in expect)
    check("/api/objects: every shape has the same field set (rect/ellipse + f, line without f)",
          keyed, [(k, sorted(by_id.get(k, {}).keys())) for k, _ in expect])

    # ============================ 11. snapshot re-emits the shapes with sn:1 ============================
    snap = SseReader()
    snap.start()
    wait_for(lambda: next((f for f in snap.frames if f.get("t") == "ver"), None))
    time.sleep(0.8)
    sn = [f for f in snap.frames if f.get("sn") == 1]

    def snap_of(oid):
        return next((f for f in sn if f.get("t") == "obj" and f.get("op") == "add"
                     and f.get("id") == oid), None)

    missing = [k for k, _ in expect if snap_of(k) is None]
    check("snapshot re-emits every shape as obj add with sn:1", not missing, missing)
    sr = snap_of(rid)
    check("snapshot rect frame: current geometry (130/135/400/240, c, bw 6.0, f 0.25, rev 0) + sn:1",
          bool(sr) and sr.get("k") == "rect" and sr.get("x") == 130.0 and sr.get("y") == 135.0
          and sr.get("w") == 400.0 and sr.get("h") == 240.0 and sr.get("c") == "#D92B2B"
          and sr.get("bw") == 6.0 and sr.get("f") == 0.25 and sr.get("rev") == 0
          and sr.get("sn") == 1 and sr.get("uid") == uid
          and set(sr.keys()) == FRAME_BASE | GEOM_FILL | {"sn"}, sr)
    sl = snap_of(l1)
    check("snapshot line frame: k:line, rev 1, bw 5.0, no f, sn:1, same field set as the list",
          bool(sl) and sl.get("k") == "line" and sl.get("rev") == 1 and sl.get("bw") == 5.0
          and sl.get("x") == 120.0 and sl.get("y") == 420.0 and sl.get("w") == 260.0
          and sl.get("h") == 80.0 and "f" not in sl and sl.get("sn") == 1
          and set(sl.keys()) == FRAME_BASE | GEOM_LINE | {"sn"}, sl)
    se = snap_of(eid)
    check("snapshot ellipse frame: 20x20 (set clamp), c, bw 4.0, f 0.35, sn:1",
          bool(se) and se.get("k") == "ellipse" and se.get("w") == MIN_SHAPE
          and se.get("h") == MIN_SHAPE and se.get("c") == "#1E9E52" and se.get("bw") == 4.0
          and se.get("f") == 0.35 and se.get("sn") == 1
          and set(se.keys()) == FRAME_BASE | GEOM_FILL | {"sn"}, se)
    snap.stop = True
    time.sleep(0.15)

    # ============================ 12. del: shape + note + arrow in one frame ============================
    st, body = api("/api/note", {"op": "add", "uid": uid, "pg": 0, "x": 1500.0, "y": 1500.0,
                                 "w": 240.0, "h": 120.0, "c": "#E68A00", "text": "shapes_test"})
    nid = jobj(body).get("id")
    nid_ok = isinstance(nid, int) and not isinstance(nid, bool) and nid > 0
    check("setup note created", st == 200 and nid_ok, body)
    if nid_ok:
        created.append(nid)
    st, body = api("/api/obj", {"op": "add", "k": "arrow", "uid": uid, "pg": 0,
                                "x1": 700.0, "y1": 800.0, "x2": 800.0, "y2": 800.0,
                                "c": "#111111", "w": 3.0, "attach": {"a": rid, "b": None}})
    aid = jobj(body).get("id")
    aid_ok = isinstance(aid, int) and not isinstance(aid, bool) and aid > 0
    check("setup arrow created (attached to the rect)", st == 200 and aid_ok, body)
    if aid_ok:
        created.append(aid)
    time.sleep(0.2)

    idx = len(sse.frames)
    st, body = api("/api/del", {"ids": [rid, nid, aid], "uid": uid + "-d"}, gap=0.0)
    check("del shape + note + arrow -> ok", st == 200 and body.strip() == "ok", body)
    dl = wait_for(lambda: next((f for f in sse.frames[idx:] if f.get("t") == "del"
                                and rid in (f.get("ids") or [])), None))
    time.sleep(0.2)
    dfs = tail(sse, idx, "del")
    check("exactly one del frame covering shape + note + arrow",
          len(dfs) == 1 and sorted(dfs[0].get("ids") or []) == sorted([rid, nid, aid]),
          [f.get("ids") for f in dfs])
    o = get_json("/api/objects")
    by_id = objs_by_id(o)
    gone_objs = rid not in by_id and aid not in by_id
    gone_note = not any(n["id"] == nid for n in o.get("notes", []))
    check("del frame removes the rect and the arrow from /api/objects", gone_objs,
          [rid in by_id, aid in by_id])
    check("del frame removes the note from /api/objects", gone_note,
          [n["id"] for n in o.get("notes", [])])

    # ============================ 13. cleanup: board as found ============================
    left_ids = [i for i in created if i not in (rid, nid, aid)]
    if left_ids:
        api("/api/del", {"ids": left_ids, "uid": uid + "-cl"}, gap=0.0)
    time.sleep(0.3)
    o = get_json("/api/objects")
    now_notes = set(n["id"] for n in o.get("notes", []))
    now_objs = set(x["id"] for x in o.get("objects", []))
    left = sorted(set(created) & (now_notes | now_objs))
    check("cleanup: nothing this script created is left behind", not left, left)
    check("cleanup: note/object id sets are back to the ones found at start",
          now_notes == base_notes and now_objs == base_objs,
          (sorted(now_notes ^ base_notes), sorted(now_objs ^ base_objs)))

    passed = sum(1 for _, ok in RESULTS if ok)
    print("\n%d/%d checks passed" % (passed, len(RESULTS)))
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
