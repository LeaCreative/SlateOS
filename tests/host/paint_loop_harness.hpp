#pragma once

#include "ble_app_inbox.hpp"
#include "local_core.hpp"
#include "notif_store.hpp"
#include "paint_drain_guard.hpp"
#include "persist.hpp"
#include "sdp_frame.hpp"
#include "sdp_opcodes.hpp"
#include "wall_clock.hpp"

#include <cstdint>
#include <cstring>
#include <deque>
#include <vector>

// Host-only model of one app_loop iteration for paint-in-drain work:
//   drain* → flush_paint → input → flush_paint
//
// Mirrors main.cpp post-drain flush (`take_paint_pending && g_local_owns_screen`)
// and the *intended* post-input second flush from docs/paint-in-drain-analysis-plan.md
// (main may still lack the second flush — harness tests that gap).
//
// Agents: run test_paint_drain_storm before DFU that touches paint / SYSTEM /
// ownership. See docs/paint-in-drain-analysis-plan.md § Battery, timing, sim.

namespace slate {
namespace paint_loop {

/**
 * Flip to true in the same PR that finishes drain-path migration (stubs +
 * CALL + settings → mark_paint_pending, owns sync). Until then, storm tests
 * assert current debt (paints inside drain).
 */
inline constexpr bool kPaintDrainMigrationComplete = true;

struct Counters {
  int push_total = 0;
  int push_in_drain = 0;
  int push_in_flush = 0;
  int haptic = 0;
  int panel_wakes = 0;
  int backlight = -1;
};

class Harness {
public:
  Harness() {
    std::memset(slot_len_, 0, sizeof(slot_len_));
    persist::Hooks ph{&Harness::host_read, &Harness::host_write, this};
    persist::init(ph);
    clock::Hooks ch{&Harness::host_ticks, this};
    clock::init(ch);
    clock::apply_cts_sync(1'700'000'000u);

    core::Hooks hk;
    hk.push_list = &Harness::on_push;
    hk.haptic = &Harness::on_haptic;
    hk.backlight = &Harness::on_backlight;
    hk.display_sleep = &Harness::on_display_sleep;
    hk.on_local_owns_changed = &Harness::on_owns;
    hk.ctx = this;
    core_.init(hk, nullptr);
    core_.tick(1'000u);  // activity stamp
    paint_drain::reset_counts();
    counters_ = {};
  }

  core::Core& core() { return core_; }
  const Counters& counters() const { return counters_; }
  bool main_owns() const { return main_owns_; }
  void set_main_owns(bool owns) { main_owns_ = owns; }

  void reset_counters() {
    counters_ = {};
    paint_drain::reset_counts();
  }

  /** Encode SYSTEM UPSERT (matches SystemNotifCodec / test_local_core). */
  static std::vector<std::uint8_t> make_upsert(const char* key, bool silent,
                                               const char* title = "T",
                                               std::uint32_t when = 1u) {
    const std::uint8_t klen =
        static_cast<std::uint8_t>(std::strlen(key));
    const std::uint8_t tlen =
        static_cast<std::uint8_t>(std::strlen(title));
    std::vector<std::uint8_t> msg;
    msg.push_back(notif::kOpUpsert);
    msg.push_back(klen);
    msg.insert(msg.end(), key, key + klen);
    std::uint8_t flags = notif::kFlagClearable;
    if (silent) {
      flags = static_cast<std::uint8_t>(flags | notif::kFlagSilent);
    }
    msg.push_back(flags);
    msg.push_back(1u);  // category
    msg.push_back('X');
    msg.push_back(tlen);
    msg.insert(msg.end(), title, title + tlen);
    msg.push_back(2u);
    msg.push_back('Y');
    msg.push_back('o');
    msg.push_back(static_cast<std::uint8_t>(when));
    msg.push_back(static_cast<std::uint8_t>(when >> 8));
    msg.push_back(static_cast<std::uint8_t>(when >> 16));
    msg.push_back(static_cast<std::uint8_t>(when >> 24));
    return msg;
  }

  static std::vector<std::uint8_t> make_call_alert(const char* caller) {
    const std::uint8_t n =
        static_cast<std::uint8_t>(std::strlen(caller));
    std::vector<std::uint8_t> msg;
    msg.push_back(notif::kOpCallAlert);
    msg.push_back(n);
    msg.insert(msg.end(), caller, caller + n);
    return msg;
  }

  static std::vector<std::uint8_t> make_call_end() {
    return std::vector<std::uint8_t>{notif::kOpCallEnd};
  }

  void enqueue(std::uint8_t channel, std::vector<std::uint8_t> payload) {
    queue_.push_back(Queued{channel, std::move(payload)});
  }

  void enqueue_system(std::vector<std::uint8_t> payload) {
    enqueue(sdp::frame::kChanSystem, std::move(payload));
  }

  /**
   * One app_loop-shaped iteration.
   * @param input_phase optional: runs after post-drain flush (may mark pending).
   */
  template <typename InputFn>
  void run_iteration(InputFn&& input_phase) {
    // One-slot inbox: push → drain → next (CREDIT withheld until apply).
    while (!queue_.empty()) {
      Queued& q = queue_.front();
      if (!inbox_.try_push(q.channel, q.bytes.data(), q.bytes.size())) {
        // Busy: should not happen if we drain each push.
        break;
      }
      inbox_.drain_one([this](std::uint8_t ch, const std::uint8_t* msg,
                              std::size_t len) { dispatch(ch, msg, len); });
      queue_.pop_front();
    }
    flush_paint();
    input_phase();
    flush_paint();
  }

  void run_iteration() {
    run_iteration([] {});
  }

  void flush_paint() {
    if (core_.take_paint_pending() && main_owns_) {
      core_.show_current();
    }
  }

  /** Simulate phone DISPLAY apply_list reclaiming the panel. */
  void simulate_remote_display() {
    main_owns_ = false;
    core_.set_local_owns_screen(false);
  }

private:
  struct Queued {
    std::uint8_t channel = 0u;
    std::vector<std::uint8_t> bytes;
  };

  void dispatch(std::uint8_t ch, const std::uint8_t* msg, std::size_t len) {
    if (ch == sdp::frame::kChanSystem) {
      core_.on_system_message(msg, len);
    } else if (ch == sdp::frame::kChanControl && len >= 5u &&
               msg[0] == sdp::control_op::TIME_SYNC) {
      const std::uint32_t epoch = static_cast<std::uint32_t>(msg[1]) |
                                  (static_cast<std::uint32_t>(msg[2]) << 8) |
                                  (static_cast<std::uint32_t>(msg[3]) << 16) |
                                  (static_cast<std::uint32_t>(msg[4]) << 24);
      core_.apply_cts_time(epoch);
    } else if (ch == sdp::frame::kChanDisplay) {
      simulate_remote_display();
    }
  }

  static std::size_t host_read(persist::Slot slot, void* dst, std::size_t cap,
                               void* ctx) {
    auto* self = static_cast<Harness*>(ctx);
    const auto i = static_cast<std::uint8_t>(slot);
    if (i >= 3u || self->slot_len_[i] == 0u) {
      return 0u;
    }
    const std::size_t n =
        self->slot_len_[i] < cap ? self->slot_len_[i] : cap;
    std::memcpy(dst, self->slots_[i], n);
    return n;
  }

  static bool host_write(persist::Slot slot, const void* src, std::size_t len,
                         void* ctx) {
    auto* self = static_cast<Harness*>(ctx);
    const auto i = static_cast<std::uint8_t>(slot);
    if (i >= 3u || len > sizeof(self->slots_[0])) {
      return false;
    }
    std::memcpy(self->slots_[i], src, len);
    self->slot_len_[i] = len;
    return true;
  }

  static std::uint64_t host_ticks(void*) { return 0u; }

  static void on_push(const std::uint8_t*, std::size_t, void* ctx) {
    auto* self = static_cast<Harness*>(ctx);
    ++self->counters_.push_total;
    if (paint_drain::in_drain()) {
      ++self->counters_.push_in_drain;
    } else {
      ++self->counters_.push_in_flush;
    }
  }

  static void on_haptic(std::uint8_t, void* ctx) {
    ++static_cast<Harness*>(ctx)->counters_.haptic;
  }

  static void on_backlight(std::uint8_t pct, void* ctx) {
    static_cast<Harness*>(ctx)->counters_.backlight =
        static_cast<int>(pct);
  }

  static void on_display_sleep(bool sleep, void* ctx) {
    if (!sleep) {
      ++static_cast<Harness*>(ctx)->counters_.panel_wakes;
    }
  }

  static void on_owns(bool owns, void* ctx) {
    static_cast<Harness*>(ctx)->main_owns_ = owns;
  }

  core::Core core_;
  ble::AppInbox inbox_;
  bool main_owns_ = true;
  Counters counters_{};
  std::deque<Queued> queue_;
  alignas(4) std::uint8_t slots_[3][1024]{};
  std::size_t slot_len_[3]{};
};

}  // namespace paint_loop
}  // namespace slate
