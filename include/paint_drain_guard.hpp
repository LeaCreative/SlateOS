#pragma once

#include <cstdint>

// Tracks whether the app task is inside AppInbox drain → on_app_message.
// Core::show_current notes local paints while depth > 0 (paint-in-drain debt /
// Layer B guard). See docs/paint-in-drain-analysis-plan.md.

namespace slate {
namespace paint_drain {

inline int g_depth = 0;
inline std::uint32_t g_local_paints_in_drain = 0u;

inline void enter() { ++g_depth; }
inline void leave() {
  if (g_depth > 0) {
    --g_depth;
  }
}
inline bool in_drain() { return g_depth > 0; }

inline void note_local_paint() {
  if (g_depth > 0) {
    ++g_local_paints_in_drain;
  }
}

inline std::uint32_t local_paint_count() { return g_local_paints_in_drain; }

inline void reset_counts() { g_local_paints_in_drain = 0u; }

struct Scope {
  Scope() { enter(); }
  ~Scope() { leave(); }
  Scope(const Scope&) = delete;
  Scope& operator=(const Scope&) = delete;
};

}  // namespace paint_drain
}  // namespace slate
