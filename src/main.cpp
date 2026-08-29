#include "alarm_sched.hpp"
#include "asset_xfer.hpp"
#include "backlight.hpp"
#include "battery.hpp"
#include "battery_hw.hpp"
#include "ble_conn.hpp"
#include "ble_gatt.hpp"
#include "ble_link.hpp"
#include "ble_mbuf_stats.hpp"
#include "bma42x.hpp"
#include "board.hpp"
#include "boot_diag.hpp"
#include "boot_util.hpp"
#include "button.hpp"
#include "cst816s.hpp"
#include "input_event.hpp"
#include "input_router.hpp"
#include "lfs_fs.hpp"
#include "local_core.hpp"
#include "motor.hpp"
#include "nrf52832_regs.hpp"
#include "ota_slot.hpp"
#include "ota_xfer.hpp"
#include "persist.hpp"
#include "persist_nvmc.hpp"
#include "power.hpp"
#include "ambient_power_policy.hpp"
#include "renderer.hpp"
#include "rtc_hw.hpp"
#include "rtt.hpp"
#include "sdp_diag.hpp"
#include "sdp_interpreter.hpp"
#include "sdp_opcodes.hpp"
#include "session.hpp"
#include "settings_sync.hpp"
#include "spi_bus.hpp"
#include "st7789.hpp"
#include "slate_uuids.hpp"
#include "twi.hpp"
#include "mono_time.hpp"
#include "wall_clock.hpp"
#include "wdt.hpp"
#include "xt25.hpp"
#include "hrs3300.hpp"
#include "hr_controller.hpp"
#include "hr_session.hpp"
#include "hr_task.hpp"
#include "freertos_smoke.hpp"
#include "nrf52832_regs.hpp"

#include <cstdint>

#if defined(SLATE_HAS_NIMBLE) && (SLATE_HAS_NIMBLE == 1)
#include "FreeRTOS.h"
#include "task.h"
#endif

static Renderer g_renderer;
static sdp::Interpreter g_interp;
static ble::Link g_link;
static ble::GattServer g_gatt;
static sdp::diag::Bench g_diag;
static slate::session::Manager g_session;
static slate::InputRouter g_input;
static slate::bma::Driver g_bma;
static slate::hrs::Driver g_hrs;
static slate::hr::Controller g_hr_ctrl;
static slate::hr::Task g_hr_task{g_hrs, g_hr_ctrl};
static slate::hr::Session g_hr_session{};
static slate::core::Core g_core;
static slate::asset::Receiver g_asset;
static slate::ota::Receiver g_ota;
static bool g_local_owns_screen = true;

static constexpr char kStagingPath[] = "/assets/.staging";

static bool asset_write_staging(std::uint32_t offset, const std::uint8_t* data,
                                std::size_t len, void*) {
  return slate::fs::write_file_at(kStagingPath, offset, data, len);
}

static bool asset_commit_staging(const char* name, std::uint32_t total,
                                 std::uint32_t hash, void*) {
  // Read staging, verify FNV of bytes[12..), write to /assets/<name>.
  if (name == nullptr || total < 20u) {
    return false;
  }
  // Stream hash without holding whole file in RAM.
  std::uint32_t h = 2166136261u;
  std::uint8_t buf[256];
  std::uint32_t off = 12u;
  while (off < total) {
    const std::size_t n =
        (total - off > sizeof(buf)) ? sizeof(buf) : (total - off);
    if (slate::fs::read_file(kStagingPath, off, buf, n) != n) {
      return false;
    }
    for (std::size_t i = 0u; i < n; ++i) {
      h ^= buf[i];
      h *= 16777619u;
    }
    off += static_cast<std::uint32_t>(n);
  }
  if (h != hash) {
    return false;
  }
  // Copy staging → final path in chunks.
  char path[48] = "/assets/";
  std::size_t plen = 8u;
  for (std::size_t i = 0u; name[i] != '\0' && plen + 1u < sizeof(path); ++i) {
    path[plen++] = name[i];
  }
  path[plen] = '\0';
  (void)slate::fs::remove_file(path);
  off = 0u;
  while (off < total) {
    const std::size_t n =
        (total - off > sizeof(buf)) ? sizeof(buf) : (total - off);
    if (slate::fs::read_file(kStagingPath, off, buf, n) != n) {
      return false;
    }
    if (!slate::fs::write_file_at(path, off, buf, n)) {
      return false;
    }
    off += static_cast<std::uint32_t>(n);
  }
  (void)slate::fs::remove_file(kStagingPath);
  return true;
}

static bool asset_abort_staging(void*) {
  return slate::fs::remove_file(kStagingPath);
}

static bool asset_send(const std::uint8_t* msg, std::size_t len, void* ctx) {
  return static_cast<ble::Link*>(ctx)->send_message(sdp::frame::kChanAsset, msg,
                                                    len);
}

static bool ota_erase(void*) { return slate::ota_slot::erase_all(); }
static bool ota_write(std::uint32_t off, const std::uint8_t* d, std::size_t n,
                      void*) {
  return slate::ota_slot::write(off, d, n);
}
static std::uint8_t ota_batt(void*) { return slate::battery::percent(); }
static bool ota_chg(void*) { return slate::battery::charging(); }
static bool ota_commit(std::uint32_t, const std::uint8_t*, void*) {
  // Mark pending for InfiniTime MCUBoot, then reboot to swap.
  if (!slate::ota_slot::write_infinitime_pending_magic()) {
    return false;
  }
  slate::ota_slot::request_reboot();
  return true;
}
static bool ota_send(const std::uint8_t* msg, std::size_t len, void* ctx) {
  return static_cast<ble::Link*>(ctx)->send_message(sdp::frame::kChanOta, msg,
                                                    len);
}

static std::uint32_t now_ms();

// Link state published by the NimBLE host task, applied by the app task
// (N-14). These hooks run in the GAP event path on the host task, and the
// work behind them — session transitions, HELLO_OFFER, and a full face
// repaint — must not run there: the repaint takes ~1.2 s, which both blocks
// all ATT traffic and drives the interpreter/renderer concurrently with the
// app task, tearing the screen. Same rule as N-1's message path: the host
// task publishes, the app task acts. Flapping collapses to the latest state.
static volatile std::uint8_t g_link_state = 0u;
static volatile std::uint32_t g_link_seq = 0u;
#if defined(SLATE_HAS_NIMBLE) && (SLATE_HAS_NIMBLE == 1)
static void wake_app_task();
#else
static void wake_app_task() {}
#endif

static void on_ble_session_up(void*) {
  g_link_state = 1u;
  ++g_link_seq;
  wake_app_task();
}

static void on_ble_session_down(void*) {
  g_link_state = 0u;
  ++g_link_seq;
  wake_app_task();
}

static std::uint32_t now_ms() { return slate::time::mono_ms(); }

