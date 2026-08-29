# Invariant tests plan (encode gates so cleanups fail CI)

> Goal: the two regressions we keep paying for must fail **on the PC**, not on
> the wrist. Tracking: open work in `issue-prompts-open.md`.
>
> Written **27 August 2026**. **Implemented** same day.

---

## Invariant 1 — OTA hard lock-step (N-19 / p116) — DONE

**Statement:** While `sentOffset != acknowledgedOffset`, `sendable == 0`, and
CREDIT must not open a second in-flight chunk.

**Tests:** `companion/sdp-tests/.../OtaXferTest.kt` — names starting with `N19`:

- `N19 sendable is zero whenever sent differs from acked` (includes illegal dual-send)
- `N19 sequence CREDIT ignored then ACK opens exactly one window`
- `N19 ACK with zero credit refills lock-step window`
- `N19 ignores CREDIT while a chunk is in flight`
- `N19 stale ACK rewinds overshoot then allows one lock-step chunk`

```powershell
# Preferred — both invariants
powershell -File scripts/run_invariant_tests.ps1

# Or individually:
cd companion
.\gradlew.bat :sdp-tests:test --tests "slate.ota.OtaXferTest"
# …
ctest --test-dir build/host-tests -R ambient_power_policy --output-on-failure
```

**Skipped:** throw in `onChunkSent` on overshoot — Yield / resync paths
legitimately record overshoot then rewind on ACK.

---

## Invariant 2 — `power::Ambient` only while Core sleeping (m44) — DONE

**Statement:** Entering Ambient *display* sleep is illegal while Core is awake;
awake + currently Ambient → EnterActive.

**Code:** `include/ambient_power_policy.hpp` (`ambient_display_action`);
`src/main.cpp` app_loop uses it.

**Test:** `tests/host/test_ambient_power_policy.cpp`

```powershell
cmake -S tests/host -B build/host-tests
cmake --build build/host-tests --target test_ambient_power_policy
ctest --test-dir build/host-tests -R ambient_power_policy --output-on-failure
```

---

## Acceptance

- [x] Invariant 1: `N19` Kotlin tests; listed in lessons-learned / agent-enforcement
- [x] Invariant 2: policy helper + host test; wired in main
- [x] `docs/agent-enforcement.md` points at the test commands
- [x] Open work row closed when both land

## Related follow-ups

- Paint-in-drain analysis:
  [`paint-in-drain-analysis-plan.md`](paint-in-drain-analysis-plan.md)
