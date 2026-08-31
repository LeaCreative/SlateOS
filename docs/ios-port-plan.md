# Plan: iOS companion port (shared codebase)

> Goal: ship an **iOS companion** with **one protocol brain** shared with
> Android, thin native shells for BLE / UI / OS bridges. **Firmware
> (SlateOS) is frozen** for this programme — no watch ANCS, AMS, HELLO
> flags, or other firmware work. Only the companion tree changes (plus
> Android refactors needed to share code).
>
> Written **30 August 2026**; scope locked **companion-only** the same day.
> Roadmap §12 called iOS a poor fit (ANCS/AMS + background BLE). Full
> iPhone notification parity via ANCS is **documented as future firmware
> work**, not part of this port.
>
> Related: [`notifications.md`](notifications.md), [`ble.md`](ble.md),
> [`script-runtime.md`](script-runtime.md), [`subapp-rules.md`](subapp-rules.md),
> companion `sdp-core` / `sdp-tests`.

---

## Scope lock (normative)

| In scope | Out of scope |
|---|---|
| Kotlin Multiplatform extract of `sdp-core` | **Any SlateOS / firmware change** |
| Android companion adapters for the shared API | Watch ANCS / AMS / peer GATT client |
| New iOS app (CoreBluetooth + SwiftUI) | New SDP opcodes or HELLO capability bits |
| Using **existing** phone→watch SYSTEM / DISPLAY / CONTROL / OTA | Claiming Android-class notification mirror on iOS |
| Bundled JS sub-apps on iOS | InfiniTime-parity ANCS on wrist |

If a feature needs firmware, **defer it** and note it under § Future
(firmware unfreeze). Do not “temporarily” patch the watch for the port.

---

## Principles (minimize dev + maintenance)

1. **One protocol brain.** Session, SDP framing, compositor, codecs, OTA
   lock-step, display-list builders live in **Kotlin Multiplatform
   `commonMain`**. Android and iOS must not fork wire behaviour.
2. **Thin radio shells.** Raw BLE stays visible. `BleTransport` is
   `expect`/`actual` (or Swift calling into shared Kotlin via SKIE).
3. **One JS contract.** Sub-apps stay downloaded JS
   ([`subapp-rules.md`](subapp-rules.md)). Engines differ (Android
   `javascriptengine` vs iOS JSC / WKWebView).
4. **Native UI is OK.** SwiftUI + Compose; revisit Compose Multiplatform
   only if UI duplication hurts.
5. **Notifications while firmware is frozen.** Android keeps NLS → SYSTEM.
   iOS has **no** full NLS. Companion may push SYSTEM only for sources the
   **iOS app is allowed to see** (e.g. EventKit reminders, CallKit / CX if
   viable, app-local alerts). **Do not** market “all iPhone notifications
   on the watch” until firmware ANCS exists.
6. **PC tests before TestFlight / wrist.** Move golden + OTA / session
   tests into `commonTest` early.

Rule of thumb: *one protocol brain, two radio shells, two bridge
implementations (Android rich / iOS limited), one JS contract. Firmware
unchanged.*

---

## Target module layout

```text
companion/
  sdp-core/                 # → KMP library
    src/commonMain/…        # protocol, session, compositor, codecs, OTA xfer
    src/androidMain/…       # Android actuals if needed
    src/iosMain/…           # thin actuals if needed
    src/commonTest/…        # golden, OtaXfer, session (from sdp-tests)
  sdp-tests/                # JVM leftovers or fold into commonTest
  shared-js/                # unchanged
  examples/                 # unchanged
  androidApp/               # today’s :app (Compose, FGS, CDM, NLS)
  iosApp/                   # new Xcode / SwiftUI shell
```

Keep the shared artifact name **`sdp-core`**.

---

## Share vs platform (inventory)