static bool link_send(std::uint8_t channel, const std::uint8_t* msg,
                      std::size_t len, void* ctx) {
  auto* link = static_cast<ble::Link*>(ctx);
  return link->send_message(channel, msg, len);
}

static slate::session::ApplyListResult apply_list(const std::uint8_t* data,
                                                  std::size_t len, void*) {
  const sdp::PushStats s = g_interp.push_list(data, len);
  if (s.status != sdp::Status::Ok) {
    ++g_core.local_state().diag_dl_rej;
    rtt::log(rtt::Level::Error, "display list rejected");
    return slate::session::ApplyListResult::Reject;
  }
  ++g_core.local_state().diag_dl_ok;
  g_local_owns_screen = false;
  g_core.set_local_owns_screen(false);
  g_input.set_hits(g_interp.hit_rects(), g_interp.hit_count());
  return slate::session::ApplyListResult::Ok;
}

static void show_watch_face(bool stale, void*) {
  g_core.set_remote_stale(stale);
  // Staleness must not discard a screen the phone owns (N-30). The session's
  // own stale branch says "keep remote pixels ... overlay via flag", but this
  // hook took the screen back and repainted the face, so a pushed screen was
  // destroyed the moment the heartbeat window lapsed — about a second after it
  // appeared. Mark it stale and leave the pixels alone; the button-back path
  // (N-27) is still the way out.
  if (stale && !g_local_owns_screen) {
    return;
  }
  if (!g_local_owns_screen) {
    ++g_core.local_state().diag_face_restores;
    g_core.local_state().diag_face_last_src = stale ? 2u : 1u;
    rtt::log(rtt::Level::Info, "face restored from remote screen");
  }
  g_local_owns_screen = true;
  g_core.set_local_owns_screen(true);
  g_core.local_state().screen = slate::local::Screen::Face;
  // Deferred (N-15): session link-up calls this and then Core::on_link_up,
  // which used to be two full repaints back to back inside the connect path.
  // app_loop coalesces them into one.
  g_core.mark_paint_pending();
}

static void apply_profile(const slate::profile::Desc& desc, void*) {
  slate::power::apply_profile(desc);
  rtt::write("profile ");
  rtt::write(desc.name);
  rtt::write_line("");
}

static bool request_interval(std::uint16_t units, void*) {
  return ble::request_conn_interval(units);
}

static void session_log(const char* msg, void*) {
  rtt::log(rtt::Level::Info, msg);
}

static bool diag_reply(const std::uint8_t* msg, std::size_t len, void* ctx) {
  return static_cast<ble::Link*>(ctx)->reply_diag(msg, len);
}

static sdp::diag::RenderReport diag_render(const std::uint8_t* dl,
                                           std::size_t len, void* ctx) {
  auto* interp = static_cast<sdp::Interpreter*>(ctx);
  sdp::diag::RenderReport out{};
  if (interp == nullptr) {
    out.status = 1u;
    return out;
  }
  const sdp::PushStats s = interp->push_list(dl, len);
  out.parse_us = s.parse_us;
  out.render_us = s.render_us;
  out.ops = s.ops;
  out.status = static_cast<std::uint8_t>(s.status);
  return out;
}

static sdp::diag::MbufReport diag_mbuf(void*) {
  return ble::mbuf_stats().report();
}

static bool send_input_msg(const std::uint8_t* msg, std::size_t len, void* ctx) {
  return static_cast<ble::Link*>(ctx)->send_message(sdp::frame::kChanInput, msg,
                                                    len);
}

// Non-blocking: slate::motor arms a FreeRTOS one-shot and returns (InfiniTime
// MotorController). This used to busy-wait on the app task — 90 ms for a
// DOUBLE — while that same task drains the SDP inbox.
static void do_haptic(std::uint8_t pattern, void*) {
  slate::motor::play(pattern);
}

static void on_local_owns_changed(bool owns, void*) {
  g_local_owns_screen = owns;
}

// Worst local render since boot, in ms — the display list is re-parsed once
// per tile, so this is the cost that used to dominate the loop (N-13).
static std::uint32_t g_max_render_ms = 0u;
static std::uint32_t g_max_parse_ms = 0u;

static void core_push_list(const std::uint8_t* data, std::size_t len, void*) {
  // Local Core paints reclaim the panel from a phone-pushed screen. Without
  // this, CALL/EVENT/ALERT overlays (and any other local list) called
  // show_current while local_owns was still false and never reached the LCD —
  // the companion Notifications list kept showing instead.
  g_local_owns_screen = true;
  g_core.set_local_owns_screen(true);
  const sdp::PushStats s = g_interp.push_list(data, len);
  // Split so the next reading says whether the cost is the 33 list parses or
  // the 30 rasterise+SPI tile passes (N-13 follow-up).
  if (s.parse_us / 1000u > g_max_parse_ms) {
    g_max_parse_ms = s.parse_us / 1000u;
  }
  if (s.render_us / 1000u > g_max_render_ms) {
    g_max_render_ms = s.render_us / 1000u;
  }
  g_input.set_hits(g_interp.hit_rects(), g_interp.hit_count());
}

static void core_backlight(std::uint8_t pct, void*) { backlight::set(pct); }

/**
 * Panel in and out of ST7789 sleep, mirroring InfiniTime's St7789::Sleep/Wakeup.
 *
 * Deliberately NOT sleeping the SPI master or the external flash, which
 * InfiniTime also does:
 *
 *  - The flash shares this SPI bus and an SDP OTA can arrive while the watch is
 *    asleep; `ota_slot` writes it from the app task. A powered-down bus would
 *    fail those writes silently.
 *  - InfiniTime itself guards flash sleep behind a bootloader version check
 *    with the comment "avoid bricked device". On a sealed watch with no SWD
 *    that is not a risk worth taking for microamps.
 *
 * The backlight and the panel are where the current actually goes; this keeps
 * the whole saving and none of that exposure. Revisit with the I-3 soak.
 */
static void core_display_sleep(bool sleep, void*) {
  if (sleep) {
    st7789::sleep_in();
  } else {
    st7789::sleep_out();
  }
}

static bool bma_write(std::uint8_t reg, const std::uint8_t* data, std::size_t len,
                      void*) {
  // 80, not 16: the BMA feature block is a single 70-byte write, and at 16 this
  // silently returned false for it — enabling the pedometer would have failed
  // with no indication beyond a step count that stayed at zero.
  std::uint8_t buf[80];
  if (len + 1u > sizeof(buf)) {
    return false;
  }
  buf[0] = reg;
  for (std::size_t i = 0u; i < len; ++i) {
    buf[i + 1u] = data[i];
  }
  return twi::write(slate::bma::kI2cAddr, buf, len + 1u) == twi::Status::Ok;
}

static bool bma_read(std::uint8_t reg, std::uint8_t* data, std::size_t len,
                     void*) {
  return twi::write_read(slate::bma::kI2cAddr, &reg, 1u, data, len) ==
         twi::Status::Ok;
}

