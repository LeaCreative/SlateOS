# Slate — lessons learned (mandatory for agents)

> **Read this before changing paint, OTA, BLE session, power/Ambient, screen
> ownership, notifications, or reconnect.** It compresses expensive
> build–flash–operator cycles into rules that keep getting rediscovered.
>
> Open work and current versions: [`issue-prompts-open.md`](issue-prompts-open.md).
> What works today: [`capabilities.md`](capabilities.md).
> Sub-apps: [`subapp-rules.md`](subapp-rules.md) first.
> Low-level drivers: [`infinitime-parity.md`](infinitime-parity.md) first.
>
> Updated **27 August 2026** (post m44 Ambient blank + p116 OTA lock-step).

---

## How to use this document

1. **Before coding** a change in the areas above, skim the matching section.
2. **Do not reintroduce** behaviours listed under *Do not bring back*.
3. **Prefer the choke-point fix** over sprinkling guards at call sites.
4. When a new lesson costs a flash cycle, **add it here in the same turn**.
5. **Enforcement is mandatory** — see [`AGENTS.md`](../AGENTS.md) and
   [`agent-enforcement.md`](agent-enforcement.md). Handovers for gated work
   must end with a **`Do not regress:`** block. Planned CI encoding:
   [`invariant-tests-plan.md`](invariant-tests-plan.md).

This is not a substitute for `issue-prompts-open.md` (status) or git history
(detail). It is the **pattern memory** so the next agent does not pay again.

---

## Meta rules (operator + process)

| Rule | Why it exists |
|---|---|
| **Operator observation outranks agent inference.** If they say the face is blank, it is blank — do not argue from “the code paints.” | Agents cannot see the sealed watch. |
| **Instrument before theorising.** Add one counter / one log line, get one reading, then fix. | Diag line 3; OTA RX op logs; face-restore counters. Guessing burned flashes. |
| **Bump face stamp (`0.1.0-mN`) and companion `versionCode` / `versionName` on every installable build.** Package DFU; install APK the same turn. | Static versions make “what’s on the wrist?” unanswerable. |
| **Confirm the stamp on hardware after OTA.** Face diag / HELLO must show the new `mN`. | Packaged zip ≠ flashed image more than once. |
| **Guard at the choke point** (`Core::show_current`, AppInbox CREDIT, OTA sendable). | Per-call-site gates failed three times (N-29/N-30/N-33). |
| **One flash = one clear hypothesis.** Ship the smallest change that tests it. | Popup era (m33–m40) stacked paint experiments; each masked the last. |
| **Rollback to a known-good baseline beats endless patches** when a feature area is toxic. | m41 removed notif/calendar full-screen popups back to `3e9b077` behaviour. |

---

## Hard architecture invariants

Forget these and you will recreate a “worked for two seconds then died” bug.

### 1. One-slot AppInbox (N-1 / N-19)

- GATT RX only reassembles and publishes into **one** pending message slot.
- CREDIT is withheld until the **app task** finishes apply.
- The phone must **never** assume a multi-chunk in-flight window for OTA or
  DISPLAY while that slot is busy.
- Painting (~200 ms SPI) **inside** drain blocks the inbox → drops / stalls /
  frozen face with haptic still firing.

**Lesson:** Mark paint pending in handlers; coalesce **one** paint after drain
(and a **second** flush after input when SCREEN_POP / button `end_call` can
set pending). Sync `g_local_owns_screen` whenever Core reclaims
(`on_local_owns_changed`). Never full-screen `show_current()` / `push_list` in
the middle of `drain_app_messages` (DISPLAY `apply_list` excepted).

### 2. Local vs remote screen ownership

- `g_local_owns_screen` / `Core::local_owns_screen_` gate every local repaint.
- Phone DISPLAY sets owns=false; SCREEN_POP / reclaim sets owns=true and
  usually only **`mark_paint_pending()`**.
- A paint flush that runs **only before input** misses SCREEN_POP that arrives
  during input handling (m39/m40).
- Digest coalesce skips paints when bytes match — fine until something else
  wrote the panel (OTA banner, diag band) without updating Core’s digest
  (`forget_pushed_digest`).

**Lesson:** Ownership and “pixels on LCD” are different. Reclaiming ownership
without a successful push leaves a blank or stale panel.

### 3. OTA `updating_` latch (N-22 / N-33)

- While DFU/OTA is active, full face paints must not hold the SPI bus.
- A **time latch** after last transfer activity stops face↔banner flicker
  between chunks.
- `show_current()` respects `updating_`. Transfer-end restore must either
  clear the latch or bypass it — otherwise the banner path “restores” into a
  no-op.

**Lesson:** Progress UI and face restore are special; the normal paint gate
will silently refuse them.

### 4. Ambient profile ≠ display sleep (m24 / m44)

