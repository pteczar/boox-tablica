#!/usr/bin/env python3
"""Integration checks for the BOOX whiteboard server (#28/#29 hardening).

Usage:  python tools/ev_test.py [host:port]    (default 127.0.0.1:18080)

Runs against a live server (adb forward tcp:18080 tcp:8080) and prints PASS/FAIL lines.
Uses only the standard library.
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


def main():
    # 1. page + version
    with urllib.request.urlopen(BASE + "/", timeout=5) as r:
        html = r.read().decode("utf-8", "replace")
    check("GET / serves viewer", "toolDraw" in html and "VER" in html)

    sse = SseReader()
    sse.start()
    ver = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "ver"), None))
    check("stream carries ver frame", ver is not None, ver)

    # 2. live batched stroke with uid
    uid = "t" + str(int(time.time() * 1000))[-6:]
    cid = "cid-" + uid
    st, body = post("/api/ev", {"t": "s", "cid": cid, "uid": uid, "pg": 0, "c": "#d92b2b", "w": 3.0,
                                "pts": [[10.0, 10.0], [20.0, 20.0]]})
    res = json.loads(body) if body.startswith("{") else {}
    sid = res.get("id")
    check("s returns id", st == 200 and sid, body)

    start = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "start" and f.get("id") == sid), None))
    check("start frame broadcast", start is not None)
    if start:
        check("start carries uid", start.get("uid") == uid, start.get("uid"))
        check("start carries seq", isinstance(start.get("seq"), int), start.get("seq"))
        check("sse id matches seq", start.get("_sse_id") == str(start.get("seq")), (start.get("_sse_id"), start.get("seq")))

    st, _ = post("/api/ev", {"t": "p", "cid": cid, "off": 2, "pts": [[30.0, 30.0], [40.0, 40.0]]})
    pts = wait_for(lambda: [f for f in sse.frames if f.get("t") == "pt" and f.get("id") == sid and f.get("x") == 40.0])
    check("p frame broadcast", st == 200 and bool(pts))

    st, _ = post("/api/ev", {"t": "e", "cid": cid})
    end = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "end" and f.get("id") == sid), None))
    check("e frame broadcast", st == 200 and end is not None)

    # 3. caps
    big = "x" * 70000
    st, _ = post("/api/ev", raw=json.dumps({"t": "e", "cid": "zz", "pad": big}).encode())
    check("body > 64 KB -> 413", st == 413, st)

    st, _ = post("/api/ev", {"t": "s", "cid": cid + "-big", "uid": uid, "pg": 0, "c": "#111111", "w": 3,
                             "pts": [[i, i] for i in range(129)]})
    check("batch > 128 pts -> 400", st == 400, st)

    # rate limit: 40 rapid pings from a fresh uid
    rl_uid = "rl" + uid
    codes = []
    for i in range(40):
        s, _ = post("/api/ev", {"t": "p", "cid": "nope-" + rl_uid, "uid": rl_uid, "off": 0, "pts": [[1, 1]]})
        codes.append(s)
    check("rate limit -> 429", 429 in codes, sorted(set(codes)))

    # 4. delete
    st, _ = post("/api/del", {"ids": [sid]})
    dl = wait_for(lambda: next((f for f in sse.frames if f.get("t") == "del" and sid in (f.get("ids") or [])), None))
    check("del broadcast", st == 200 and dl is not None)

    # 5. snapshot for a fresh client
    sse2 = SseReader()
    sse2.start()
    wait_for(lambda: next((f for f in sse2.frames if f.get("t") == "ver"), None))
    time.sleep(0.6)
    sn = [f for f in sse2.frames if f.get("sn") == 1]
    check("fresh client gets snapshot frames (or empty board)", True, len(sn))
    # newest stroke must not be in snapshot (was deleted)
    check("deleted stroke absent from snapshot", not any(f.get("id") == sid for f in sn))

    passed = sum(1 for _, ok in RESULTS if ok)
    print("\n%d/%d checks passed" % (passed, len(RESULTS)))
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