static void bma_delay(std::uint32_t ms, void*) { board::busy_wait_ms(ms); }

static bool hrs_write(std::uint8_t reg, const std::uint8_t* data, std::size_t len,
                      void*) {
  std::uint8_t buf[8];
  if (len + 1u > sizeof(buf)) {
    return false;
  }
  buf[0] = reg;
  for (std::size_t i = 0u; i < len; ++i) {
    buf[i + 1u] = data[i];
  }
  return twi::write(slate::hrs::kI2cAddr, buf, len + 1u) == twi::Status::Ok;
}

static bool hrs_read(std::uint8_t reg, std::uint8_t* data, std::size_t len,
                     void*) {
  return twi::write_read(slate::hrs::kI2cAddr, &reg, 1u, data, len) ==
         twi::Status::Ok;
}

static void hrs_cfg_int_pin(void*) {
  nrf::reg<std::uint32_t>(nrf::gpio::pin_cnf(slate::hrs::kIntPin)) =
      nrf::gpio::PIN_CNF_DIR_INPUT | nrf::gpio::PIN_CNF_INPUT_CONNECT |
      nrf::gpio::PIN_CNF_PULL_DISABLED | nrf::gpio::PIN_CNF_DRIVE_S0S1 |
      nrf::gpio::PIN_CNF_SENSE_DISABLED;
}

static void hr_notify_bpm(std::uint8_t bpm, void*) {
  ble::update_heart_rate(bpm);
  g_core.local_state().hr_bpm = bpm;
  g_core.local_state().hr_status =
      static_cast<std::uint8_t>(g_hr_ctrl.state());
  if (g_core.local_state().screen == slate::local::Screen::Face &&
      g_core.local_state().settings.hr_enabled) {
    g_core.mark_paint_pending();
  }
}

static void hr_refresh_hook(void*) {
  g_hr_session.hr_enabled = g_core.local_state().settings.hr_enabled != 0u;
  slate::hr::refresh(g_hr_session);
  g_core.local_state().hr_bpm = g_hr_ctrl.heart_rate();
  g_core.local_state().hr_status =
      static_cast<std::uint8_t>(g_hr_ctrl.state());
  slate::motor::set_enabled(g_core.local_state().settings.haptic_enabled != 0u);
}

static void hrs_cccd_hook(bool subscribed, void*) {
  (void)subscribed;
  // Measuring follows the settings gate only; CCCD just enables notifies.
  hr_refresh_hook(nullptr);
}

static std::uint64_t clock_ticks(void*) { return slate::rtc_hw::ticks(); }

/**
 * Push this watch's settings to the phone.
 *
 * Fire and forget on CONTROL: if the link is down the edit stays local and the
 * next connection resends it, because take_settings_dirty() is only cleared
 * once a send is actually attempted with a session up.
 */
static void send_settings_sync() {
  std::uint8_t buf[slate::settings_sync::kPayloadBytes];
  const std::size_t n =
      slate::settings_sync::encode(g_core.settings_payload(), buf, sizeof(buf));
  if (n == 0u) {
    return;
  }
  (void)g_link.send_message(sdp::frame::kChanControl, buf, n);
}

/** CONTROL VITALS 0xE2 — day steps + last BPM for phone Health Connect. */
static std::uint32_t g_last_vitals_ms = 0u;
static std::uint32_t g_last_vitals_steps = 0xFFFFFFFFu;

static void maybe_send_vitals(std::uint32_t now_ms) {
  const slate::session::State sess = g_session.state();
  const bool linked = sess == slate::session::State::Ready ||
                      sess == slate::session::State::Active ||
                      sess == slate::session::State::Idle;
  if (!linked) {
    return;
  }
  const std::uint32_t steps = g_core.local_state().steps;
  const std::uint8_t bpm = g_core.local_state().hr_bpm;
  const bool first = g_last_vitals_ms == 0u;
  const bool changed = steps != g_last_vitals_steps;
  const bool due_change =
      changed && (now_ms - g_last_vitals_ms >= 60u * 1000u);
  const bool due_keep = (now_ms - g_last_vitals_ms >= 5u * 60u * 1000u);
  if (!first && !due_change && !due_keep) {
    return;
  }
  std::uint8_t buf[7];
  buf[0] = sdp::control_op::VITALS;
  buf[1] = static_cast<std::uint8_t>(steps & 0xFFu);
  buf[2] = static_cast<std::uint8_t>((steps >> 8) & 0xFFu);
  buf[3] = static_cast<std::uint8_t>((steps >> 16) & 0xFFu);
  buf[4] = static_cast<std::uint8_t>((steps >> 24) & 0xFFu);
  buf[5] = bpm;
  buf[6] = 0u;
  if (g_link.send_message(sdp::frame::kChanControl, buf, sizeof(buf))) {
    g_last_vitals_ms = now_ms;
    g_last_vitals_steps = steps;
  }
}

/**
 * Resolve a tap against the locally-drawn screen; true if the watch consumed it.
 *
 * The hit rects come from the interpreter, which collected them while rendering
 * whatever list was pushed last — for a local screen that is `core_push_list`,
 * so the settings rows' BEGIN_ELEM bounds are already there and no second table
 * is needed.
 *
 * Returns false for a tap on empty space so the event still reaches the router
 * and the phone, which is what a tap on a local screen used to do
 * unconditionally.
 */
static bool local_tap_handled(const input::Event& ev) {
  const input::HitRect* rects = g_interp.hit_rects();
  const std::size_t count = g_interp.hit_count();
  const std::size_t i = input::hit_index(ev.x, ev.y, rects, count);
  if (i >= count) {
    return false;
  }
  const input::HitRect& r = rects[i];
  if ((r.flags & sdp::elem_flags::DISABLED) != 0u ||
      (r.flags & sdp::elem_flags::EMIT_TOUCH) == 0u || r.id == input::kNoHit) {
    return false;
  }
  return g_core.on_tap_elem(r.id);
}

static void send_confirm_status() {
  std::uint8_t buf[6];
  buf[0] = sdp::control_op::CONFIRM_STATUS;
  const bool needs = slate::boot::needs_confirm();
  buf[1] = needs ? 1u : 0u;
  const std::uint32_t rem =
      slate::boot::dwell_remaining_ms(ble::central_connected(), now_ms());
  buf[2] = static_cast<std::uint8_t>(rem & 0xFFu);
  buf[3] = static_cast<std::uint8_t>((rem >> 8) & 0xFFu);
  buf[4] = static_cast<std::uint8_t>((rem >> 16) & 0xFFu);
  buf[5] = static_cast<std::uint8_t>((rem >> 24) & 0xFFu);
  (void)g_link.send_message(sdp::frame::kChanControl, buf, sizeof(buf));
}

