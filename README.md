# BOOX Whiteboard

A live whiteboard for meetings (Meet / Zoom / Teams / Slack) on a **BOOX Note Air 5C** e-ink tablet.
You write with the stylus; participants see the board in a shared browser window.
**Zero installation** on their machines.

## Hardware and environment

| Item | Value |
|---|---|
| Tablet | BOOX Note Air 5C, colour e-ink (Kaleido 3) |
| System | Android 15 (SDK 35), firmware 4.3.1 |
| Panel | 1860 × 2480, Wacom stylus via `/dev/input/event5` |
| SDK | onyxsdk-pen 1.5.9, onyxsdk-device 1.8.10 |
| Build | Gradle 8.14.3, JDK from Android Studio |

## Architecture (state REF7)

```
/dev/input/event5 ──► PenReader (thread) ──► InkSurface (ARGB bitmap)
                                                    │
                                     ┌──────────────┴──────────────┐
                                     ▼                             ▼
                           driver handwriting layer      stroke outline for viewers
                      drawScreenHandWritingBitmap()      (next: WebSocket stream)
```

Key decisions:

- **We read the stylus ourselves** (evdev), not through `TouchHelper` — full control over the points.
- **The driver preview stays enabled** and our bitmap tiles are pushed **together with it** during a stroke — the tiles are what cover the prediction artefacts ("needles").
- The handwriting session (`setScreenHandWritingPenState` 1 → `enterScribbleMode` → 2) is **kept open** with no idle timer, because closing it costs tempo.
- The tile bitmap is pushed **without any transformation** (`drawBitmap(src → dst)`, anchor `Point(left, top + 62)`) — every added matrix broke the picture (see issues). The 62 px is the status bar: the view starts that far below the top of the screen.

## Known problems

Tracked as **GitHub Issues** in this repo and on the project board:
<https://github.com/users/pteczar/projects/1>

## Roadmap

- **P1** — stream the board to a browser (WebSocket, canvas viewer, QR join): #9, #10, #11
- **P2** — tools: colours/widths (#12), eraser (#13), undo/redo (#14), pages (#15)
- **P3** — infinite canvas (#16), sticky notes/arrows/lasso (#17), sharing toggle + laser (#18)

Details: `docs/PLAN-ROADMAP.md`.

## Documentation language

All documentation and issues in this repository are written in **English**. Polish originals of the
early research notes are kept under `docs/archive/` for traceability.


## Versions

`versions/` holds archives of every attempt (`MainActivity.<name>.java.txt`), including:

- `REF5` / `E5-ref` — early reference: preview draws during the stroke, our bitmap pushed at pen-up,
- `REF7` — **current accepted state**: 1:1 coverage, persistent session, panel warm-up,
- `C` — the mask hack variant (accepted earlier for speed),
- `FED-proba` / `FED-hold` — dead end (FW 4.3 documentation: the stroke API draws nothing),
- `GOOD`, `v11`, `v8backup` — early versions.

## Build and install

```bash
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
~/.gradle/wrapper/dists/gradle-8.14.3-all/*/gradle-8.14.3/bin/gradle --no-daemon -q assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell am start -n pl.teczar.onyxspike/.MainActivity
```

After a tablet reboot the package may be disabled: `adb shell pm enable pl.teczar.onyxspike`.

## Working rules

1. **Never touch the BOOX Notes app** or its data.
2. One change at a time, measured. No "by feel" changes.
3. The reference state is committed and tagged — go back to it when an experiment hurts tempo.
4. Everything local: no cloud, no root.
