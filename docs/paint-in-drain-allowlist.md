# Paint-in-drain allowlist

Normative machine file: [`scripts/paint_in_drain_allowlist.json`](../scripts/paint_in_drain_allowlist.json).  
Checker: `python scripts/check_paint_in_drain.py` (also via `scripts/run_invariant_tests.ps1`).

## Rule

Drain-reachable code must not call full-screen local paint helpers
(`show_current`, `show_ota_progress`, `show_diag_band`) or local `push_list`
except entries listed below.

**Permanent exceptions:**

| Site | Callee | Why |
|---|---|---|
| `main.cpp::apply_list` | `push_list` | Remote DISPLAY apply |
| `local_core.cpp::end_call_screen` | `show_current` | Only when **not** in drain (button/tap/tick); SYSTEM CallEnd uses `mark_paint_pending` |

SYSTEM stubs / Body / CALL enter / SETTINGS_SYNC were migrated in **m45** to
`mark_paint_pending` (see [`paint-in-drain-analysis-plan.md`](paint-in-drain-analysis-plan.md)).

## Seeds / cross-TU edges

Seeds and explicit cross-file edges live in the JSON. When adding a drain
handler, add a seed or edge.

## Layer B + sim

Runtime: `include/paint_drain_guard.hpp`. Host:
`test_paint_drain_guard`, `test_paint_drain_storm`
(`kPaintDrainMigrationComplete = true`).