static void on_app_message(std::uint8_t channel, const std::uint8_t* msg,
                           std::size_t len, void*) {
  const std::uint32_t t = now_ms();
  if (channel == sdp::frame::kChanControl) {
    g_session.on_control(msg, len, t);
    // Optional TIME sync on CONTROL (control_op::TIME_SYNC + unix u32 LE).
    if (len >= 5u && msg[0] == sdp::control_op::TIME_SYNC) {
      const std::uint32_t epoch = static_cast<std::uint32_t>(msg[1]) |
                                  (static_cast<std::uint32_t>(msg[2]) << 8) |
                                  (static_cast<std::uint32_t>(msg[3]) << 16) |
                                  (static_cast<std::uint32_t>(msg[4]) << 24);
      g_core.apply_cts_time(epoch);
    }
    // Trial/confirm status query (0xE0 CONTROL extension; old FW ignores).
    if (len >= 1u && msg[0] == sdp::control_op::CONFIRM_STATUS_REQUEST) {
      send_confirm_status();
    }
    // Settings from the phone. The merge rule lives in settings_sync so both
    // ends run the identical logic; Core only records what it decided.
    if (len >= slate::settings_sync::kPayloadBytes &&
        msg[0] == sdp::control_op::SETTINGS_SYNC) {
      slate::settings_sync::Payload in;
      if (slate::settings_sync::decode(msg, len, &in)) {
        if (g_core.apply_settings_sync(in)) {
          rtt::log(rtt::Level::Info, "settings applied from phone");
        } else {
          // Not applied means ours is newer or equal. Answer with ours so the
          // phone converges rather than sitting on a stale value forever.
          send_settings_sync();
        }
      }
    }
  } else if (channel == sdp::frame::kChanDisplay) {
    g_session.on_display(msg, len, t);
  } else if (channel == sdp::frame::kChanSystem) {
    g_core.on_system_message(msg, len);
  } else if (channel == sdp::frame::kChanAsset) {
    // Yield while remote UI is actively receiving display lists.
    g_asset.set_yield_busy(g_session.remote_depth() > 0u &&
                           !g_local_owns_screen);
    g_asset.on_message(msg, len);
  } else if (channel == sdp::frame::kChanOta) {
    // I-13: log every refusal and each 10 % of progress. RTT is available on
    // the bench; the same numbers reach a sealed watch via the diag overlay.
    const std::uint32_t naks_before = g_ota.nak_count();
    const std::uint8_t pct_before = g_ota.progress_percent();
    g_ota.on_message(msg, len);
    if (g_ota.nak_count() != naks_before) {
      rtt::write("OTA NAK reason=0x");
      rtt::write_hex(static_cast<std::uint8_t>(g_ota.last_nak()));
      rtt::write(" at=0x");
      rtt::write_hex(g_ota.received());
      rtt::write_line("");
    } else if (g_ota.progress_percent() / 10u != pct_before / 10u) {
      rtt::write("OTA progress pct=0x");
      rtt::write_hex(g_ota.progress_percent());
      rtt::write(" off=0x");
      rtt::write_hex(g_ota.received());
      rtt::write(" of=0x");
      rtt::write_hex(g_ota.total());
      rtt::write_line("");
    }
  }
}

// Liveness beat: app_loop increments every iteration; tick hook only measures
// stalls into g_max_stall_ms for diag_stall_ms. It must NOT pet the WDT —
// InfiniTime feeds the dog from SystemTask only, so a wedged main task reboots.
// RTC1 tick catch-up counter (port_rtc_tick.c); 0 on builds without the port.
#if defined(SLATE_FREERTOS_RTC_TICK) && (SLATE_FREERTOS_RTC_TICK == 1)
extern "C" std::uint32_t slate_rtc_tick_catchup(void);
static std::uint32_t tick_catchup_count() { return slate_rtc_tick_catchup(); }
#else
static std::uint32_t tick_catchup_count() { return 0u; }
#endif

volatile std::uint32_t g_app_beat = 0u;
volatile std::uint32_t g_max_stall_ms = 0u;
// How many times the app task went unresponsive for >=100 ms, as opposed to
// how bad the single worst one was.
//
// Every other figure on the overlay is a max-since-boot, which cannot tell a
// one-off at connect from something that happens every minute — and that
// ambiguity is what stalled N-36: phase 7 read 468 ms whether that was one bad
// event at startup or forty of them. A count against uptime settles it.
volatile std::uint32_t g_stall_events = 0u;
// True while the app task is parked in its own wait at the bottom of the loop.
//
// Without this the stall measurement is meaningless: the beat only advances
// once per iteration, so the 20 ms wait — 200 ms in ambient — looks exactly
// like the task being blocked. g_max_stall_ms has read >=200 ms since it was
// added for that reason alone, and the episode counter made it obvious by
// reporting 1255 stalls in 321 s, roughly the ambient wake rate.
//
// Sleeping is not stalling. Only time the task wanted to run counts.
volatile bool g_app_sleeping = false;

