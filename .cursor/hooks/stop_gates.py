#!/usr/bin/env python3
"""stop: follow up only after a gated-path edit this session."""
from __future__ import annotations

import json
import sys
from pathlib import Path

FLAG = Path(__file__).resolve().parent / ".gated_edit_pending"

FOLLOW_UP = (
    "Gated files were edited this turn. Confirm docs/lessons-learned.md was "
    "considered and the user-facing summary includes a 'Do not regress:' block. "
    "If missing, add it now. If you taught a durable rule, update "
    "docs/lessons-learned.md in this turn."
)


def main() -> None:
    try:
        json.load(sys.stdin)
    except Exception:
        pass

    if not FLAG.exists():
        print("{}")
        return

    try:
        FLAG.unlink()
    except OSError:
        pass

    print(json.dumps({"followup_message": FOLLOW_UP}))


if __name__ == "__main__":
    main()
