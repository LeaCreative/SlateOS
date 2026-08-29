# Plan: full paint-in-drain static analysis

> Goal: make it **mechanically impossible** (or CI-failing) to put a full-screen
> SPI paint on the AppInbox drain path again — the failure mode that froze the
> face under UPSERT storms (m33) and blocked the one-slot inbox (N-19).
>
> Written **28 August 2026**. **Layer A + B landed** (checker + allowlist +
> `paint_drain_guard` + host test). Migration of SYSTEM/CALL/settings inline
> paint remains open — see § Migration plan (GitNexus) below.
> Related: [`lessons-learned.md`](lessons-learned.md) invariant 1,
> [`invariant-tests-plan.md`](invariant-tests-plan.md) (OTA/Ambient already locked),
> [`paint-in-drain-allowlist.md`](paint-in-drain-allowlist.md).

---

## What “paint-in-drain” means here

Every inbound SDP message (CONTROL / DISPLAY / SYSTEM / ASSET / OTA) is handled
on the **app task** inside:

```text
app_loop:
  while (g_link.drain_app_messages()) { }   // → on_app_message → …
  if (take_paint_pending()) show_current(); // coalesced local paint — OK
```

`drain_app_messages()` pops **one** inbox slot and runs `on_app_message`
synchronously. A full local paint (`Core::show_current` → `push_list` →
~200 ms SPI) inside that call:

1. Holds the app task for hundreds of ms.
2. Blocks CREDIT / the next message (one-slot AppInbox).
3. Stacks under reconnect UPSERT storms → frozen face with haptic still firing.

**That** is paint-in-drain. It is distinct from:

| Allowed on drain path | Why |
|---|---|
| `mark_paint_pending()` | Defers paint to post-drain flush |
| Phone **DISPLAY** `apply_list` → `Interpreter::push_list` | Remote screen *is* the message; must apply now (still SPI-costly — keep lists lean) |
| Haptic, settings merge, OTA flash write, CREDIT send | Not a full-face local rebuild |
| Band-only / OTA banner outside the drain `while` | Separate budget (N-22) |

**Forbidden on drain path (local UI):**

- `Core::show_current()`
- `enter_call` / `end_call_screen` / `enter_alert` if they paint inline
- Any other `hooks_.push_list` used to draw a **local** screen (face, shade,
  settings, CALL chrome) from a message handler

Today several SYSTEM paths still paint inline (`on_system_message` Body /
StubNew / StubUpdate / `enter_call`). The analysis exists to **find and keep
finding** those — then drive them to `mark_paint_pending()`.

---

## What the analysis will entail

Three layers, in order. Each layer is shippable alone; later layers catch what
earlier ones miss.

### Layer A — Inventory + allowlist (docs + script, 1–2 sessions)

1. **Build a call-site inventory** of every `show_current(`, `push_list(`,
   `enter_call(`, `end_call_screen(`, `enter_alert(` in `src/` / `include/`.
2. Tag each site: `drain-reachable` | `app_loop-only` | `init` | `input` |
   `tick` | `unknown`.
3. Publish an **allowlist** in e.g. `docs/paint-in-drain-allowlist.md`:
   - Drain-reachable + paint = **violation** unless explicitly listed with a
     written exception (today: DISPLAY `apply_list` only).
4. Add a **Python checker** (`scripts/check_paint_in_drain.py`) that:
   - Parses a small, maintained **seed set** of drain-entry functions
     (`on_app_message`, `Session::on_control`, `Session::on_display`,
     `Core::on_system_message`, …).
   - Walks same-TU / listed-file call edges with a dumb regex/AST-lite graph
     (good enough for this C++ style: few virtuals on these paths).
   - Fails if a seed reaches `show_current` / local `push_list` without an
     allowlist entry.

**Done when:** Script exits non-zero if someone adds `show_current()` inside
`on_system_message` without updating the allowlist; CI/agent can run it via
`run_invariant_tests.ps1` or a sibling script.

**Limits:** Will miss cross-TU edges and function pointers unless listed.
Hooks (`show_watch_face` → must stay `mark_paint_pending` only) need explicit
seeds.

### Layer B — Runtime drain guard (firmware debug + host test)

1. Add `ble::AppInbox` / `Link` or a file-local `g_in_app_drain` set true for
   the duration of `drain_one` / `on_app_message`.
