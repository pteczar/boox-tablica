#!/usr/bin/env python3
"""SSE protocol validator for the BOOX whiteboard stream (GET /stream).

Connects to the tablet's HTTP+SSE endpoint, reads Server-Sent Events for a
fixed time budget and checks the stroke protocol on every `data:` frame.

Frames (one JSON object per `data:` line):
    start : {"t":"start","id":N,"x":f,"y":f,"c":"#RRGGBB","w":f,"pg":N}
            (snapshot replays add "sn":1 to the start frame)
    pt    : {"t":"pt","id":N,"x":f,"y":f,"pr":f}
    end   : {"t":"end","id":N}
    clear : {"t":"clear"}      control event, clears the board
    page  : {"t":"page"}       control event, next page
    Comments (": ping") are keep-alives; other SSE fields ("retry:") are ignored.

On connect the server first replays a snapshot of all stored strokes (start +
points + end per stroke), then live events.

Checks (protocol errors, exit 1):
    * HTTP status 200 and Content-Type text/event-stream
    * every frame is a JSON object with a known "t" and its required fields
    * a stroke id is never reused (duplicate start) and never goes backwards
    * a "pt" or "end" always refers to a stroke that was started
    * a stroke does not start while another one is still open (no "end")
    * the server closing the connection before the budget expires

Snapshot strokes get a synthetic "end" frame; when the connection was opened
in the middle of a stroke, its live points (and live end) simply continue that
stroke instead of counting as "pt after end".

Exit status: 0 = clean protocol and, with --expect-strokes, at least N strokes;
1 = protocol errors, failed HTTP response or too few strokes.

Standard library only (urllib's http.client + json).
"""
import argparse
import http.client
import json
import re
import socket
import sys
import time
from urllib.parse import urlsplit

DEFAULT_URL = "http://127.0.0.1:18080/stream"
CONTROL_EVENTS = ("clear", "page")
MAX_STORED_ISSUES = 100          # keep output bounded on a flood of errors
_COLOR_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")


