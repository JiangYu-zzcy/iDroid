// SPDX-License-Identifier: GPL-3.0-or-later

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

#include "../../gpu/host/completion_service.hpp"

namespace {

struct FakeRing {
  static constexpr uint64_t kCapacity = 256;
  std::array<uint8_t, kCapacity> bytes{};
  uint64_t produced = 0;
  uint64_t published = 0;
  int arms = 0;
  std::function<void(FakeRing&)> on_arm;

  uint64_t capacity() const { return kCapacity; }
  uint64_t producer() const { return produced; }
  void read(uint64_t offset, void* destination, size_t size) const {
    std::memcpy(destination, bytes.data() + offset, size);
  }
  void publish_consumer(uint64_t consumed) { published = consumed; }
  void arm() {
    ++arms;
    if (on_arm) {
      std::function<void(FakeRing&)> callback;
      callback.swap(on_arm);  // leave on_arm empty on every standard library
      callback(*this);
    }
  }

  void append(uint32_t type, uint32_t size = 8) {
    if (size < sizeof(completion_service::Header) || size % 8 ||
        size > kCapacity - produced % kCapacity)
      std::abort();
    completion_service::Header header{type, size};
    std::memcpy(bytes.data() + produced % kCapacity, &header, sizeof header);
    for (uint32_t i = sizeof header; i < size; ++i)
      bytes[(produced + i) % kCapacity] = static_cast<uint8_t>(type + i);
    produced += size;
  }
};

int failures;

void check(bool ok, const char* description) {
  std::printf("%s %s\n", ok ? "ok" : "FAIL", description);
  failures += !ok;
}

bool drain_many(FakeRing& ring, uint64_t& consumed, size_t budget, std::vector<uint32_t>& handled) {
  return completion_service::drain(
      ring, consumed, budget,
      [](completion_service::Header h, uint64_t) { return h.type; },
      [&handled](completion_service::Header h, uint32_t type) {
        if (h.type == type) handled.push_back(type);
      },
      [](completion_service::Fault, completion_service::Header) { std::abort(); });
}

void test_budget_keeps_servicing_without_irq() {
  FakeRing ring;
  for (uint32_t i = 1; i <= 19; ++i) ring.append(i);
  uint64_t consumed = 0;
  std::vector<uint32_t> handled;
  bool pending = drain_many(ring, consumed, 8, handled);
  check(pending && consumed == 64 && handled.size() == 8 && handled.back() == 8,
        "the record budget returns pending work after eight records");
  pending = drain_many(ring, consumed, 8, handled);
  check(pending && consumed == 128 && handled.size() == 16 && handled.back() == 16,
        "a pending ring advances in another bounded batch without waiting for an IRQ");
  pending = drain_many(ring, consumed, 8, handled);
  check(!pending && consumed == 152 && handled.size() == 19 && handled.back() == 19,
        "the final partial batch drains and arms the ring");
  check(ring.published == ring.produced && ring.arms == 1,
        "consumer publication and arm happen after the final record");
}

void test_wrap_and_padding_records() {
  FakeRing ring;
  ring.produced = ring.published = FakeRing::kCapacity - 8;
  ring.append(0, 8);   // padding record at the end of the data area
  ring.append(42, 16); // next record wraps exactly to offset zero
  uint64_t consumed = FakeRing::kCapacity - 8;
  std::vector<uint32_t> handled;
  bool pending = drain_many(ring, consumed, 1, handled);
  check(pending && consumed == FakeRing::kCapacity && handled == std::vector<uint32_t>{0},
        "padding counts against the bounded batch");
  pending = drain_many(ring, consumed, 8, handled);
  check(!pending && consumed == FakeRing::kCapacity + 16 && handled == std::vector<uint32_t>({0, 42}),
        "records after wrap are copied from offset zero");
}

void test_record_survives_immediate_reuse() {
  FakeRing ring;
  for (uint32_t i = 1; i <= FakeRing::kCapacity / 8; ++i) ring.append(i);
  uint64_t consumed = 0;
  std::vector<uint32_t> handled;
  bool stable = true;
  const bool pending = completion_service::drain(
      ring, consumed, 8,
      [&ring](completion_service::Header, uint64_t offset) {
        completion_service::Header copied;
        ring.read(offset, &copied, sizeof copied);
        return copied.type;
      },
      [&ring, &stable, &handled](completion_service::Header h, uint32_t copied) {
        // A producer may overwrite the released bytes as soon as consumer is published.
        stable &= ring.published >= static_cast<uint64_t>(h.type) * 8 && copied == h.type;
        ring.append(h.type + 1000);
        handled.push_back(copied);
      },
      [](completion_service::Fault, completion_service::Header) { std::abort(); });
  check(pending && stable && handled == std::vector<uint32_t>({1, 2, 3, 4, 5, 6, 7, 8}),
        "handlers retain a stable snapshot after freed ring bytes are reused");
}

void test_both_floods_keep_client_queue_progress() {
  FakeRing control, display;
  control.append(1);
  display.append(1);
  uint64_t control_consumed = 0, display_consumed = 0;
  uint32_t controls = 0, displays = 0, queue_scans = 0;
  auto flood = [](FakeRing& ring, uint64_t& consumed, size_t budget, uint32_t& count) {
    return completion_service::drain(
        ring, consumed, budget,
        [](completion_service::Header h, uint64_t) { return h.type; },
        [&ring, &count](completion_service::Header, uint32_t type) {
          ++count;
          ring.append(type + 1); // the ring never becomes empty, and no IRQ is needed
        },
        [](completion_service::Fault, completion_service::Header) { std::abort(); });
  };
  bool always_pending = true, bounded = true;
  for (uint32_t i = 1; i <= 10000; ++i) {
    always_pending &= completion_service::round(
        true,
        [&](size_t budget) { return flood(control, control_consumed, budget, controls); },
        [&](size_t budget) { return flood(display, display_consumed, budget, displays); },
        [&] {
          ++queue_scans;
          bounded &= controls == queue_scans * completion_service::kBatchRecords &&
                     displays == queue_scans * completion_service::kBatchRecords;
        });
  }
  check(always_pending && bounded && queue_scans == 10000,
        "simultaneous endless control and display floods still scan client queues every round");
  check(controls == 80000 && displays == 80000,
        "neither completion ring starves while the other stays continuously busy");
}

void test_arm_race_at_exact_budget() {
  FakeRing ring;
  for (uint32_t i = 1; i <= 8; ++i) ring.append(i);
  ring.on_arm = [](FakeRing& r) { r.append(9); };
  uint64_t consumed = 0;
  std::vector<uint32_t> handled;
  bool pending = drain_many(ring, consumed, 8, handled);
  check(pending && consumed == 64 && handled.back() == 8,
        "a publication at the budget's final arm returns pending instead of sleeping");
  pending = drain_many(ring, consumed, 8, handled);
  check(!pending && consumed == 72 && handled.back() == 9,
        "the raced record is serviced by the next round without a new IRQ");
}

void test_counter_overflow() {
  FakeRing ring;
  ring.produced = ring.published = UINT64_MAX - 7;
  uint64_t consumed = ring.produced;
  ring.append(0);
  ring.append(42, 16);
  std::vector<uint32_t> handled;
  bool pending = drain_many(ring, consumed, 8, handled);
  check(!pending && consumed == 16 && handled == std::vector<uint32_t>({0, 42}),
        "unsigned producer and consumer counters can wrap without losing records");
}

void test_arm_recheck_closes_lost_wakeup_window() {
  FakeRing ring;
  ring.on_arm = [](FakeRing& r) { r.append(77); };
  uint64_t consumed = 0;
  std::vector<uint32_t> handled;
  drain_many(ring, consumed, 8, handled);
  check(consumed == 8 && handled == std::vector<uint32_t>{77},
        "a record published between arm and recheck is consumed immediately");
  check(ring.arms == 2, "the ring is rearmed after the raced record");
}

void test_every_round_scans_all_work_classes() {
  std::vector<int> order;
  size_t control_budget = 0, display_budget = 0;
  bool pending = completion_service::round(
      true,
      [&order, &control_budget](size_t budget) {
        order.push_back(2);
        control_budget = budget;
        return true;
      },
      [&order, &display_budget](size_t budget) {
        order.push_back(1);
        display_budget = budget;
        return true;
      },
      [&order] { order.push_back(3); });
  check(pending && order == std::vector<int>({1, 2, 3}),
        "a round scans display, control and client queues while both rings stay busy");
  check(control_budget == completion_service::kBatchRecords &&
            display_budget == completion_service::kBatchRecords,
        "both rings have a fixed per-round record budget");
  order.clear();
  completion_service::round(
      false,
      [&order, &control_budget](size_t budget) {
        order.push_back(1);
        control_budget = budget;
        return false;
      },
      [&order, &display_budget](size_t budget) {
        order.push_back(2);
        display_budget = budget;
        return false;
      },
      [&order] { order.push_back(3); });
  check(order == std::vector<int>({1, 2, 3}) &&
            control_budget == completion_service::kUnlimitedRecords &&
            display_budget == completion_service::kUnlimitedRecords,
        "the A/B switch preserves control-first unbounded ring draining");
}

void test_corrupt_record_is_rejected() {
  bool all_rejected = true;
  for (uint32_t size : {0, 7, 9, 16, 264}) {
    FakeRing ring;
    completion_service::Header h{1, size};
    std::memcpy(ring.bytes.data(), &h, sizeof h);
    ring.produced = 8;
    uint64_t consumed = 0;
    bool failed = false, handled = false;
    bool pending = completion_service::drain(
        ring, consumed, 8,
        [](completion_service::Header, uint64_t) { return 0; },
        [&handled](completion_service::Header, int) { handled = true; },
        [&failed](completion_service::Fault fault, completion_service::Header) {
          failed = fault == completion_service::Fault::kInvalidSize;
        });
    all_rejected &= failed && !pending && !handled && consumed == 0 && ring.published == 0;
  }
  check(all_rejected, "invalid, unaligned and partially published records fail before publication");
  FakeRing ring;
  ring.produced = FakeRing::kCapacity + 8;
  uint64_t consumed = 0;
  bool failed = false;
  completion_service::drain(
      ring, consumed, 8, [](completion_service::Header, uint64_t) { return 0; },
      [](completion_service::Header, int) {},
      [&failed](completion_service::Fault fault, completion_service::Header) {
        failed = fault == completion_service::Fault::kOverrun;
      });
  check(failed && consumed == 0, "a producer overrun is rejected before reading overwritten bytes");
}

// A real concurrent producer uses the wire's publish -> exchange(armed) IRQ protocol.
// Ring payload bytes have no atomics: correct publication and reuse must protect them.
struct ConcurrentRing {
  static constexpr uint64_t kCapacity = 4096;
  static constexpr uint32_t kRecordSize = 24;
  std::array<uint8_t, kCapacity> bytes{};
  std::atomic<uint64_t> produced{0}, published{0};
  std::atomic<uint32_t> armed{1};
  std::mutex irq_mutex;
  std::condition_variable changed;
  uint64_t raised = 0;