- Companion focus on local face → `SET_PROFILE Ambient` + Android `LOW_POWER`
  (radio ~500 ms). That is correct.
- `apply_profile(Ambient)` must **only** stretch the radio — **not** blank LCD
  (fixed m24 for HELLO).
- `power::enter(Ambient)` turns **backlight off + ST7789 SLPIN**.
- Core’s `wake_display` only calls `display_sleep(false)` when
  `Core::Power::Sleeping`. If power::Ambient blanked the panel while Core
  still thinks `Running`, swipes work forever and the face stays black.

**Lesson (m44):** Enter `power::Ambient` **only when Core is sleeping**. If
awake and still in Ambient power state, enter Active. Radio Ambient stays via
profile alone. `wake_seconds == 0` (never sleep) does **not** protect against
Ambient blanking.

### 5. InfiniTime parity for drivers

Five defects in one session were Slate inventing low-level behaviour:
battery ADC, touch read shape, touch config, touch IRQ, blocking vibration.
**Check InfiniTime first** for boot, WDT, flash map, radio bring-up, I2C/SPI
clients. Differ only above that (SDP, local UI, companion).

### 6. Shared buses

- Display + external flash share SPI — one CS at a time; long paints stall OTA
  flash writes (N-21/N-22).
- Touch / accel / HR share I2C — mutex + timeouts; see `docs/i2c-bus.md`.

---

## Case studies (what broke, what fixed it)

### A. OTA transfer reliability (p98 → p116 / m27 → m43)

| Symptom | Root cause | Fix |
|---|---|---|
| Stuck on “Sending BEGIN” | Phone waited for **both** ACK and CREDIT; NimBLE often drops the second of two back-to-back notifies | Accept either half; ACK-before-CREDIT on watch; retry BEGIN (p98/m27) |
| Mid-transfer stall, only CONTROL CREDIT, rising resync | Watch sent ACK then CREDIT; phone kept `creditBytes=0` after ACK alone and parked 5 s | Phone: ACK **refills** lock-step window; BEGIN on first half (p114). Watch: ACK-only window when possible (m42) |
| Same stall + CREDIT every ~200 ms | OTA paused phone heartbeats (`benchmarkPaused`) → watch HEARTBEAT drop → session CREDIT spam on CONTROL while OTA starved | Keep HB during OTA; Streaming + radio boost (p115). Watch pets HB while transferring; one-shot last_hb after drop (m43) |
| `acked` stuck; phone alternately sends two offsets forever | ACK-refill + trailing CREDIT opened a **two-chunk** window against one-slot inbox (N-19 again) | **Hard lock-step (p116):** `sendable=0` while `sent != acked`; ignore CREDIT in flight; ACK syncs both pointers and opens exactly one chunk |

**Standing rule for OTA phone logic:** one outstanding chunk until ACK of that
offset. Do not “optimise” credit windows without proving AppInbox depth.
**Locked by tests:** `OtaXferTest` methods named `N19 …`.

### B. Face blank after successful OTA (m39–m40, then m44)

Two different bugs looked identical to the operator (“face for a few seconds,
then black forever; swipes work”).

1. **Paint / latch / ownership** (m39–m40): inline paint in reclaim blocked
   drain; paint-before-input missed SCREEN_POP; OTA latch blocked
   `show_current`. Partially fixed in m40; then **intentionally discarded** in
   the m41 popup rollback — do not assume those helpers still exist.
2. **Ambient SLPIN while Core Running** (m44): Ready → Ambient profile →
   `app_loop` called `power::enter(Ambient)` whenever local face owned the
   screen. Fixed by gating Ambient power on `Core::sleeping()`.

**Standing rule:** After OTA/reboot blank with live input, check **both**
paint path **and** `power::current()` vs Core sleep — not only `updating_`.
**Locked by tests:** `ambient_display_action` + `test_ambient_power_policy`
(`include/ambient_power_policy.hpp`).

### C. Notification / calendar full-screen popups (m28–m40 → rolled back m41)

Full-screen ALERT/EVENT overlays fought:

- one-slot inbox + SPI cost inside drain,
- digest / `updating_` / `local_owns` silent no-ops (buzz without paint),
- diag band overwriting overlays,
- companion DISPLAY / SCREEN_POP races,
- trial IMAGE_OK constraints,
- deferred backlight leaving Running+unlit.

**Do not bring back** without a design that:

- never paints full-screen inside drain,
- never loses to remote DISPLAY while local overlay owns the panel,
- has a single post-drain (and if needed post-input) paint pass,
- is proven on hardware with popup on **and** off.

**Current baseline (m41+):** notifs = DOUBLE + wake + shade; phone **CALL** via
`enter_call` kept; variable heartbeat 2s/4s kept; no `EVENT_ALERT` /
`FLAG_POPUP` path from companion.