def _is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _is_num(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _short(value, limit=80):
    text = repr(value) if not isinstance(value, str) else value
    return text if len(text) <= limit else text[:limit - 3] + "..."


class Validator:
    """Consumes SSE data frames and tracks the per-stroke protocol state."""

    def __init__(self):
        self.t0 = time.monotonic()
        self.frames = 0
        self.frames_snapshot = 0
        self.frames_live = 0
        self.frames_malformed = 0
        self.points = 0
        self.points_snapshot = 0
        self.points_live = 0
        self.comments = 0
        self.ignored_fields = 0
        self.bytes = 0
        self.controls = {name: 0 for name in CONTROL_EVENTS}
        self.strokes = {}            # id -> {"kind", "state", "end_kind", ...}
        self.snapshot_ids = set()
        self.last_snapshot_id = None
        self.last_id = None          # highest stroke id seen so far
        self.snapshot_phase = True   # still reading the replay that follows connect
        self.snapshot_continued = 0  # snapshot strokes continued by live points
        self.snapshot_closed_live = 0
        self.errors = []
        self.error_count = 0
        self.warnings = []
        self.warning_count = 0
        self._index = 0              # frame counter for issue messages

    # ------------------------------------------------------------------ issues
    def error(self, message):
        self.error_count += 1
        if len(self.errors) < MAX_STORED_ISSUES:
            self.errors.append({"frame": self._index,
                                "t": round(time.monotonic() - self.t0, 3),
                                "msg": message})

    def warn(self, message):
        self.warning_count += 1
        if len(self.warnings) < MAX_STORED_ISSUES:
            self.warnings.append({"frame": self._index,
                                  "t": round(time.monotonic() - self.t0, 3),
                                  "msg": message})

    # ------------------------------------------------------------- frame intake
    def feed_data(self, text):
        """Handle the payload of one SSE event (the joined `data:` lines)."""
        self.frames += 1
        self._index += 1
        try:
            obj = json.loads(text)
        except ValueError as exc:
            self.frames_malformed += 1
            self.error("invalid JSON frame: %s (payload %s)" % (exc, _short(text)))
            return
        if not isinstance(obj, dict):
            self.frames_malformed += 1
            self.error("frame is not a JSON object: %s" % _short(text))
            return
        self._dispatch(obj)

    def _dispatch(self, obj):
        kind = obj.get("t")
        if not isinstance(kind, str) or not kind:
            self.frames_malformed += 1
            self.error("frame without event type ('t'): %s" % _short(obj))
            return
        is_snapshot = self._classify(obj)
        if is_snapshot:
            self.frames_snapshot += 1
        else:
            self.frames_live += 1
        if kind == "start":
            self._on_start(obj, is_snapshot)
        elif kind == "pt":
            self._on_pt(obj, is_snapshot)
        elif kind == "end":
            self._on_end(obj, is_snapshot)
        elif kind in self.controls:
            self._on_control(kind)
        else:
            self.error("unknown event type t=%r" % kind)

    def _classify(self, obj):
        """True = snapshot replay frame, False = live frame.

        Snapshot `start` frames carry "sn":1; the pt/end frames of the same
        stroke do not, so they are recognised by stroke id while the snapshot
        phase is still running.  The first frame that belongs to a live stroke
        ends the snapshot phase.  A live frame for the stroke that was still
        being drawn when the snapshot was taken (the snapshot already closed it
        with a synthetic end) is live and also ends the phase.
        """
        sid = obj.get("id")
        if obj.get("sn"):
            return True
        if not self.snapshot_phase:
            return False
        if _is_int(sid) and sid in self.snapshot_ids:
            st = self.strokes[sid]
            if (sid == self.last_snapshot_id and st["state"] == "ended"
                    and st["end_kind"] == "synthetic"):
                self.snapshot_phase = False
                return False
            return True
        self.snapshot_phase = False
        return False

    # ------------------------------------------------------------------ handlers
    def _on_start(self, obj, is_snapshot):
        sid = obj.get("id")
        label = "start id=%d" % sid if _is_int(sid) else "start"
        self._check_fields(obj, label, ints=("id", "pg"), nums=("x", "y", "w"), strs=("c",))
        if not _is_int(sid):
            return
        color = obj.get("c")
        if isinstance(color, str) and not _COLOR_RE.match(color):
            self.warn("%s: colour %r is not #RRGGBB" % (label, color))
        if sid in self.strokes:
            self.error("%s: duplicate start, stroke id already seen" % label)
            return
        if self.last_id is not None and sid < self.last_id:
            self.error("%s: stroke id decreased (previous max id=%d)" % (label, self.last_id))
        open_ids = [oid for oid, st in self.strokes.items()
                    if st["state"] == "open" and not st["abandoned"]]
        if open_ids:
            self.error("%s: started while stroke id=%d is still open (no end)"
                       % (label, max(open_ids)))
        if self.last_id is None or sid > self.last_id:
            self.last_id = sid
        self.strokes[sid] = {"kind": "snapshot" if is_snapshot else "live",
                             "state": "open", "end_kind": None,
                             "abandoned": False, "continued": False, "points": 0}
        if is_snapshot:
            self.snapshot_ids.add(sid)
            if self.last_snapshot_id is None or sid > self.last_snapshot_id:
                self.last_snapshot_id = sid

    def _on_pt(self, obj, is_snapshot):
        sid = obj.get("id")
        label = "pt id=%d" % sid if _is_int(sid) else "pt"
        self._check_fields(obj, label, ints=("id",), nums=("x", "y", "pr"))
        if not _is_int(sid):
            return
        st = self.strokes.get(sid)
        if st is None:
            self.error("%s: pt before any start for this stroke" % label)
            return
        if self.last_id is not None and sid < self.last_id:
            self.error("%s: stroke id decreased (previous max id=%d)" % (label, self.last_id))
        if st["state"] == "ended":
            if (st["end_kind"] == "synthetic" and sid == self.last_snapshot_id
                    and not st["continued"]):
                # stroke was still being drawn when the snapshot was taken:
                # the snapshot's synthetic end does not close it
                st["state"] = "open"
                st["end_kind"] = None
                st["continued"] = True
                self.snapshot_continued += 1
                self.warn("%s: snapshot stroke continued with live points" % label)
            else:
                self.error("%s: pt after end" % label)
        st["points"] += 1
        self.points += 1
        if is_snapshot:
            self.points_snapshot += 1
        else:
            self.points_live += 1

    def _on_end(self, obj, is_snapshot):
        sid = obj.get("id")
        label = "end id=%d" % sid if _is_int(sid) else "end"
        self._check_fields(obj, label, ints=("id",))
        if not _is_int(sid):
            return
        st = self.strokes.get(sid)
        if st is None:
            self.error("%s: end for an unknown stroke id" % label)
            return
        if self.last_id is not None and sid < self.last_id:
            self.error("%s: stroke id decreased (previous max id=%d)" % (label, self.last_id))
        if st["state"] == "ended":
            if (st["end_kind"] == "synthetic" and sid == self.last_snapshot_id
                    and not st["continued"]):
                # live end for the stroke that was still open when the snapshot was taken
                st["end_kind"] = "real"
                self.snapshot_closed_live += 1
                return
            self.error("%s: duplicate end for this stroke" % label)
            return
        st["state"] = "ended"
        st["end_kind"] = "synthetic" if is_snapshot else "real"

    def _on_control(self, kind):
        self.controls[kind] = self.controls.get(kind, 0) + 1
        # clear/page drop the current stroke server-side; open strokes may be
        # abandoned without an end frame and must not trip the overlap check
        for st in self.strokes.values():
            if st["state"] == "open":
                st["abandoned"] = True

    def _check_fields(self, obj, label, ints=(), nums=(), strs=()):
        for key in ints:
            if key not in obj:
                self.error("%s: missing field '%s'" % (label, key))
            elif not _is_int(obj[key]):
                self.error("%s: field '%s' must be an integer, got %s"
                           % (label, key, _short(obj[key])))
        for key in nums:
            if key not in obj:
                self.error("%s: missing field '%s'" % (label, key))
            elif not _is_num(obj[key]):
                self.error("%s: field '%s' must be a number, got %s"
                           % (label, key, _short(obj[key])))
        for key in strs:
            if key not in obj:
                self.error("%s: missing field '%s'" % (label, key))
            elif not isinstance(obj[key], str):
                self.error("%s: field '%s' must be a string, got %s"
                           % (label, key, _short(obj[key])))

    # ------------------------------------------------------------------ results
    def payload(self):
        open_strokes = sum(1 for st in self.strokes.values() if st["state"] == "open")
        live_strokes = sum(1 for st in self.strokes.values() if st["kind"] == "live")
        return {
            "frames": self.frames,
            "frames_snapshot": self.frames_snapshot,
            "frames_live": self.frames_live,
            "frames_malformed": self.frames_malformed,
            "strokes": len(self.strokes),
            "strokes_snapshot": len(self.snapshot_ids),
            "strokes_live": live_strokes,
            "strokes_open": open_strokes,
            "points": self.points,
            "points_snapshot": self.points_snapshot,
            "points_live": self.points_live,
            "controls": dict(self.controls),
            "comments": self.comments,
            "ignored_fields": self.ignored_fields,
            "bytes": self.bytes,
            "snapshot_continued": self.snapshot_continued,
            "snapshot_closed_live": self.snapshot_closed_live,
            "error_count": self.error_count,
            "errors": list(self.errors),
            "warning_count": self.warning_count,
            "warnings": list(self.warnings),
        }


def _socket_of(resp, conn=None):
    """Best effort: the socket under an http.client response."""
    fp = getattr(resp, "fp", None)
    raw = getattr(fp, "raw", None)
    sock = getattr(raw, "_sock", None)
    if sock is None and conn is not None:
        sock = getattr(conn, "sock", None)
    return sock


def _preview(resp, limit=200):
    """Short body preview of a bad HTTP response, for error messages."""
    fp = getattr(resp, "fp", None)
    if fp is None:
        return None
    try:
        sock = _socket_of(resp)
        if sock is not None:
            sock.settimeout(1.0)
        raw = fp.read(limit)
    except Exception:
        return None
    text = " ".join(raw.decode("utf-8", "replace").split())
    return text[:limit] or None


def _consume(resp, conn, validator, deadline, budget, info):
    """Read SSE lines until the time budget expires or the server closes the stream."""
    fp = getattr(resp, "fp", None)
    if fp is None:
        validator.error("HTTP response carries no readable body")
        info["close"] = "read_error"
        return
    sock = _socket_of(resp, conn)
    if sock is not None and deadline is None:
        try:
            sock.settimeout(None)                 # --seconds 0: block until the server closes
        except OSError:
            sock = None

    data_lines = []
    closed = False
    interrupted = False
    detail = ""
    while True:
        if deadline is not None:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break                             # time budget spent, this is a normal finish
            if sock is not None:
                try:
                    sock.settimeout(remaining)
                except OSError:
                    sock = None
        try:
            line = fp.readline()
        except (TimeoutError, socket.timeout):
            if deadline is not None and time.monotonic() >= deadline - 0.02:
                break
            closed = True
            detail = "read timed out before the time budget expired"
            break
        except KeyboardInterrupt:
            interrupted = True
            break
        except OSError as exc:
            if deadline is not None and time.monotonic() >= deadline - 0.05:
                break
            closed = True
            detail = "%s: %s" % (type(exc).__name__, exc)
            break
        if not line:
            if deadline is not None and time.monotonic() >= deadline - 0.05:
                break
            closed = True
            detail = "server closed the connection"
            break
        validator.bytes += len(line)
        text = line.decode("utf-8", "replace").rstrip("\r\n")
        if not text:                              # blank line ends an event
            if data_lines:
                validator.feed_data("\n".join(data_lines))
                data_lines = []
            continue
        if text.startswith(":"):                  # ": ping" keep-alive comment
            validator.comments += 1
            continue
        field, _, value = text.partition(":")
        if field == "data":
            if value.startswith(" "):
                value = value[1:]
            data_lines.append(value)
        else:                                     # retry:, event:, id: ... unused here
            validator.ignored_fields += 1

    elapsed = time.monotonic() - validator.t0
    budget_txt = ("%.1f s" % budget) if budget else "no time budget"
    if data_lines:
        trailing = "\n".join(data_lines)
        if closed or interrupted:
            validator.error("stream ended in the middle of an event: %s" % _short(trailing))
        else:
            validator.warn("time budget ended in the middle of an event, payload dropped: %s"
                           % _short(trailing))
    if closed:
        validator.error("connection lost after %.2f s of %s: %s" % (elapsed, budget_txt, detail))
        info["close"] = "server_closed"
        info["close_detail"] = detail
    elif interrupted:
        validator.error("interrupted by the user after %.2f s of %s" % (elapsed, budget_txt))
        info["close"] = "interrupted"
    else:
        info["close"] = "timeout"


def collect(url, seconds):
    """Open the stream, read it for `seconds`, return (validator, info)."""
    validator = Validator()
    budget = seconds if seconds and seconds > 0 else None
    info = {"url": url, "status": None, "reason": None, "content_type": None,
            "close": None, "close_detail": None, "body_preview": None}

    parts = urlsplit(url)
    scheme = (parts.scheme or "").lower()
    if scheme not in ("http", "https") or not parts.hostname:
        validator.error("unsupported URL %r (expected http://host:port/stream)" % url)
        info["close"] = "bad_url"
        return validator, info
    try:
        port = parts.port
    except ValueError:
        validator.error("invalid port in URL %r" % url)
        info["close"] = "bad_url"
        return validator, info
    if port is None:
        port = 443 if scheme == "https" else 80
    target = parts.path or "/"
    if parts.query:
        target += "?" + parts.query
    connect_timeout = 5.0 if budget is None else min(5.0, max(0.5, budget))
    conn_cls = http.client.HTTPSConnection if scheme == "https" else http.client.HTTPConnection
    conn = conn_cls(parts.hostname, port, timeout=connect_timeout)
    resp = None
    try:
        conn.request("GET", target, headers={
            "Accept": "text/event-stream",
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "User-Agent": "stream_check/1.0",
        })
        resp = conn.getresponse()
        info["status"] = resp.status
        info["reason"] = resp.reason
        ctype = resp.getheader("Content-Type") or ""
        info["content_type"] = ctype
        if resp.status != 200:
            validator.error("HTTP status %d %s, expected 200"
                            % (resp.status, resp.reason or ""))
        if ctype.split(";")[0].strip().lower() != "text/event-stream":
            validator.error("Content-Type %r is not text/event-stream" % ctype)
        if validator.error_count:
            info["body_preview"] = _preview(resp)
            info["close"] = "http_error"
            return validator, info
        deadline = time.monotonic() + budget if budget else None
        _consume(resp, conn, validator, deadline, budget, info)
    except (OSError, http.client.HTTPException, ValueError) as exc:
        if resp is None:
            validator.error("cannot open %s: %s: %s" % (url, type(exc).__name__, exc))
            info["close"] = "connect_error"
        else:
            validator.error("reading %s failed: %s: %s" % (url, type(exc).__name__, exc))
            info["close"] = "read_error"
    finally:
        if resp is not None:
            try:
                resp.close()
            except Exception:
                pass
        try:
            conn.close()
        except Exception:
            pass
    if info["close"] is None:
        info["close"] = "timeout"
    return validator, info


def build_report(validator, info, seconds, expect_strokes):
    base = validator.payload()
    if expect_strokes is None:
        strokes_ok = None
    else:
        strokes_ok = base["strokes"] >= expect_strokes
    report = {
        "ok": base["error_count"] == 0 and strokes_ok is not False,
        "url": info.get("url"),
        "status": info.get("status"),
        "reason": info.get("reason"),
        "content_type": info.get("content_type"),
        "seconds": seconds,
        "elapsed_s": round(time.monotonic() - validator.t0, 3),
        "close": info.get("close"),
    }
    if info.get("close_detail"):
        report["close_detail"] = info["close_detail"]
    if info.get("body_preview"):
        report["body_preview"] = info["body_preview"]
    report.update(base)
    report["expected_strokes"] = expect_strokes
    report["strokes_ok"] = strokes_ok
    return report


def _row(label, value):
    return "%-11s %s" % (label + ":", value)


def format_human(report):
    budget = report["seconds"] if report["seconds"] and report["seconds"] > 0 else None
    budget_txt = ("%.1f s" % budget) if budget else "no time budget"
    http_bits = []
    if report["status"] is not None:
        http_bits.append(str(report["status"]))
    if report.get("reason"):
        http_bits.append(str(report["reason"]))
    if report["content_type"]:
        http_bits.append(str(report["content_type"]))

    lines = [
        _row("url", report["url"]),
        _row("http", "  ".join(http_bits) if http_bits else "-"),
        _row("elapsed", "%.2f s of %s (closed: %s)" % (report["elapsed_s"], budget_txt,
                                                       report["close"])),
        _row("frames", "%d  (snapshot %d, live %d)" % (report["frames"],
                                                       report["frames_snapshot"],
                                                       report["frames_live"])),
        _row("strokes", "%d  (snapshot %d, live %d, still open %d)"
             % (report["strokes"], report["strokes_snapshot"], report["strokes_live"],
                report["strokes_open"])),
        _row("points", "%d  (snapshot %d, live %d)" % (report["points"],
                                                       report["points_snapshot"],
                                                       report["points_live"])),
        _row("control", "clear %d, page %d" % (report["controls"].get("clear", 0),
                                               report["controls"].get("page", 0))),
        _row("comments", "%d keep-alive comment(s)" % report["comments"]),
        _row("bytes", "%d" % report["bytes"]),
    ]
    if report["expected_strokes"] is not None:
        verdict = "met" if report["strokes_ok"] else "NOT met"
        lines.append(_row("expected", ">= %d strokes -> %s (%d seen, snapshot included)"
                          % (report["expected_strokes"], verdict, report["strokes"])))
    if report["error_count"]:
        lines.append(_row("errors", "%d" % report["error_count"]))
        for item in report["errors"]:
            lines.append("  [frame %d @%.2fs] %s" % (item["frame"], item["t"], item["msg"]))
        hidden = report["error_count"] - len(report["errors"])
        if hidden > 0:
            lines.append("  ... %d more error(s) not shown" % hidden)
    else:
        lines.append(_row("errors", "none"))
    if report["warning_count"]:
        lines.append(_row("warnings", "%d" % report["warning_count"]))
        for item in report["warnings"]:
            lines.append("  [frame %d @%.2fs] %s" % (item["frame"], item["t"], item["msg"]))
        hidden = report["warning_count"] - len(report["warnings"])
        if hidden > 0:
            lines.append("  ... %d more warning(s) not shown" % hidden)
    if report.get("body_preview"):
        lines.append(_row("body", report["body_preview"]))
    lines.append(_row("result", "OK" if report["ok"] else "FAIL"))
    return "\n".join(lines)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(
        prog="stream_check.py",
        description="Validate the SSE stroke stream of the BOOX whiteboard app (GET /stream).",
        epilog="Exit code 0 = clean protocol and --expect-strokes met (if given); "
               "1 = protocol errors, bad HTTP response, connection closed early or too few strokes.",
    )
    parser.add_argument("--url", default=DEFAULT_URL,
                        help="stream URL (default: %(default)s)")
    parser.add_argument("--seconds", type=float, default=10.0,
                        help="how long to read the stream in seconds; 0 = until the server closes "
                             "(default: %(default)s)")
    parser.add_argument("--expect-strokes", type=int, default=None, metavar="N",
                        help="require at least N strokes in total (snapshot replay included)")
    parser.add_argument("--json", action="store_true",
                        help="print one JSON object instead of the text summary")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    validator, info = collect(args.url, args.seconds)
    report = build_report(validator, info, args.seconds, args.expect_strokes)
    if args.json:
        print(json.dumps(report, ensure_ascii=False))
    else:
        print(format_human(report))
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