| Area | Share in `commonMain` | Android shell | iOS shell |
|---|---|---|---|
| SDP frame / parse / validate | Yes | — | — |
| Session + CREDIT + HELLO | Yes | — | — |
| Compositor + focus + push quota | Yes | FGS | CB + BG modes |
| Codecs, OTA xfer, settings sync | Yes | — | — |
| Golden DL / JS builder parity | Yes (`commonTest`) | — | — |
| GATT ATT / MTU / PHY / CCCD | Transport only | `android.bluetooth` | CoreBluetooth |
| Pairing / reconnect | Shared policy helpers | CDM + FGS + presence | Bond + CB restore |
| Notifications | `SystemNotifCodec` + bridge API | NLS → SYSTEM (full) | **Limited** SYSTEM sources only |
| Media | Models / bindings | MediaSession | Deferred or OS-allowed subset |
| Navigation | Shared models | OsmAnd AIDL | Deferred |
| Health | Snapshot types | Health Connect | HealthKit later (no FW change) |
| Script host | Binding API | javascriptengine | JSC / WKWebView |
| UI | Optional later | Compose | SwiftUI |
| OTA UX | Shared state machine | Existing services | iOS DFU / SDP OTA UI |

---

## `expect` / `actual` checklist

| Symbol / role | Purpose |
|---|---|
| `BleTransport` | connect, disconnect, write/notify, MTU, PHY hint |
| `Clock` / monotonic ms | session timeouts, OTA |
| `SecureStore` | phone id, prefs, bonded address |
| `LogSink` | in-app log parity |
| `ScriptEngine` | eval + host bindings |
| `NotifBridge` | Android: NLS→SYSTEM; iOS: EventKit/CallKit/local only |
| `ForegroundKeeper` | Android FGS; iOS `bluetooth-central` + state restoration |

Prefer **all wire decisions in Kotlin**; Swift for CoreBluetooth and UI.

---

## Notifications without firmware ANCS

### Reality

iOS apps cannot implement Android’s `NotificationListenerService`. True
“every banner on the wrist” needs **watch-side ANCS** (firmware). That is
**frozen out** of this programme.

### Companion-only iOS path (this programme)

Use the **existing** channel-4 SYSTEM codec the watch already understands:

| Source | iOS companion may UPSERT? | Notes |
|---|---|---|
| Generic Messages / Mail / etc. | **No** | No API; wait for firmware ANCS |
| EventKit calendar reminders | Yes (optional Phase 2 companion) | Analogous to Android calendar path |
| Incoming call metadata | Best-effort (CallKit / CX) | Display-only CALL via existing ops |
| Notifications **posted by Slate itself** | Yes | Debug / OTA / link status |
| Android NLS | N/A | Unchanged on Android |

`NotifBridge` on iOS is a **narrow implementer**, not a stub that pretends
to be NLS. UI must say notifications are limited vs Android.

### Future (firmware unfreeze) — ANCS appendix

When firmware may change again: InfiniTime-style ANCS client on the watch
(GATT client toward iPhone), map into the same `notif_store`, companion
skips generic SYSTEM stubs when ANCS is live. AMS after that. Full design
notes that were drafted for firmware work belong in a future revision of
this doc or `notifications.md` — **do not implement now**.

---

## Phased delivery (companion only)

### Phase 0 — Extract KMP (Android still only)

| Deliverable | Done when |
|---|---|
| `sdp-core` as `commonMain` + Android consumer | `:app` builds; existing tests green |
| Move golden + OTA lock-step + session tests to `commonTest` | CI green without device |
| `BleTransport` interface; Android actual wraps today’s GATT | **No wrist behaviour change** |

**Exit:** structure ready for iOS; Android product unchanged.

### Phase 1 — iOS MVP

| Deliverable | Done when |
|---|---|
| Xcode `iosApp`: pair, connect, MTU, session Ready | Operator opens launcher |
| Push DISPLAY / receive INPUT | Test list or clock on wrist |
| Settings sync + TIME_SYNC | Face time correct |
| SDP OTA (or documented Nordic DFU from iOS) | Installable build path |
| Script host: **bundled** sub-apps | One demo works |
| Background: `bluetooth-central`, state restoration | Survive brief background |
| Honest UI: notif limitations | Copy does not claim NLS parity |

**Out of scope:** OsmAnd, HealthKit, full repo, CMP, firmware, ANCS.

### Phase 2 — iOS companion bridges (still no firmware)

- EventKit → SYSTEM (calendar), if product wants it.
- CallKit / telephony best-effort → CALL_ALERT / CALL_END.
- Official repo client; TestFlight versioning discipline.
- Optional HealthKit → existing vitals messages **only if** wire format
  already supported (no new firmware fields).