  uint64_t capacity() const { return kCapacity; }
  uint64_t producer() const { return produced.load(); }
  void read(uint64_t offset, void* destination, size_t size) const {
    std::memcpy(destination, bytes.data() + offset, size);
  }
  void publish_consumer(uint64_t consumed) { published.store(consumed); }
  void arm() { armed.store(1); }

  void push(uint64_t sequence) {
    const uint64_t at = produced.load();
    const uint64_t left = kCapacity - at % kCapacity;
    const uint64_t pad = left < kRecordSize ? left : 0;
    while (kCapacity - (at - published.load()) < pad + kRecordSize) std::this_thread::yield();
    if (pad) {
      const completion_service::Header h{0, static_cast<uint32_t>(pad)};
      std::memcpy(bytes.data() + at % kCapacity, &h, sizeof h);
    }
    struct Record {
      completion_service::Header header;
      uint64_t sequence;
      uint64_t checksum;
    } record{{1, kRecordSize}, sequence, sequence ^ 0xaabbccddeeff0011ull};
    static_assert(sizeof record == kRecordSize);
    std::memcpy(bytes.data() + (at + pad) % kCapacity, &record, sizeof record);
    produced.store(at + pad + kRecordSize);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    if (armed.exchange(0)) {
      std::lock_guard<std::mutex> hold(irq_mutex);
      ++raised;
      changed.notify_one();
    }
  }
};

void test_concurrent_ring() {
  ConcurrentRing ring;
  constexpr uint64_t kRecords = 250000;
  std::atomic<bool> producer_done{false};
  std::thread producer([&] {
    for (uint64_t i = 1; i <= kRecords; ++i) ring.push(i);
    producer_done.store(true);
  });
  uint64_t consumed = 0, serviced = 0, records = 0, pending_rounds = 0;
  bool valid = true, timed_out = false;
  const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
  for (;;) {
    {
      std::unique_lock<std::mutex> hold(ring.irq_mutex);
      if (!ring.changed.wait_until(hold, deadline, [&] { return ring.raised != serviced; })) {
        timed_out = true;
        break;
      }
      serviced = ring.raised;
    }
    bool pending;
    do {
      pending = completion_service::drain(
          ring, consumed, 8,
          [&ring](completion_service::Header h, uint64_t offset) {
            std::array<uint64_t, 2> payload{};
            if (h.type == 1) ring.read(offset + sizeof h, payload.data(), sizeof payload);
            return payload;
          },
          [&](completion_service::Header h, const std::array<uint64_t, 2>& payload) {
            if (h.type == 0) return;
            ++records;
            valid &= h.size == ConcurrentRing::kRecordSize && payload[0] == records &&
                     payload[1] == (payload[0] ^ 0xaabbccddeeff0011ull);
          },
          [&valid](completion_service::Fault, completion_service::Header) { valid = false; });
      pending_rounds += pending;
      if (std::chrono::steady_clock::now() >= deadline) {
        timed_out = true;
        break;
      }
    } while (pending);
    if (timed_out || records == kRecords) break;
  }
  // A failing wake test must not leave a full ring's producer blocked forever.
  if (timed_out) {
    while (!producer_done.load()) {
      ring.published.store(ring.producer());
      std::this_thread::yield();
    }
  }
  producer.join();
  check(!timed_out && valid && records == kRecords && consumed == ring.producer(),
        "250000 concurrent publications preserve order and payloads across wrap and IRQ coalescing");
  check(!timed_out && pending_rounds > 0,
        "busy concurrent batches continue without waiting for another interrupt");
}

}  // namespace

int main() {
  test_budget_keeps_servicing_without_irq();
  test_wrap_and_padding_records();
  test_record_survives_immediate_reuse();
  test_both_floods_keep_client_queue_progress();
  test_arm_race_at_exact_budget();
  test_counter_overflow();
  test_arm_recheck_closes_lost_wakeup_window();
  test_every_round_scans_all_work_classes();
  test_corrupt_record_is_rejected();
  test_concurrent_ring();
  std::printf("%s: %d failure(s)\n", failures ? "FAILED" : "done", failures);
  return failures ? 1 : 0;
}
