// SPDX-License-Identifier: GPL-3.0-or-later

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <mutex>
#include <thread>

#include "../../gpu/host/deferred_answer_wait.hpp"

namespace {

int failures;

void check(bool ok, const char* what) {
  std::printf("%s %s\n", ok ? "ok" : "FAIL", what);
  failures += !ok;
}

void test_answer_wakes_waiter() {
  std::mutex lock;
  std::condition_variable changed;
  bool answered = false;
  bool result = false;
  std::atomic<unsigned> peer_checks{0};
  std::thread waiter([&] {
    std::unique_lock<std::mutex> hold(lock);
    result = deferred_answers::wait_for_answer(
        changed, hold, std::chrono::milliseconds(100), [&] { return answered; }, [&] {
          peer_checks.fetch_add(1, std::memory_order_relaxed);
          return false;
        });
  });
  std::this_thread::sleep_for(std::chrono::milliseconds(5));
  {
    std::lock_guard<std::mutex> hold(lock);
    answered = true;
  }
  changed.notify_all();
  waiter.join();
  check(result && peer_checks.load(std::memory_order_relaxed) == 0,
        "an answer notification ends the wait without probing the peer");
}

void test_peer_close_ends_wait() {
  std::mutex lock;
  std::condition_variable changed;
  std::unique_lock<std::mutex> hold(lock);
  unsigned peer_checks = 0;
  const bool result = deferred_answers::wait_for_answer(
      changed, hold, std::chrono::milliseconds(1), [] { return false; }, [&] {
        ++peer_checks;
        return true;
      });
  check(!result && peer_checks == 1 && hold.owns_lock(),
        "a disconnected peer ends the wait and restores the caller's lock");
}

void test_answer_racing_peer_probe_is_not_lost() {
  std::mutex lock;
  std::condition_variable changed;
  bool answered = false;
  std::unique_lock<std::mutex> hold(lock);
  unsigned peer_checks = 0;
  const bool result = deferred_answers::wait_for_answer(
      changed, hold, std::chrono::milliseconds(1), [&] { return answered; }, [&] {
        ++peer_checks;
        std::lock_guard<std::mutex> update(lock);
        answered = true;
        changed.notify_all();
        return false;
      });
  check(result && answered && peer_checks == 1 && hold.owns_lock(),
        "an answer published during the unlocked peer probe is seen on predicate recheck");
}

}  // namespace

int main() {
  test_answer_wakes_waiter();
  test_peer_close_ends_wait();
  test_answer_racing_peer_probe_is_not_lost();
  std::printf("%s: %d failure(s)\n", failures ? "FAILED" : "done", failures);
  return failures ? 1 : 0;
}
