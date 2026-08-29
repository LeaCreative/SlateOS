#!/usr/bin/env python3
"""sessionStart: remind agents of regression gates."""
from __future__ import annotations

import json
import sys

MSG = (
    "Slate regression gates are in force. Before paint/OTA/BLE/power/ownership/"
    "notification work: read docs/lessons-learned.md. End gated handovers with a "
    "'Do not regress:' block. See AGENTS.md and docs/agent-enforcement.md."
)


def main() -> None:
    try:
        json.load(sys.stdin)
    except Exception:
        pass
    # additional_context is injected into the agent session.
    print(
        json.dumps(
            {
                "additional_context": MSG,
            }
        )
    )


if __name__ == "__main__":
    main()