static void app_loop() {
  rtt::log(rtt::Level::Info, "M15 ready (await BLE for IMAGE_OK confirm)");
  bool trial = g_core.local_state().trial_image != 0u;
  std::uint32_t last_tick = now_ms();
  std::uint32_t last_batt = now_ms();
  bool smoke_logged = false;
  std::uint32_t iters = 0u;
  std::uint32_t paints = 0u;
  std::uint32_t last_diag = now_ms();
  // 0xFF = no transfer painted; any other value is the last percentage drawn.
  std::uint8_t last_ota_pct = 0xFFu;
  std::uint32_t last_updating_ms = 0u;
  std::uint32_t link_seq_seen = g_link_seq;
  bool link_applied = false;

  // Bring-up instrumentation (N-13): which part of the loop actually consumes
  // the iteration. board::micros() is TIMER1 real time, so this is immune to
  // the tick problems that made earlier numbers unreadable; u32 deltas are
  // mod-2^32 safe across its ~71.6 min wrap.
  std::uint8_t worst_phase = 0u;
  std::uint32_t worst_phase_us = 0u;
  const auto note_phase = [&worst_phase, &worst_phase_us](std::uint8_t id,
                                                          std::uint32_t t0) {
    const std::uint32_t dt = board::micros() - t0;
    if (dt > worst_phase_us) {
      worst_phase_us = dt;
      worst_phase = id;
    }
  };

  while (true) {
    ++iters;
    ++g_app_beat;
    // InfiniTime SystemTask cadence: pet only from the app task (~20 ms / ~200 ms
    // ambient). Worst-case stall inside one iteration must stay << bootloader
    // WDT (~7 s). Bound long flash work with pets in ota_slot::erase_all /
    // xt25::wait_ready — do not rely on tick/idle hooks (they deliberately do
    // not pet, so a wedged app starves the dog like InfiniTime).
    slate::wdt::pet_service();

    // N-1 / I-10 stage 1: link→app handoff. Drain GATT-reassembled SDP here so
    // session + interpreter + SPI never run on the NimBLE host task. CREDIT is
    // emitted from session::on_display after this deferred apply.
    // Apply any link transition published by the host task (N-14) before
    // draining messages, so session state is current when they arrive.
    std::uint32_t t_phase = board::micros();
    if (g_link_seq != link_seq_seen) {
      link_seq_seen = g_link_seq;
      const bool up = g_link_state != 0u;
      const std::uint32_t tnow = now_ms();
      if (up != link_applied) {
        link_applied = up;
        if (up) {
          g_session.on_link_up(tnow);
          g_core.on_link_up();
        } else {
          g_session.on_link_down(tnow);
          g_core.on_link_down();
          // Phone cancel used to tear the link without OTA ABORT, leaving
          // transfer_active stuck: OTA banner forever, core.tick gated off
          // (frozen clock), input dead. Clear the receiver on disconnect.
          if (g_ota.transfer_active()) {
            const std::uint8_t abort_msg[] = {slate::ota::kOpAbort};
            g_ota.on_message(abort_msg, sizeof(abort_msg));
            rtt::log(rtt::Level::Info, "OTA: aborted on link down");
          }
        }
      }
    }
    // One coalesced repaint after drain (N-15): SYSTEM UPSERTs and TIME_SYNC
    // only mark_paint_pending while the inbox loop runs; one push follows.
    // Never repaint the local face over a screen the phone owns. The diag
    // overlay alone repainted every 2 s regardless, so a remote screen was
    // wiped within two seconds of arriving — it rendered correctly and was
    // then clobbered, which read as "nothing happened" (N-29).
    t_phase = board::micros();
    while (g_link.drain_app_messages()) {
    }
    note_phase(1u, t_phase);

    t_phase = board::micros();
    if (g_core.take_paint_pending() && g_local_owns_screen) {
      g_core.show_current();
    }
    note_phase(7u, t_phase);
    if (!smoke_logged && freertos_smoke::finished()) {
      smoke_logged = true;
      if (freertos_smoke::result() == freertos_smoke::Result::Pass) {
        rtt::log(rtt::Level::Info, "M5a smoke PASS (STATUS[11]=1)");
      } else {
        rtt::log(rtt::Level::Error, "M5a smoke FAIL (STATUS[11]=2)");
      }
    }
    t_phase = board::micros();
    const input::Event ev = input::poll();
    note_phase(2u, t_phase);
    if (ev.type != input::EventType::None) {
      if (ev.type != input::EventType::Button) {
        ++g_core.local_state().diag_touch;
        if (g_input.has_hit(ev.x, ev.y)) {
          ++g_core.local_state().diag_touch_hit;
        }
      }
      // Asleep: only the side button and a DOUBLE tap wake, and the event that
      // wakes is consumed rather than acted on.
      //
      // Double rather than single is the whole point — the CST816S is left in
      // normal mode while asleep (InfiniTime skips touchPanel.Sleep() for
      // exactly this), so it still reports every brush against a sleeve. A
      // single tap would make a pocket into a wake source. Consuming the event
      // matters too: waking on a tap that then also lands on whatever button
      // was under it is how a watch dials a number in your pocket.
      //
      // Do NOT `continue` here. Sleeve brushes while asleep used to skip the
      // rest of the loop — including poll_raise() — so the raise-to-wake
      // detector starved exactly when the wrist was moving against fabric
      // (the gesture window). Discard non-wake sleep events and fall through.
      if (g_core.sleeping()) {
        const bool wakes = ev.type == input::EventType::Button ||
                           ev.type == input::EventType::MultiTap;
        if (wakes) {
          g_core.wake_display(ev.type == input::EventType::Button ? 2u : 3u);
        }
      } else {
        // Awake: any input defers the timeout, including gestures the local UI
        // ignores and ones handled by a phone-pushed screen. Reading the watch is
        // activity whoever owns the panel.
        g_core.note_activity();
        // Swipe routing (local vs phone):
        //   Face + down → notification shade (local)
        //   Notifs / NotifDetail + up → face (local) — close the shade
        //   Face + left-to-right  → watch settings (local) — Face only
        //   Right-to-left → hierarchical back (NotifDetail→Notifs→Face, …)
        //     except Face, which opens the phone launcher
        //   Settings / Disconnected + left → face (via go_back)
        //   Remote screen + left-to-right → dismiss (phone + local_back)
        //   Face + right-to-left → launcher (phone), or "not connected" if no BLE
        if (ev.type == input::EventType::Swipe &&
            ev.swipe == input::SwipeDir::Down && g_local_owns_screen &&
            g_core.local_state().screen == slate::local::Screen::Face) {
          g_core.show_notifs();
          continue;
        }
        // Settings pages like the launcher: finger up → next, down → previous.
        if (ev.type == input::EventType::Swipe && g_local_owns_screen &&
            g_core.local_state().screen == slate::local::Screen::Settings &&
            (ev.swipe == input::SwipeDir::Up ||
             ev.swipe == input::SwipeDir::Down)) {
          (void)g_core.on_settings_swipe(ev.swipe == input::SwipeDir::Up);
          continue;
        }
        if (ev.type == input::EventType::Swipe &&
            ev.swipe == input::SwipeDir::Up && g_local_owns_screen &&
            (g_core.local_state().screen == slate::local::Screen::Notifs ||
             g_core.local_state().screen ==
                 slate::local::Screen::NotifDetail)) {
          g_core.show_face();
          continue;
        }
        if (ev.type == input::EventType::Swipe &&
            ev.swipe == input::SwipeDir::Right) {
          if (!g_local_owns_screen && g_session.remote_depth() > 0u) {
            // Launcher / nav / etc. — fall through to g_input (local_back there).
          } else if (g_local_owns_screen &&
                     g_core.local_state().screen == slate::local::Screen::Face) {
            g_core.show_settings();
            continue;
          } else if (g_local_owns_screen &&
                     g_core.local_state().screen ==
                         slate::local::Screen::Disconnected) {
            g_core.show_face();
            continue;
          } else {
            // Settings, Notifs, … — do not open settings.
            continue;
          }
        }
        // General back (R→L), except Face which opens the launcher below.
        if (ev.type == input::EventType::Swipe &&
            ev.swipe == input::SwipeDir::Left && g_local_owns_screen &&
            g_core.local_state().screen != slate::local::Screen::Face) {
          if (g_core.go_back()) {
            continue;
          }
        }
        const bool launcher_swipe =
            ev.type == input::EventType::Swipe &&
            ev.swipe == input::SwipeDir::Left;
        // Ready is not the only good state: Active means a remote screen is up
        // and Idle means heartbeats went stale on a session that still exists.
        // Testing for Ready alone would claim "not connected" while the phone
        // was demonstrably driving the screen.
        const slate::session::State sess = g_session.state();
        const bool session_negotiated =
            sess == slate::session::State::Ready ||
            sess == slate::session::State::Active ||
            sess == slate::session::State::Idle;
        // GATT can be up while HELLO is still in flight (Connected). The phone
        // UI already says "connected"; claiming "Not connected" on the watch is
        // a lie — forward the gesture and let the host open the launcher once
        // Ready, or no-op harmlessly.
        if (launcher_swipe && !session_negotiated) {
          if (g_core.local_state().link_up != 0u ||
              sess == slate::session::State::Connected) {
            g_input.on_event(ev);
          } else {
            g_core.show_not_connected();
          }
          continue;
        } else if (g_local_owns_screen || g_session.remote_depth() == 0u) {
          if (ev.type == input::EventType::Button) {
            g_core.on_button_press();
          } else if (g_local_owns_screen && ev.type == input::EventType::Tap &&
                     local_tap_handled(ev)) {
            // Handled on the watch. The settings screen is drawn locally and its
            // rows must work with no phone at all, so the tap is resolved here
            // rather than encoded and sent off to a companion that may not be
            // there — and, if it is, has never heard of these element ids.
          } else {
            g_input.on_event(ev);
          }
        } else {
          g_input.on_event(ev);
        }
      }
    }
    // Second coalesced paint after input (paint-in-drain M1 / SCREEN_POP /
    // end_call from button). Drain-path pending is flushed above; input can
    // mark pending after that flush.
    if (g_core.take_paint_pending() && g_local_owns_screen) {
      g_core.show_current();
    }
    const std::uint32_t t = now_ms();
    // Raise-to-wake samples on every loop iteration, gated internally to 100 ms.
    // Driving it from the 200 ms core tick halved the rate and broke the
    // gesture window — see Core::poll_raise.
    g_core.poll_raise(t);
    // A settings edit made on the watch goes out as soon as there is a session
    // to carry it. Drained here rather than pushed from Core, which has no link.
    if (g_session.state() == slate::session::State::Ready &&
        g_core.take_settings_dirty()) {
      send_settings_sync();
    }
    maybe_send_vitals(t);
    if (trial && slate::boot::tick_confirm(ble::central_connected(), t)) {
      trial = false;
      g_core.local_state().trial_image = 0u;
      g_core.show_current();
      rtt::log(rtt::Level::Info, "boot: image confirmed (link held)");
      send_confirm_status();
    }
    // While firmware is being received, the app task stands back (N-22).
    // Nordic DFU writes flash from the NimBLE host task and SDP OTA writes it
    // from here; either way the external flash shares the SPI bus with the
    // display, and a 199 ms repaint holding that bus stalls the inbound
    // stream long enough to exhaust NimBLE's mbuf pool. Session ticks still
    // run — heartbeats must not lapse — but painting and sensor polling wait.
    const bool updating = ble::dfu_busy() || g_ota.transfer_active();

    // ...with one exception: show progress. A sealed watch that goes blank for
    // three minutes is indistinguishable from one that has hung, which is
    // exactly the ambiguity that made the last few OTA attempts hard to read.
    // The banner is band-only (~5 tile passes, not 30) and repaints at most
    // every 2%, so it stays well inside the SPI budget N-22 was protecting.
    // Latch for 3 s past the last sign of activity. transfer_active() goes
    // false between chunks, so the raw flag flickered and let a face repaint
    // through on every gap — the face and the banner alternated (N-33).
    if (updating) {
      last_updating_ms = t;
    }
    const bool updating_latched =
        updating || (last_updating_ms != 0u && (t - last_updating_ms) < 3000u);
    g_core.set_updating(updating_latched);

    if (updating) {
      const std::uint8_t pct = g_ota.progress_percent();
      if (last_ota_pct == 0xFFu || pct >= last_ota_pct + 2u ||
          pct < last_ota_pct) {
        last_ota_pct = pct;
        // Keep the panel lit: a transfer involves no user input, so the
        // display would otherwise sleep within seconds and the banner — drawn
        // correctly all along — was never actually seen.
        g_core.wake_display();
        g_core.show_ota_progress(pct);
      }
    } else if (last_ota_pct != 0xFFu) {
      // Transfer ended (done, cancelled or NAKed) — restore the real screen.
      last_ota_pct = 0xFFu;
      g_core.show_current();
    }

    if (t - last_tick >= 200u) {
      // Phase 3 and phase 8 are timed separately on purpose. Together they
      // were the worst phase in the loop at 444-477 ms, but "session tick plus
      // core tick" does not say which — and core.tick() can repaint the face
      // while session.tick() only moves state. One reading now splits N-36
      // into a rendering problem or a session-logic problem.
      t_phase = board::micros();
      if (updating) {
        // Phone may still be mid-transfer before HB resumes; never let the
        // 10 s drop fire and spam CONTROL CREDIT over OTA ACKs (N-21).
        g_session.pet_heartbeat(t);
      } else {
        g_session.tick(t);
      }
      note_phase(3u, t_phase);
      if (!updating) {
        t_phase = board::micros();
        g_core.set_remote_stale(g_session.stale());
        g_core.tick(t);
        note_phase(8u, t_phase);
      }
      last_tick = t;
    }
#if !defined(SLATE_DIAG_OVERLAY) || (SLATE_DIAG_OVERLAY == 1)
    // Time-based, not every N iterations (N-13): a full repaint costs
    // hundreds of ms, so tying it to iteration count made the overlay the
    // dominant CPU consumer as soon as the loop sped up. 2 s keeps it useful
    // for bring-up while bounding the render load.
    if (!updating && g_local_owns_screen && !g_core.sleeping() &&
        t - last_diag >= 2000u) {
      last_diag = t;
      auto& st = g_core.local_state();
      st.diag_uptime_s = t / 1000u;
      st.diag_paints = ++paints;
      st.diag_button = board::button_raw() ? 1u : 0u;
      st.diag_stall_ms = g_max_stall_ms;
      st.diag_stall_events = g_stall_events;
      ble::bringup_snapshot(&st.diag_ble_state, &st.diag_ble_rc);
      st.diag_tick_catchup = tick_catchup_count();
      st.diag_phase = worst_phase;
      st.diag_phase_ms = worst_phase_us / 1000u;
      const int adc_raw = slate::battery_hw::last_adc_raw();
      st.diag_adc_raw =
          adc_raw < 0 ? 0u : static_cast<std::uint16_t>(adc_raw);
      st.diag_mv = slate::battery::millivolts();
      st.diag_render_ms = g_max_render_ms;
      st.diag_parse_ms = g_max_parse_ms;
      st.diag_touch_irq =
          static_cast<std::uint16_t>(cst816s::irq_count());
      st.diag_touch_readfail =
          static_cast<std::uint16_t>(cst816s::read_fail_count());
      st.diag_frame_drop = static_cast<std::uint16_t>(g_link.drop_count());
      st.diag_inbox_drop = static_cast<std::uint16_t>(g_link.handoff_drop_count());
      st.diag_dl_drop = g_session.display_drops();
      st.diag_sess_state = static_cast<std::uint8_t>(g_session.state());
      st.diag_ota_shown = g_ota.touched() ? 1u : 0u;
      st.diag_ota_pct = g_ota.progress_percent();
      st.diag_ota_nak = static_cast<std::uint8_t>(g_ota.last_nak());
      st.diag_ota_naks = g_ota.nak_count();
      // Band only. This used to be show_current() — a full-face repaint every
      // 2 s to update three lines of text (N-36).
      t_phase = board::micros();
      g_core.show_diag_band();
      note_phase(4u, t_phase);
    }
#endif
    if (!updating && t - last_batt >= 10000u) {
      // ADC refresh lives in Core::poll_battery (charge edge + 10 s). BAS only.
      // Skipped during a transfer: sampling ends in buses_idle(), which takes
      // the SPI bus the DFU writer is using (N-21/N-22).
      t_phase = board::micros();
      if (slate::battery::percent_valid()) {
        ble::update_battery_level(slate::battery::percent());
      }
      note_phase(5u, t_phase);
      last_batt = t;
    }
    // Ambient *profile* = radio interval only (apply_profile already did that
    // on HELLO). power::Ambient blanks the LCD + backlight — policy lives in
    // ambient_power_policy.hpp (m44); host test locks it.
    const bool ambient_radio =
        g_local_owns_screen && g_session.remote_depth() == 0u &&
        g_session.profile_id() == slate::profile::kIdAmbient;
    const bool currently_ambient =
        slate::power::current() == slate::power::State::Ambient;
    switch (slate::power::ambient_display_action(
        g_core.sleeping(), ambient_radio, currently_ambient)) {
      case slate::power::AmbientDisplayAction::EnterAmbient:
        slate::power::enter(slate::power::State::Ambient);
        break;
      case slate::power::AmbientDisplayAction::EnterActive:
        slate::power::enter(slate::power::State::Active);
        break;
      case slate::power::AmbientDisplayAction::None:
        break;
    }
    // Phase 6 is the wait itself. A 20 ms request that measures far longer
    // means the app task was ready but not scheduled (something above it is
    // hogging the CPU) rather than any loop work being slow.
    t_phase = board::micros();
    g_app_sleeping = true;
#if defined(SLATE_HAS_NIMBLE) && (SLATE_HAS_NIMBLE == 1)
    // Wake from Link::set_app_wake short-circuits this wait when a message lands.
    (void)ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(ambient_radio ? 200u : 20u));
#else
    slate::power::sleep_ms(ambient_radio ? 200u : 20u);
#endif
    g_app_sleeping = false;
    if (!ambient_radio) {
      note_phase(6u, t_phase);
    }
  }
}

