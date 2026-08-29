#include "paint_drain_guard.hpp"
#include "ble_app_inbox.hpp"

#include <cstdio>
#include <cstdint>

namespace {

int g_failures = 0;

void expect_true(const char* name, bool cond) {
  if (!cond) {
    std::printf("FAIL %s\n", name);
    ++g_failures;
  } else {
    std::printf("PASS %s\n", name);
  }
}

void expect_eq_u32(const char* name, std::uint32_t got, std::uint32_t want) {
  if (got != want) {
    std::printf("FAIL %s: got %u want %u\n", name,
                static_cast<unsigned>(got), static_cast<unsigned>(want));
    ++g_failures;
  } else {
    std::printf("PASS %s\n", name);
  }
}

void test_outside_drain_does_not_count() {
  slate::paint_drain::reset_counts();
  expect_true("outside: not in_drain", !slate::paint_drain::in_drain());
  slate::paint_drain::note_local_paint();
  expect_eq_u32("outside: count stays 0", slate::paint_drain::local_paint_count(),
                0u);
}

void test_scope_counts_local_paint() {
  slate::paint_drain::reset_counts();
  {
    slate::paint_drain::Scope scope;
    expect_true("scope: in_drain", slate::paint_drain::in_drain());
    slate::paint_drain::note_local_paint();
    slate::paint_drain::note_local_paint();
  }
  expect_true("after scope: not in_drain", !slate::paint_drain::in_drain());
  expect_eq_u32("scope: counted 2", slate::paint_drain::local_paint_count(), 2u);
}

void test_drain_one_wraps_scope() {
  slate::paint_drain::reset_counts();
  ble::AppInbox inbox;
  const std::uint8_t payload[] = {0x01, 0x02};
  expect_true("push ok", inbox.try_push(1u, payload, sizeof(payload)));
  const bool delivered = inbox.drain_one([](std::uint8_t, const std::uint8_t*,
                                            std::size_t) {
    expect_true("callback: in_drain", slate::paint_drain::in_drain());
    slate::paint_drain::note_local_paint();
  });
  expect_true("delivered", delivered);
  expect_true("after drain: not in_drain", !slate::paint_drain::in_drain());
  expect_eq_u32("drain_one counted paint", slate::paint_drain::local_paint_count(),
                1u);
}

}  // namespace

int main() {
  test_outside_drain_does_not_count();
  test_scope_counts_local_paint();
  test_drain_one_wraps_scope();

  if (g_failures != 0) {
    std::printf("%d failure(s)\n", g_failures);
    return 1;
  }
  std::printf("all paint_drain_guard tests passed\n");
  return 0;
}
