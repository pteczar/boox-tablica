# tools/

Developer scripts for the BOOX whiteboard spike. Python 3, standard library only.

## stream_check.py

Validates the Server-Sent Events stroke stream served by the app at `GET /stream`.
It connects, reads for a fixed time budget, parses every `data:` frame and checks the
stroke protocol:

- each `start` must come before the `pt`s and the `end` of the same stroke id,
- stroke ids must never go backwards and must never be reused,
- a `pt` without a prior `start` and an `end` for an unknown id are errors,
- a stroke must not start while another one is still open (no `end`),
- the HTTP status must be 200 and `Content-Type` must be `text/event-stream`.

On connect the server replays a snapshot of all stored strokes (`start` frames flagged
`"sn":1`) before the live stream; the summary reports snapshot and live
frames/strokes/points separately. A stroke that was still being drawn when the snapshot
was taken is continued by its live points and live `end` without being flagged.

The summary prints frames, strokes, points, snapshot vs live split, keep-alive comments,
payload bytes, elapsed time and the error list. A server that closes or restarts
mid-stream is reported as an error — no traceback. Exit code `0` when the protocol is
clean and `--expect-strokes` (if given) is met, `1` otherwise.

| Option | Default | Meaning |
|---|---|---|
| `--url URL` | `http://127.0.0.1:18080/stream` | stream endpoint |
| `--seconds S` | `10` | read budget in seconds; `0` reads until the server closes |
| `--expect-strokes N` | — | fail unless at least `N` strokes were seen (snapshot replay included) |
| `--json` | off | print one JSON object instead of the text summary |

Example — read the tablet stream for 15 s while drawing, require at least three strokes:

```bash
python tools/stream_check.py --url http://127.0.0.1:18080/stream --seconds 15 --expect-strokes 3
```

Add `--json` for machine-readable output; the same command with `| python -m json.tool`
prints it indented.

Note: the app listens on port 8080 on the tablet, the default URL assumes it is reachable
on the host as 18080 (for example `adb forward tcp:18080 tcp:8080`), otherwise pass the
tablet's address with `--url http://<tablet-ip>:8080/stream`.

## measure_offset.py

Measures the stroke offset from a photo of the tablet screen (calibration-mark blob
centres, suggests native/pushed pairs). Usage: `python tools/measure_offset.py photo.jpg`.