2. In `Core::show_current` (and optionally `core_push_list` when
   `local_owns`): if `g_in_app_drain` and build is debug/host-test,
   **assert or count** `diag_paint_in_drain++`.
3. Host test: drive a fake SYSTEM UPSERT through the same handler path; expect
   **zero** full paints (or only allowlisted DISPLAY).

**Done when:** Accidental reintroduction fails a host test without clang-tidy.

**Limits:** Only fires on executed paths; does not replace static inventory.

### Layer C — Real static analysis (optional hardening)

If Layer A’s graph is too leaky:

| Option | Effort | Fit |
|---|---|---|
| **clang-tidy custom check** (AST matcher: call to `show_current` whose
    callstack includes `on_app_message`) | High | Best long-term if clang-tidy already in CI |
| **CodeQL / clang SSA** path query | Medium–high | Needs CI image |
| **IWYU-style annotation** `[[slate::drain_safe]]` / `[[slate::no_paint]]` on
    handlers + a tidy check | Medium | Self-documenting |

Recommend **only after** Layer A+B land and known inline paints are migrated.

---

## Migration work the analysis will force

Static analysis without cleanup just documents debt. Couple the plan to a
**fix pass** (can be a follow-up PR):

| Current drain-path paint | Target |
|---|---|
| `on_system_message` Body → `show_current` | `mark_paint_pending` (+ ensure post-drain flush) |
| StubNew / StubUpdate / Removed on Face/Notifs → `show_current` | `mark_paint_pending` |
| `enter_call` / `end_call_screen` inline paint | `mark_paint_pending` **after** owns sync (see risks) — not a general overlay flush stack |
| DISPLAY `apply_list` | **Keep** (allowlisted); optionally meter SPI time |

After migration, allowlist should contain **only** DISPLAY apply (and any
conscious exception signed off in lessons-learned).

---

## Migration risks — and how to deal with each

These are the failure modes that made the popup-era paint experiments painful.
Every mitigation is **required** for Step 4; do not ship CALL/stub deferral
without the matching row.

### 1. Buzz / CALL without paint (haptic fires, LCD stays old)

**Cause:** Haptic runs in the handler; paint waits for
`take_paint_pending() && g_local_owns_screen`. Silent no-ops from
`updating_`, sleep, digest match, or **owns-flag skew** drop the paint.

**Deal with it:**

1. **Sync both owns flags in `enter_call`.** Today `enter_call` only calls
   `Core::set_local_owns_screen(true)`. Post-drain flush gates on
   `g_local_owns_screen` in `main.cpp`. If a remote DISPLAY had owns=false,
   deferred CALL paint is **skipped** while inline `show_current` still worked
   (it checks Core’s flag). Fix: reclaim hook that sets **both**
   `g_local_owns_screen` and Core, or change the flush to
   `take_paint_pending() && (g_local_owns_screen || core.local_owns())` and
   sync them. Prefer one owns source of truth long-term; for migration, sync
   both at reclaim.
2. **`forget_pushed_digest()` when screen identity changes** (Face→Call,
   Call→Face, Face→NotifDetail) before pending, so digest coalesce cannot
   skip the first CALL/Face frame.
3. **Do not set `updating_` from SYSTEM.** CALL during OTA latch is rare;
   if needed, CALL may use a one-shot bypass *outside* drain (post-drain only),
   never inside drain. Prefer “CALL waits until latch clears” over reintroducing
   `show_current_ignore_updating` as a general API.
4. **Host test:** SYSTEM CallAlert → after one `drain` + flush, push_list
   count ≥ 1 and screen == Call. Fail if haptic path ran with zero pushes.
5. **Wrist check:** incoming call with companion focused on launcher (remote
   depth &gt; 0) — CALL must still paint.

### 2. Missed flush timing (pending set after post-drain paint)

**Cause:** Flush runs once after the drain `while`, before input. Anything that
only marks pending later in the same iteration (input SCREEN_POP was the classic
case) misses that flush.

**Deal with it:**

1. SYSTEM/CALL migration only marks pending **inside** drain handlers — those
   always hit the existing post-drain flush. No change needed for that path.
2. Keep (or restore if missing) a **second** `take_paint_pending` flush after
   input handling whenever SCREEN_POP / local navigation can set pending after
   the first flush — document as mandatory in `paint-ownership.mdc`. Migration
   PR must not remove it.
