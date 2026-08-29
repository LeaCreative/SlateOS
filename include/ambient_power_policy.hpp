#pragma once

#include <cstdint>

// m44: Ambient *profile* stretches the radio; power::Ambient blanks the LCD.
// Display sleep must follow Core sleep — not "local face + Ambient profile".
// Pure policy so host tests can lock the gate without linking power.cpp.

namespace slate {
namespace power {

enum class AmbientDisplayAction : std::uint8_t {
  None = 0,
  /** Enter power::Ambient (backlight off + LCD SLPIN). */
  EnterAmbient = 1,
  /** Leave Ambient while Core is awake (restore Active). */
  EnterActive = 2,
};

/**
 * Decide the next Ambient *display* transition for app_loop.
 *
 * @param core_sleeping       Core::sleeping() — true only on the sleep timeout path.
 * @param ambient_radio       Session profile is Ambient and local face owns the panel.
 * @param currently_ambient   power::current() == State::Ambient.
 */
inline AmbientDisplayAction ambient_display_action(bool core_sleeping,
                                                   bool ambient_radio,
                                                   bool currently_ambient) {
  if (core_sleeping) {
    if (ambient_radio && !currently_ambient) {
      return AmbientDisplayAction::EnterAmbient;
    }
    return AmbientDisplayAction::None;
  }
  // Awake: never take the LCD-sleep Ambient path; exit if stuck there (m44).
  if (currently_ambient) {
    return AmbientDisplayAction::EnterActive;
  }
  return AmbientDisplayAction::None;
}

}  // namespace power
}  // namespace slate
