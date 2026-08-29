#include "ambient_power_policy.hpp"

#include <cstdio>
#include <cstdlib>

namespace {

int g_failures = 0;

using slate::power::AmbientDisplayAction;
using slate::power::ambient_display_action;

void expect_eq(const char* name, AmbientDisplayAction got,
               AmbientDisplayAction want) {
  if (got != want) {
    std::printf("FAIL %s: got %u want %u\n", name,
                static_cast<unsigned>(got), static_cast<unsigned>(want));
    ++g_failures;
  } else {
    std::printf("PASS %s\n", name);
  }
}

void test_awake_never_enters_ambient() {
  // Ready + Ambient profile while Core Running must not blank the LCD (m44).
  expect_eq("awake+radio+notAmbient",
            ambient_display_action(/*core_sleeping=*/false,
                                   /*ambient_radio=*/true,
                                   /*currently_ambient=*/false),
            AmbientDisplayAction::None);
  expect_eq("awake+noRadio",
            ambient_display_action(false, false, false),
            AmbientDisplayAction::None);
}

void test_awake_leaves_ambient() {
  expect_eq("awake+stuckAmbient+radio",
            ambient_display_action(false, true, true),
            AmbientDisplayAction::EnterActive);
  expect_eq("awake+stuckAmbient+noRadio",
            ambient_display_action(false, false, true),
            AmbientDisplayAction::EnterActive);
}

void test_sleeping_may_enter_ambient() {
  expect_eq("sleep+radio+notAmbient",
            ambient_display_action(true, true, false),
            AmbientDisplayAction::EnterAmbient);
  expect_eq("sleep+radio+alreadyAmbient",
            ambient_display_action(true, true, true),
            AmbientDisplayAction::None);
  expect_eq("sleep+noRadio",
            ambient_display_action(true, false, false),
            AmbientDisplayAction::None);
}

void test_pre_m44_bug_would_enter_while_awake() {
  // Document the forbidden policy: always EnterAmbient on Ambient profile
  // while awake. If someone "simplifies" app_loop back to that, this file's
  // awake_never_enters_ambient cases must keep failing the bad helper — here
  // we only assert the good helper rejects it.
  const auto bad_would_be = AmbientDisplayAction::EnterAmbient;
  const auto good = ambient_display_action(false, true, false);
  if (good == bad_would_be) {
    std::printf("FAIL m44: awake Ambient profile must not EnterAmbient\n");
    ++g_failures;
  } else {
    std::printf("PASS m44 awake Ambient profile is not EnterAmbient\n");
  }
}

}  // namespace

int main() {
  test_awake_never_enters_ambient();
  test_awake_leaves_ambient();
  test_sleeping_may_enter_ambient();
  test_pre_m44_bug_would_enter_while_awake();

  if (g_failures != 0) {
    std::printf("%d failure(s)\n", g_failures);
    return 1;
  }
  std::printf("all passed\n");
  return 0;
}
