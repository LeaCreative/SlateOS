# Agent enforcement (how we stop repeating the same bugs)

> Policy for humans and agents. Companion to
> [`lessons-learned.md`](lessons-learned.md). Updated **27 August 2026**.

Prose alone failed: fixes were “superseded,” twin paths left live, and cleanups
deleted choke-point helpers. This repo now **forces** the gates into agent
context and handovers.

---

## What is required of every agent

1. **Read** [`lessons-learned.md`](lessons-learned.md) before paint / OTA /
   BLE session / power / ownership / notification overlay work.
2. **Run** the anti-pattern checklist before DFU / “fixed” claims.
3. **End** gated handovers with a **`Do not regress:`** block (see
   [`AGENTS.md`](../AGENTS.md)).
4. **Update** [`issue-prompts-open.md`](issue-prompts-open.md) in the same turn;
   add durable rules to `lessons-learned.md` when a new pattern is learned.
5. **Never** delete a choke-point without naming the replacement invariant.

Operator observation still outranks inference. Version bumps + Pixel install
rules are unchanged (`.cursor/rules/companion-install.mdc`).

---

## Mechanisms (already in tree)

| Layer | What it does |
|---|---|
| [`AGENTS.md`](../AGENTS.md) | Repo entry for agents; mandatory reading + handover template |
| [`CLAUDE.md`](../CLAUDE.md) working practice | First bullet points at `lessons-learned.md` |
| `.cursor/rules/lessons-learned.mdc` | **alwaysApply** — checklist + Do not regress |
| `.cursor/rules/ota-lockstep.mdc` | Fires on OTA sources — N-19 lock-step |
| `.cursor/rules/paint-ownership.mdc` | Fires on main/local_core/session/UI |
| `.cursor/rules/ambient-power.mdc` | Fires on power + main — m44 Ambient gate |
| `.cursor/hooks.json` | sessionStart reminder; afterFileEdit tips on gated paths; stop follow-up **only** after a gated edit |
| `.cursor/rules/invariant-tests.mdc` | **alwaysApply** — run `scripts/run_invariant_tests.ps1` before OTA/Ambient DFU |
| `scripts/run_invariant_tests.ps1` | paint-in-drain checker + N-19 + m44 ambient + `paint_drain_guard` + **`paint_drain_storm`** |
| `scripts/check_paint_in_drain.py` | Layer A: drain seeds must not reach local `show_current` without allowlist |
| `docs/paint-in-drain-allowlist.md` | Human summary of allowlist debt (JSON is normative) |
| `tests/host/paint_loop_harness.hpp` | App-loop sim (`drain* → paint → input → paint`) for agents before DFU |
| `tests/host/test_paint_drain_storm.cpp` | UPSERT storm / CALL / owns skew / second flush / sleep→CALL |

Hooks use `python` (Windows + Unix). Flag file:
`.cursor/hooks/.gated_edit_pending` (gitignored).

---

## What agents must not do

- Treat “superseded” rows in `issue-prompts-open.md` as “safe to forget.”
- “Clean up” paint/Ambient/OTA helpers without a replacement gate + test.
- Reopen OTA multi-chunk credit against one-slot AppInbox.
- Call `power::enter(Ambient)` while Core is awake “for radio savings.”
- Reintroduce full-screen notif/calendar popups without lessons §C.

---

## Next hardening (tests) — landed

One command (repo root) before OTA/Ambient DFU:

```powershell
powershell -File scripts/run_invariant_tests.ps1
```

That runs:

1. `:sdp-tests:test --tests slate.ota.OtaXferTest` (N-19)
2. Host `ambient_power_policy` (m44)

Cursor rule: `.cursor/rules/invariant-tests.mdc` (alwaysApply).

Weakening `OtaSenderState.sendable` / in-flight CREDIT ignore, or reverting
`ambient_display_action` so awake+Ambient-profile enters LCD sleep, must fail
these tests.
