#!/usr/bin/env python3
"""afterFileEdit: inject checklist when gated paths change; arm stop follow-up."""
from __future__ import annotations

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FLAG = Path(__file__).resolve().parent / ".gated_edit_pending"

GATED = (
    ("OtaXfer", "OTA lock-step (N-19): sendable==0 while sent!=acked; do not reopen multi-chunk window. See docs/lessons-learned.md §A."),
    ("SlateOtaService", "OTA service: keep HB during transfer; Streaming boost; lock-step via OtaSenderState."),
    ("ota_xfer", "Firmware OTA: ACK window / HB pet; phone must stay lock-step (p116)."),
    ("local_core", "Paint/ownership: no full-screen paint in drain; choke point Core::show_current."),
    ("local_ui", "Local UI: digest/CLEAR behaviour; do not reintroduce popup overlays without lessons §C."),
    ("session.cpp", "SCREEN_POP / show_watch_face: mark_paint_pending; paint after drain (and input if needed)."),
    ("power.cpp", "Ambient: apply_profile radio-only; power::enter(Ambient) only when Core sleeping (m44)."),
    ("power.hpp", "Ambient/power API: see docs/lessons-learned.md invariant 4."),
    ("main.cpp", "app_loop: Ambient gate, paint flush, updating_ latch — read lessons-learned before changing."),
    ("SystemNotifCodec", "Do not reintroduce FLAG_POPUP / EVENT_ALERT without lessons §C design."),
    ("WatchSettings", "Popup settings must stay forced off unless popup design is re-proven."),
)


def normalize(path: str) -> str:
    return path.replace("\\", "/")


def main() -> None:
    try:
        payload = json.load(sys.stdin)
    except Exception:
        print("{}")
        return

    path = (
        payload.get("file_path")
        or payload.get("path")
        or payload.get("filePath")
        or ""
    )
    if isinstance(path, list):
        path = path[0] if path else ""
    path = normalize(str(path))

    tips = []
    seen = set()
    for needle, tip in GATED:
        if needle in path and tip not in seen:
            seen.add(tip)
            tips.append(tip)

    if not tips:
        print("{}")
        return

    try:
        FLAG.write_text("1\n", encoding="utf-8")
    except OSError:
        pass

    ctx = (
        "Gated file edited. Follow docs/lessons-learned.md and end handover with "
        "'Do not regress:'.\n- " + "\n- ".join(tips)
    )
    print(json.dumps({"additional_context": ctx}))


if __name__ == "__main__":
    main()