#if defined(SLATE_HAS_NIMBLE) && (SLATE_HAS_NIMBLE == 1)
static TaskHandle_t g_app_task = nullptr;

static void app_wake_from_link(void*) {
  if (g_app_task != nullptr) {
    (void)xTaskNotifyGive(g_app_task);
  }
}

static void wake_app_task() { app_wake_from_link(nullptr); }

static void app_task(void*) { app_loop(); }

// Idle must not pet — a blocked app task would leave idle running and keep the
// bootloader WDT fed forever (unlike InfiniTime SystemTask-only reload).
extern "C" void vApplicationIdleHook(void) {}

namespace {
std::uint32_t g_beat_seen = 0u;
std::uint32_t g_beat_stall_ticks = 0u;
bool g_stall_counted = false;
}  // namespace

extern "C" void vApplicationTickHook(void) {
  // Telemetry only. WDT pets live in app_loop (and POST_SLEEP for future
  // tickless). Button-hold withhold remains inside wdt::pet() for those paths.
  if (g_app_sleeping) {
    // Parked on purpose — not a stall, and not evidence of one.
    g_beat_stall_ticks = 0u;
    g_stall_counted = false;
    return;
  }
  if (g_app_beat != g_beat_seen) {
    g_beat_seen = g_app_beat;
    g_beat_stall_ticks = 0u;
    g_stall_counted = false;
    return;
  }
  ++g_beat_stall_ticks;
  const std::uint32_t ms = g_beat_stall_ticks * 1000u / configTICK_RATE_HZ;
  if (ms > g_max_stall_ms) {
    g_max_stall_ms = ms;
  }
  // Once per episode, on the way past the threshold — not once per tick.
  if (!g_stall_counted && ms >= 100u) {
    g_stall_counted = true;
    ++g_stall_events;
  }
}