3. Host/integration note: one drain iteration must be modeled as
   `drain* → paint → input → paint` in tests that touch reclaim.

### 3. CALL / end_call latency (vibe before chrome)

**Cause:** Deferred paint is same loop iteration (usually &lt; few ms after
handler) unless the drain `while` processes many messages or SPI is busy.

**Deal with it:**

1. Accept **one** coalesced paint after the drain batch — that is the point.
2. **Do not** re-add inline paint for “snappiness.”
3. Ensure `wake_display` runs **before** pending (already true in
   `enter_call`) so the panel is out of SLPIN when flush runs.
4. Operator acceptance: CALL chrome within the same gesture window as today
   (~sub-second). If not, measure phase 7 (post-drain paint) — do not put paint
   back in drain.
5. Migrate **stubs first**, **CALL last**, so latency risk is isolated.

### 4. Coalescing away intermediate UI

**Cause:** Face → Notifs → Face in one drain batch → one paint of final state.

**Deal with it:**

1. Treat final-state paint as **correct** for UPSERT storms (m33 root cause was
   opposite).
2. Do not add multi-flush or animation queues.
3. If a product need appears for intermediate frames, that is a new design —
   not part of this migration.
4. Host test: N StubUpdates in one drain → exactly one `show_current` /
   push_list from the flush (not N).

### 5. `wake_display` + pending drawing the wrong screen

**Cause:** Sleep wake sets `paint_pending_` for the **previous** screen;
`enter_call` must reclaim so flush draws CALL.

**Deal with it:**

1. Keep current order in `enter_call`: **owns reclaim → set Screen::Call →
   wake_display → haptic → mark_paint_pending** (replace show_current only).
2. Comment in code: wake’s pending must not outrank Call screen identity;
   screen enum is already Call before wake.
3. Host test: Core sleeping → CallAlert → awake, screen Call, one successful
   push after flush.
4. `end_call_screen`: set Face, forget digest, mark pending (same owns rules).

### 6. Relearning popup-era machinery

**Cause:** A “flush_call_overlay” helper grows into ALERT/EVENT/paint_local_now
/ dual latch bypasses.

**Deal with it:**

1. **Hard scope:** only `Screen::Call` (phone CALL). No ALERT/EVENT.
2. Prefer **zero** new helpers: `mark_paint_pending` + owns sync + digest
   forget is enough if post-drain flush is correct.
3. If a CALL-only flush is unavoidable, name it `flush_call_screen`, gate on
   `screen == Call`, and list it under lessons-learned **Do not bring back**
   expansion (no FLAG_POPUP).
4. PR checklist: diff must not reintroduce `enter_overlay`, `FLAG_POPUP`,
   `EventAlert` paint, or `paint_local_now` as a general bypass.
5. Index EvoTime in GitNexus **before** CALL migration; `impact` on
   `enter_call` / `show_current` to list unexpected callers — map only, still
   require wrist check.

### 7. False confidence from Layer A alone (allowlist hides debt)

**Cause:** Script goes green by allowlisting every current `show_current` in
SYSTEM paths; migration never happens; wrist still freezes under UPSERT storm.

**Deal with it:**

1. Allowlist entries for drain-path local paint must have an **expiry**
   (milestone or date) and a tracking row in `issue-prompts-open.md`.
2. Layer B host test for StubNew storm must land **before** or **with** the
   first stub migration — counter must go to zero, not stay allowlisted.
3. Definition of done for Step 4: allowlist local-paint exceptions for SYSTEM
   / CALL = **empty**; only DISPLAY `apply_list` remains.
4. Do not close the open-work item until wrist confirms notif shade update +
   CALL under remote focus.

### Order that respects the mitigations

| Order | Change | Why |
|---|---|---|
| 1 | Layer A + B (instrument, no behaviour change) | Catch regressions while migrating |
| 2 | Owns-flag sync for reclaim (CALL + any local reclaim) | Unblocks safe deferral |
| 3 | StubNew / StubUpdate / Removed / Body → pending + digest forget | Lower stakes than CALL |
| 4 | Host: UPSERT storm = one paint; CallAlert paints after flush | PC gate |
| 5 | `enter_call` / `end_call_screen` → pending | Highest product risk last |
| 6 | Wrist: shade UPSERT storm + CALL over launcher | Operator sign-off |
| 7 | Strip allowlist exceptions; fold checker into `run_invariant_tests.ps1` | Lock |

