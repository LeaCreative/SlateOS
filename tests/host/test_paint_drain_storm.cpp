#include "paint_loop_harness.hpp"

#include "local_state.hpp"
#include "paint_drain_guard.hpp"
#include "sdp_opcodes.hpp"

#include <cstdio>
#include <string>

namespace {

int g_failures = 0;

using slate::paint_loop::Harness;
using slate::paint_loop::kPaintDrainMigrationComplete;

void expect_true(const char* name, bool ok) {
  if (!ok) {
    std::printf("FAIL %s\n", name);
    ++g_failures;
  } else {
    std::printf("PASS %s\n", name);
  }
}

void expect_eq(const char* name, int got, int want) {
  if (got != want) {
    std::printf("FAIL %s: got %d want %d\n", name, got, want);
    ++g_failures;
  } else {
    std::printf("PASS %s\n", name);
  }
}

/** Battery/SPI proxy: each push_list stands in for ~200 ms SPI face paint. */
void test_upsert_storm_coalesce() {
  Harness h;
  h.core().local_state().screen = slate::local::Screen::Face;
  h.core().set_local_owns_screen(true);
  h.set_main_owns(true);
  h.reset_counters();

  constexpr int kN = 8;
  for (int i = 0; i < kN; ++i) {
    const std::string key = "pkg|" + std::to_string(i);
    // Distinct titles so digest coalesce cannot hide N paints as one.
    const std::string title = "T" + std::to_string(i);
    h.enqueue_system(
        Harness::make_upsert(key.c_str(), /*silent=*/true, title.c_str(),
                             static_cast<std::uint32_t>(i + 1)));
  }
  h.run_iteration();

  if (kPaintDrainMigrationComplete) {
    expect_eq("migrated: zero paints in drain", h.counters().push_in_drain, 0);
    expect_eq("migrated: one coalesced flush paint", h.counters().push_in_flush,
              1);
    expect_eq("migrated: paint_drain counter 0",
              static_cast<int>(slate::paint_drain::local_paint_count()), 0);
  } else {
    // Debt until M2: each StubUpdate on Face enters show_current in drain.
    // Digest coalesce may skip some SPI pushes when the Face list bytes match;
    // the Layer B counter still counts every show_current entry.
    expect_true("debt: show_current entered in drain (>= N)",
                slate::paint_drain::local_paint_count() >=
                    static_cast<std::uint32_t>(kN));
    expect_true("debt: at least one SPI push in drain",
                h.counters().push_in_drain >= 1);
    expect_eq("debt: no flush paints (already drawn in drain)",
              h.counters().push_in_flush, 0);
    std::printf("  info storm push_in_drain=%d paint_drain_count=%u\n",
                h.counters().push_in_drain,
                static_cast<unsigned>(slate::paint_drain::local_paint_count()));
  }
  expect_true("stubs retained", h.core().notifs().count >= 1u);
}

void test_call_alert_paints_and_haptic() {
  Harness h;
  h.core().local_state().screen = slate::local::Screen::Face;
  h.core().set_local_owns_screen(true);
  h.set_main_owns(true);
  h.reset_counters();

  h.enqueue_system(Harness::make_call_alert("Alice"));
  h.run_iteration();

  expect_true("screen is Call",
              h.core().local_state().screen == slate::local::Screen::Call);
  expect_true("haptic fired", h.counters().haptic >= 1);
  expect_true("at least one push (CALL chrome)", h.counters().push_total >= 1);
  expect_true("panel wake path", h.counters().panel_wakes >= 1 ||
                                     h.counters().backlight > 0);

  if (kPaintDrainMigrationComplete) {
    expect_eq("migrated CALL: no in-drain push", h.counters().push_in_drain, 0);
    expect_true("migrated CALL: flush painted", h.counters().push_in_flush >= 1);
  } else {
    expect_true("debt CALL: painted in drain", h.counters().push_in_drain >= 1);
  }
}

/**
 * Owns-flag skew: enter_call sets Core owns; main g_local_owns stays false
 * after a remote DISPLAY. Inline show_current still paints today; deferred
 * flush alone would miss — M1 must sync both flags.
 */
void test_owns_skew_call_over_remote() {
  Harness h;
  h.core().tick(2'000u);
  h.simulate_remote_display();
  expect_true("remote: main owns false", !h.main_owns());
  expect_true("remote: core owns false", !h.core().local_owns_screen());

  h.reset_counters();
  h.enqueue_system(Harness::make_call_alert("Bob"));
  h.run_iteration();

  expect_true("CALL screen",
              h.core().local_state().screen == slate::local::Screen::Call);
  expect_true("Core reclaimed owns", h.core().local_owns_screen());
  // Document skew until M1: main.cpp-style flag not updated by enter_call.
  if (!kPaintDrainMigrationComplete) {
    expect_true("debt: main_owns still false after CALL (skew)", !h.main_owns());
    expect_true("debt: inline paint still reached LCD",
                h.counters().push_total >= 1);
  } else {
    expect_true("M1: main_owns synced on CALL", h.main_owns());
    expect_true("M1: CALL painted", h.counters().push_total >= 1);
  }

  // Prove deferred-only flush fails when main_owns stays false.
  h.reset_counters();
  h.core().mark_paint_pending();
  h.flush_paint();
  if (!h.main_owns()) {
    expect_eq("flush skipped while main_owns false", h.counters().push_total,
              0);
  }
}

/** Post-input second flush: pending set during input must still paint. */
void test_second_flush_after_input() {
  Harness h;
  h.core().set_local_owns_screen(true);
  h.set_main_owns(true);
  // Prime digest so a later show_current is meaningful after forget.
  h.core().show_current();
  h.reset_counters();

  h.run_iteration([&] {
    h.core().local_state().screen = slate::local::Screen::Notifs;
    h.core().mark_paint_pending();
  });

  expect_true("post-input flush painted Notifs",
              h.counters().push_in_flush >= 1);
  expect_eq("nothing in drain this iteration", h.counters().push_in_drain, 0);
}

/**
 * Sleeping → CallAlert: wake then CALL chrome (wrong-screen / missed wake).
 */
void test_call_alert_from_sleep() {
  Harness h;
  h.core().local_state().settings.wake_seconds = 5u;
  const std::uint32_t timeout = h.core().sleep_timeout_ms();
  h.core().tick(1'000u);
  h.core().tick(1'000u + timeout);
  expect_true("asleep before CALL", h.core().sleeping());

  h.reset_counters();
  h.enqueue_system(Harness::make_call_alert("Eve"));
  h.run_iteration();

  expect_true("awake after CALL", !h.core().sleeping());
  expect_true("screen Call",
              h.core().local_state().screen == slate::local::Screen::Call);
  expect_true("CALL painted after sleep", h.counters().push_total >= 1);
}

/** TIME_SYNC only marks pending — must not full-paint inside drain. */
void test_time_sync_defers_paint() {
  Harness h;
  h.core().show_current();  // establish digest
  h.reset_counters();

  std::vector<std::uint8_t> msg = {
      sdp::control_op::TIME_SYNC, 0x01, 0x02, 0x03, 0x04};
  h.enqueue(sdp::frame::kChanControl, std::move(msg));
  // Need apply_cts_time path — harness dispatches TIME_SYNC.
  // Fix opcode include — verify control_op::TIME_SYNC value.
  h.run_iteration();

  expect_eq("TIME_SYNC: no paint in drain", h.counters().push_in_drain, 0);
  // May or may not flush if digest unchanged after time apply — pending was set.
  // show_current may no-op on digest match; that is OK. Pending must be consumed
  // or still set only if flush skipped owns — we own.
  expect_true("TIME_SYNC did not inflate drain paints",
              h.counters().push_in_drain == 0);
}

}  // namespace

int main() {
  test_upsert_storm_coalesce();
  test_call_alert_paints_and_haptic();
  test_owns_skew_call_over_remote();
  test_second_flush_after_input();
  test_call_alert_from_sleep();
  test_time_sync_defers_paint();

  if (g_failures != 0) {
    std::printf("%d failure(s) in paint_drain_storm\n", g_failures);
    return 1;
  }
  std::printf("all paint_drain_storm tests passed "
              "(kPaintDrainMigrationComplete=%s)\n",
              kPaintDrainMigrationComplete ? "true" : "false");
  return 0;
}