// Fatal hooks paint a diagnostic colour (see boot_diag.hpp) before releasing the
// WDT, so a sealed watch reports the cause instead of silently reverting.
extern "C" void vApplicationMallocFailedHook(void) {
  rtt::log(rtt::Level::Error, "FreeRTOS malloc failed");
  boot_diag::fatal_paint_and_hang(boot_diag::kRed);
}

extern "C" void vApplicationStackOverflowHook(TaskHandle_t, char*) {
  rtt::log(rtt::Level::Error, "FreeRTOS stack overflow");
  boot_diag::fatal_paint_and_hang(boot_diag::kOrange);
}

extern "C" void vAssertCalled(const char* file, int line) {
  // Cyan plus FNV-1a(basename) and line, so a sealed watch names the assert site.
  boot_diag::assert_paint_and_hang_at(file, line);
}
#endif

extern "C" int main() {
  // Before anything else can trigger a reset of its own: RESETREAS accumulates
  // until cleared, so latching it first is the only way to attribute the reset
  // that actually just happened.
  board::capture_reset_reason();
  // Before any WDT pet: InfiniTime leaves enable high; pet() withholds while held.
  board::button_hw_init();
  rtt::init();
  slate::wdt::pet();
  rtt::log(rtt::Level::Info, "Slate M15 — OTA / MCUBoot");
  rtt::log(rtt::Level::Info, slate::uuid::kBaseString);
  slate::power::disable_debug_assist();

  spi::init();
  st7789::init();
  backlight::init();
  backlight::set(55u);
  twi::init();
  cst816s::init();
  button::init();
  input::init();
  // Creates the one-shot vibration timer. xTimerCreate before the scheduler
  // starts is legal; a start queued here would run when the daemon does.
  slate::motor::init();

  slate::power::Hooks phooks;
  phooks.request_conn_interval = &request_interval;
  slate::power::init(phooks);

  slate::xt25::init();
  slate::wdt::pet();
  if (slate::fs::mount()) {
    rtt::log(rtt::Level::Info, "LittleFS mounted");
    slate::fs::sleep_flash();
  } else {
    rtt::log(rtt::Level::Warn, "LittleFS mount failed");
  }

  slate::rtc_hw::init();
  slate::persist_nvmc::init();
  slate::persist::Hooks ph;
  ph.read = &slate::persist_nvmc::read_slot;
  ph.write = &slate::persist_nvmc::write_slot;
  slate::persist::init(ph);

  slate::clock::Hooks ch;
  ch.ticks = &clock_ticks;
  slate::clock::init(ch);

  slate::battery_hw::init();

  slate::bma::Bus bus;
  bus.write_reg = &bma_write;
  bus.read_reg = &bma_read;
  bus.delay_ms = &bma_delay;
  g_bma.init(bus);
  if (g_bma.chip() == slate::bma::Chip::BMA421) {
    rtt::log(rtt::Level::Info, "BMA421");
  } else if (g_bma.chip() == slate::bma::Chip::BMA425) {
    rtt::log(rtt::Level::Info, "BMA425");
  } else {
    rtt::log(rtt::Level::Warn, "BMA unknown / missing");
  }

  slate::hrs::Bus hbus;
  hbus.write_reg = &hrs_write;
  hbus.read_reg = &hrs_read;
  hbus.delay_ms = &bma_delay;
  hbus.cfg_int_pin = &hrs_cfg_int_pin;
  g_hrs.init(hbus);
  g_hrs.disable();
  g_hr_session.sensor = &g_hrs;
  g_hr_session.controller = &g_hr_ctrl;
  g_hr_session.task = &g_hr_task;
  g_hr_ctrl.set_notify(&hr_notify_bpm, nullptr);
  ble::set_hrs_cccd_hook(&hrs_cccd_hook, nullptr);

  g_interp.init(&g_renderer);

  slate::core::Hooks ckh;
  ckh.push_list = &core_push_list;
  ckh.haptic = &do_haptic;
  ckh.backlight = &core_backlight;
  ckh.display_sleep = &core_display_sleep;
  ckh.sample_battery = [](void*) { slate::battery_hw::sample_now(); };
  ckh.hr_refresh = &hr_refresh_hook;
  ckh.send_input = &send_input_msg;
  ckh.on_local_owns_changed = &on_local_owns_changed;
  ckh.ctx = &g_link;
  g_core.init(ckh, &g_bma);
  // init() memsets the state block and paints from it, so these have to be set
  // afterwards — and then repainted explicitly. Without the repaint the amber
  // trial marker stayed invisible on any watch that reset before the app task
  // first ran, which is exactly the case being debugged.
  g_core.local_state().trial_image = slate::boot::needs_confirm() ? 1u : 0u;
  g_core.local_state().diag_reset_reason = board::reset_reason();
  g_core.show_current();

  slate::asset::Hooks ah;
  ah.write_staging = &asset_write_staging;
  ah.commit_staging = &asset_commit_staging;
  ah.abort_staging = &asset_abort_staging;
  ah.send = &asset_send;
  ah.ctx = &g_link;
  g_asset.init(ah);

  slate::ota_slot::init();
  slate::ota::Hooks oh;
  oh.erase_slot = &ota_erase;
  oh.write_slot = &ota_write;
  oh.battery_percent = &ota_batt;
  oh.charging = &ota_chg;
  oh.commit_ok = &ota_commit;
  oh.send = &ota_send;
  // I-13: refuse OTA while this image is still on trial, so a revert always
  // lands on firmware that was validated.
  oh.image_confirmed = [](void*) { return !slate::boot::needs_confirm(); };
  oh.ctx = &g_link;
  g_ota.init(oh);

  ble::set_session_up_hook(&on_ble_session_up, nullptr);
  ble::set_session_down_hook(&on_ble_session_down, nullptr);

  {
    const auto b = g_core.budgets();
    rtt::write("budget local ");
    rtt::log(rtt::Level::Info, "local-screen-state / notif-store sized (see docs)");
    (void)b;
  }

#if defined(SLATE_BLE_DIAG) && (SLATE_BLE_DIAG == 1)
  const bool diag = true;
#else
  const bool diag = false;
#endif

  g_link.init(diag);
  slate::wdt::pet();
  g_link.set_app_handler(&on_app_message, nullptr);

  slate::session::Hooks sh;
  sh.send = &link_send;
  sh.apply_list = &apply_list;
  sh.show_watch_face = &show_watch_face;
  sh.apply_profile = &apply_profile;
  sh.log = &session_log;
  sh.ctx = &g_link;
  g_session.init(sh);
  g_session.set_diag_available(diag);

  slate::InputRouter::Hooks ih;
  ih.send_input = &send_input_msg;
  ih.haptic = &do_haptic;
  ih.ctx = &g_link;
  g_input.init(ih, &g_interp, &g_session);
  g_input.set_hits(g_interp.hit_rects(), g_interp.hit_count());

  if (diag) {
    g_diag.init(&board::micros, &diag_reply, &g_link, &diag_render, &g_interp,
                &diag_mbuf, nullptr);
    g_link.set_diag_bench(&g_diag);
    ble::mbuf_stats().reset();
  }

  ble::GattCaps caps;
  caps.heart_rate = true;
  g_gatt.init(&g_link, caps);

#if defined(SLATE_HAS_NIMBLE) && (SLATE_HAS_NIMBLE == 1)
  // App task owns UI/WDT; NimBLE creates LL+host tasks inside start_stack.
  // M5a smoke is Debug-only — Release must keep peak heap for ll+ble+app.
#if defined(SLATE_BLE_DIAG) && (SLATE_BLE_DIAG == 1)
  freertos_smoke::create_tasks();
#endif
  g_hr_task.start();
  // 768 words (3 KiB): leaves FreeRTOS heap for NimBLE event queues. 1024-word
  // app + 14 KiB heap exhausted xQueueCreate → NULL → queue.c configASSERT.
  //
  // Priority is idle+1 — the SAME as the NimBLE host task, not above it
  // (N-13). A full-face render blocks this task for hundreds of ms, and at
  // idle+2 that starved the host task, so ATT requests went unanswered: MTU
  // exchange never completed, service discovery never finished, and the
  // central dropped the link on supervision timeout. Equal priority plus
  // FreeRTOS time slicing interleaves them per tick. This also mirrors
  // InfiniTime, where MAIN and DisplayApp sit at or below the BLE host.
  // The LL task stays highest; do not raise this above the host again.
  if (xTaskCreate(app_task, "app", 768, nullptr, tskIDLE_PRIORITY + 1,
                  &g_app_task) != pdPASS) {
    // Heap exhausted before the scheduler even starts — same cause as a
    // malloc-failed hook, so use the same colour. Never pet forever here.
    rtt::log(rtt::Level::Error, "app task create failed");
    boot_diag::fatal_paint_and_hang(boot_diag::kRed);
  }
  g_link.set_app_wake(&app_wake_from_link, nullptr);
  ble::start_stack(&g_gatt, ble::SessionProfile::Active);
  slate::wdt::pet();
  vTaskStartScheduler();
  rtt::log(rtt::Level::Error, "scheduler returned");
  boot_diag::fatal_paint_and_hang(boot_diag::kRed);
#else
  ble::start_stack(&g_gatt, ble::SessionProfile::Active);
  slate::wdt::pet();
  app_loop();
#endif
  return 0;
}