---

## Battery, timing interference, and the sim harness

### Battery / SPI energy

There is **no µA model** in host tests. Proxy metric: each successful
`push_list` ≈ one full-face SPI paint (~200 ms bus hold). Under an UPSERT
storm, painting **inside** drain multiplies that cost and blocks the one-slot
inbox (drops / CREDIT stall). Migration goal: **one** post-drain flush paint
per iteration → ~1× SPI instead of N×.

Ambient / backlight policy stays the separate m44 gate
(`ambient_display_action`). Do not conflate radio Ambient with paint-in-drain.

### Message timing / interference (what the plan already covers)

| Mode | Plan § | Sim coverage |
|---|---|---|
| Missed flush (pending after first paint) | §2 | `test_second_flush_after_input` |
| Coalesce N stubs → one paint | §4 | `test_upsert_storm_coalesce` (debt vs migrated) |
| Haptic without paint / owns skew | §1 | `test_owns_skew_call_over_remote` |
| Wake + pending wrong screen | §5 | `test_call_alert_from_sleep` |
| CALL latency under long drain | §3 | Same iteration as storm; no multi-ms SPI sim |
| TIME_SYNC must not paint in drain | — | `test_time_sync_defers_paint` |

Cross-channel races beyond “final state wins” and non-OTA CREDIT pacing are
**out of scope** for this harness (OTA → `OtaXferTest` N-19).

### Harness (mandatory before paint DFU)

| Piece | Path |
|---|---|
| Loop model | `tests/host/paint_loop_harness.hpp` — `drain* → flush → input → flush` |
| Storm / CALL / owns / flush tests | `tests/host/test_paint_drain_storm.cpp` |
| Migration flip | `kPaintDrainMigrationComplete` in the harness — set **true** in the same PR that finishes M1–M4 |
| Layer B Scope counter | `test_paint_drain_guard` |
| Static allowlist | `scripts/check_paint_in_drain.py` |

**Agents (now and future):** before packaging DFU that touches
`local_core` / `session` / `main` message paths or ownership:

```powershell
powershell -File scripts/run_invariant_tests.ps1
```

That runs paint-in-drain static check + `paint_drain_guard` +
`paint_drain_storm` (+ OTA/Ambient). Do not ship if any fail.

To add a new interference scenario: enqueue bytes via
`Harness::make_upsert` / `make_call_alert` / CONTROL TIME_SYNC, call
`run_iteration`, assert `push_in_drain` / `push_in_flush` / screen / owns.

---

## How agents / CI will use it

1. **Script:** `powershell -File scripts/run_invariant_tests.ps1` — includes
   paint-in-drain checker, `paint_drain_guard`, **`paint_drain_storm`**
   (app-loop sim), OTA N-19, Ambient m44.
2. **Cursor rule:** `paint-ownership.mdc` / `invariant-tests.mdc` — before DFU
   that touches `local_core` / `session` / `main` message paths, run the suite.
3. **Harness:** `tests/host/paint_loop_harness.hpp` — extend here, do not
   invent a second loop model in ad-hoc tests.

Same pattern as N-19 / Ambient: **PC fail before wrist fail**.

---

## Suggested implementation order

| Step | Deliverable | Status |
|---|---|---|
| 1 | Allowlist doc + seed call graph script (Layer A); wire into docs | **Done** |
| 2 | Fix or allowlist every current hit so script is green on `main` | **Done** |
| 3 | Drain Scope + host counter test (Layer B) | **Done** |
| 3b | App-loop sim harness + storm/CALL/owns/flush tests | **Done** |
| 4 | Migrate paints (owns sync → stubs → settings → CALL); flip flag | **Done (m45)** |
| 5 | (Optional) clang-tidy / CodeQL (Layer C) | Only if A still misses bugs |

---

## Out of scope

- Banning DISPLAY `push_list` on drain (required for remote UI).
- Full whole-program C++ analysis of every haptic/SPI helper.
- Reintroducing popup overlay paint machinery.
- Post-input paint pass regression (separate plan item).

---

## Acceptance

- [x] Layer A script exists, documents allowlist, fails on a deliberate
      `show_current` in `enter_call` without allowlist