### Phase 3 — Maintenance

- SDP / compositor changes land in `commonMain` + tests only.
- Platform PRs = transport + OS policy + limited bridges.
- Soften roadmap “iOS poor fit” for **companion** once Phase 1 ships;
  keep “full iPhone notifs need ANCS firmware” explicit.

---

## Android companion work (allowed)

Refactor only as needed to share code — not feature churn:

1. Move pure Kotlin from `sdp-core` into `commonMain`.
2. Introduce `BleTransport` / `NotifBridge` seams; Android implementations
   call existing GATT / NLS code.
3. Keep NLS, CDM, FGS, OsmAnd behaviour **byte- and UX-compatible** unless
   a bugfix is required for the seam.
4. Bump `versionCode` / install on Pixel when Android APK changes
   (existing companion-install rule).

Do not rewrite Compose UI “for KMP purity.”

---

## iOS v1 checklist

**In:**

- [ ] Associate / remember watch
- [ ] Restored BLE session
- [ ] Compositor focus for bundled apps
- [ ] OTA / DFU path documented and tested
- [ ] Sub-app JS host (bundled)
- [ ] Watch settings UI (subset)
- [ ] In-app log / link metrics
- [ ] Clear “limited notifications” messaging

**Not in this programme:**

- [ ] Firmware ANCS / AMS
- [ ] Full App Store claim of notification mirror
- [ ] Feature parity with every Android adapter

---

## Risks and mitigations

| Risk | Mitigation |
|---|---|
| Expecting Android notif parity on iOS | Product copy + Phase 2 limited sources only |
| iOS kills background BLE | State restoration; honest reconnect UX |
| KMP / SKIE friction | Phase 0 first; narrow Swift boundary |
| Accidental firmware edits | Scope lock; PR review rejects watch changes |
| Android regression from extract | Existing `:sdp-tests` + invariant suite; Pixel install |
| Scope creep (nav / health / ANCS) | Phase gates |

---

## Test strategy

| Layer | What |
|---|---|
| `commonTest` | Golden DL, OTA N-19, session, codecs |
| Android device | NLS + link regression after seams |
| iOS device | Session + OTA + bundled JS; limited SYSTEM if Phase 2 |
| Invariant / Gradle | Extend companion CI when tests move |

No firmware host ANCS tests in this programme.

---

## Doc follow-ups

| Doc | When |
|---|---|
| [`notifications.md`](notifications.md) | iOS companion-limited path (done in parallel with this lock) |
| [`capabilities.md`](capabilities.md) | iOS companion row when MVP ships |
| [`issue-prompts-open.md`](issue-prompts-open.md) | Companion-only phases |
| Roadmap §12 | Companion iOS possible; ANCS still firmware-gated |

---

## Suggested first PR (Phase 0)

1. Enable KMP on `sdp-core` (`commonMain` for pure Kotlin).
2. Keep `:app` on Android actuals; no iOS target required yet.
3. Relocate a subset of `sdp-tests` to `commonTest`.
4. Introduce `BleTransport` behind a thin adapter — identical on device.

Do **not** start Xcode until Phase 0 is green. Do **not** open firmware PRs.

---

## Acceptance (this programme)

- [ ] Android companion behaviour unchanged after Phase 0 (modulo intentional seam)
- [ ] iOS MVP drives DISPLAY / INPUT / OTA / bundled JS on **frozen** firmware
- [ ] Shared tests catch SDP/OTA regressions for both apps
- [ ] Operator understands: **Android = NLS; iPhone = limited companion SYSTEM until firmware ANCS**
- [ ] No SlateOS commits required to ship the iOS companion MVP

---

## Open decisions (companion)

1. **SKIE vs Swift CB + Kotlin protocol only** for the first iOS link milestone.
2. **Script engine:** default **JavaScriptCore** unless sandbox forces WKWebView.
3. **Phase 2:** EventKit / CallKit worth it before TestFlight, or MVP with zero notifs?
4. **Nordic DFU vs SDP OTA** as the supported iOS update path on frozen FW
   (both already exist on watch — pick UX, don’t change firmware).