### D. BLE reconnect / HELLO (N-23, p84–p93)

| Issue | Lesson |
|---|---|
| Bonded Android restores CCCD without 0→1 edge → no HELLO_OFFER | Bounce TX CCCD to force SUBSCRIBE edge; don’t assume connect ⇒ session Ready |
| `connectGatt(autoConnect=false)` without recent scan hangs | Scan then connect; force-abort in-flight connect carefully |
| CDM `onDeviceDisappeared` during heavy OTA | Do not tear the FGS; presence ≠ GATT |
| Launcher deferred while session `Connected` | UI must wait for **Ready**, not GATT connected |

### E. Battery ADC (N-12)

Wrong mV formula + wrong SAADC config were “fixed” separately and still wrong.
**Config and formula are one unit** — change `sample_battery_adc` and
`battery::millivolts` together. Mirror InfiniTime.

---

## Anti-pattern checklist (stop and re-read)

Before merging / packaging DFU, ask:

- [ ] Does this paint or haptic run **inside** AppInbox drain?
- [ ] Can two OTA chunks or a DISPLAY+CONTROL be in flight against one slot?
- [ ] Does Ambient / LOW_POWER path call `power::enter(Ambient)` while the
      face should stay lit?
- [ ] Does `show_current` no-op because of `updating_`, `!local_owns`, sleep,
      or digest — while UI state says something else is on screen?
- [ ] Did I gate a rule at one call site instead of `show_current` / CREDIT /
      OTA sendable?
- [ ] Did I invent a driver behaviour without diffing InfiniTime?
- [ ] Did I bump `mN` + companion versionCode and package/install?
- [ ] Am I about to reintroduce full-screen notif/calendar popups?

---

## Version / ship discipline

| Piece | Rule |
|---|---|
| Firmware face stamp | `include/slate_version.hpp` → `0.1.0-mN`; MCUBoot via `package_dfu.py` → `0.1.N` |
| DFU zip | `cmake --build build/dfu --target slate_dfu` → `build/dfu/slate-dfu.zip`; copy dated name to Downloads when handing to operator |
| Companion | Bump `versionCode` **and** `versionName` (`0.8.2-pN`); install on Pixel same turn (see `.cursor/rules/companion-install.mdc`) |
| Docs | Update `issue-prompts-open.md` **current state** in the same turn; add durable lessons **here** |

Phone-only OTA fixes can ship against an older zip **once**; if the watch must
change behaviour (HB pet, ACK shape, Ambient), bump firmware.

---

## Quick pointers by symptom

| Operator sees | Look first |
|---|---|
| Face blank, swipes work, never-sleep | Ambient power vs Core sleep (m44); then ownership/paint |
| Face blank after launcher dismiss | Paint-after-input / SCREEN_POP timing |
| Buzz / haptic, face frozen | Paint gated (`updating_`, owns, digest); drain cost |
| OTA stuck BEGIN | Dual notify ACK+CREDIT; awaitBeginAck |
| OTA mid stall, CONTROL CREDIT flood | Heartbeat paused / drop spam; then lock-step window |
| OTA livelock two offsets | sendable while unacked (p116) |
| Launcher won’t open | Session Ready vs Connected; HELLO / CCCD bounce |
| Wrong battery % | ADC config + formula pair; InfiniTime |

---

## Related docs

| Doc | Role |
|---|---|
| [`agent-enforcement.md`](agent-enforcement.md) | How agents are forced to use these lessons |
| [`invariant-tests-plan.md`](invariant-tests-plan.md) | **Landed:** N-19 `OtaXferTest` + m44 `ambient_power_policy` host test |
| [`paint-in-drain-analysis-plan.md`](paint-in-drain-analysis-plan.md) | **Migrated m45** — drain local paint → `mark_paint_pending`; sim harness gated |
| [`paint-in-drain-allowlist.md`](paint-in-drain-allowlist.md) | DISPLAY `apply_list` + input-only `end_call_screen` |
| [`ios-port-plan.md`](ios-port-plan.md) | **Planned:** KMP `sdp-core` + iOS shell; **firmware frozen** (ANCS later) |
| [`issue-prompts-open.md`](issue-prompts-open.md) | Current open work + recent fix notes |
| [`capabilities.md`](capabilities.md) | What is claimed working |
| [`ble.md`](ble.md) | GATT, profiles, Ambient radio |
| [`power.md`](power.md) | Power states / µA budget |
| [`ota.md`](ota.md) / [`flash-sealed.md`](flash-sealed.md) | Sealed DFU / MCUBoot |
| [`infinitime-parity.md`](infinitime-parity.md) | Driver mirror checklist |
| [`i2c-bus.md`](i2c-bus.md) | Shared TWIM rules |
| [`subapp-rules.md`](subapp-rules.md) | JS sub-app budgets (normative) |