- [x] Current tree is green under that script (debt explicitly allowlisted
      with expiry **m46**)
- [x] Layer B host test (`test_paint_drain_guard`) proves Scope +
      `drain_one` increments paint-in-drain counter; `show_current` notes
      while depth &gt; 0
- [x] App-loop sim harness + `test_paint_drain_storm` (UPSERT storm, CallAlert,
      owns skew, second flush, sleep→CALL, TIME_SYNC) — wired into
      `run_invariant_tests.ps1`
- [x] Migration risks § dealt with (owns sync, digest forget, stub-then-CALL);
      `kPaintDrainMigrationComplete = true`; wrist CALL-over-remote still
      operator-confirmed
- [x] `docs/lessons-learned.md` + `agent-enforcement.md` point at the checker
- [x] Open work in `issue-prompts-open.md` tracks migration
- [x] `docs/lessons-learned.md` + `agent-enforcement.md` point at the checker
- [x] Open work in `issue-prompts-open.md` tracks migration

---

## Migration plan (GitNexus) — 28 Aug 2026

Index: GitNexus repo **`SlateOS`**. FTS may be disabled on Windows; use
`impact` / `context` + text search.

### Graph findings (do not trust absence of edges)

| Symbol | Upstream impact | Notes |
|---|---|---|
| `enter_call` | **LOW** (1): only `on_system_message` | Safe to change CALL paint last; narrow blast radius |
| `end_call_screen` | **HIGH** (5): `on_system_message`, `go_back`, `on_button_press`, `on_tap_elem`, `tick` | Dual path: input + drain — deferred paint must still flush after input |
| `show_current` | **CRITICAL** (~14 direct callers) | tick, go_back, on_button_press, on_tap_elem, settings swipe, poll_battery, init, alerts, SYSTEM, CALL, settings sync — **do not** change the function’s gates lightly; only replace **drain-path call sites** with `mark_paint_pending` |
| `apply_settings_sync` | Drain via CONTROL | Same debt class as stubs; migrate with stubs |
| `on_system_message` | GitNexus impact = **0 callers** | **False negative:** `main.cpp::on_app_message` calls `g_core.on_system_message` through a global — index misses it. Same for `g_session.on_control` / `on_display`. Layer A **cross_file_edges** are mandatory; re-confirm with ripgrep before claiming “unused” |
| `on_app_message` | Outgoing in graph mostly OTA/settings helpers | Does **not** list Core/Session methods — same global/method gap |

**Implication:** GitNexus is useful for *same-TU* blast radius (`enter_call`,
`show_current` callers). It is **not** sufficient alone for drain reachability;
keep the Python seed graph + allowlist as the gate.

### Concrete migration steps (behaviour change — separate PR(s))

Follow the mitigations table above. Do **not** migrate CALL before owns sync.

| # | Change | GitNexus / test gate |
|---|---|---|
| M1 | Sync `g_local_owns_screen` **and** `Core::set_local_owns_screen` on every local reclaim (`enter_call`, face restore, button-back) | Text-search both flags; host: CallAlert after remote DISPLAY still paints after flush |
| M2 | `on_system_message` Body / StubNew / StubUpdate / Removed / Cleared → `forget_pushed_digest` + `mark_paint_pending` (drop inline `show_current`) | Strip those allowlist rows; Layer A green; host: N stubs in one drain → one post-drain push |
| M3 | `apply_settings_sync` → `mark_paint_pending` | Strip allowlist row; SETTINGS_SYNC host/path check |
| M4 | `enter_call` / `end_call_screen` → pending (order: owns → Screen → wake → haptic → pending) | `impact enter_call` still only SYSTEM; also exercise button `end_call` (input path still needs post-input flush) |
| M5 | Wrist: UPSERT storm shade + CALL while launcher remote-focused | Operator sign-off |
| M6 | Allowlist local-paint exceptions empty; only `apply_list` → `push_list` | Checker debt lines gone |

Layer B follow-up after M2: extend host test so a stub UPSERT path through a
Core fake expects **`local_paint_count() == 0`** after drain (counter may still
tick today while debt remains).

### What not to do

- Do not reintroduce `FLAG_POPUP` / `paint_local_now` / EventAlert fullscreen.
- Do not “simplify” by painting in drain for snappiness.
- Do not delete `paint_drain_guard` Scope when cleaning AppInbox.