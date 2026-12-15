// SPDX-License-Identifier: GPL-3.0-or-later

// The completion service's two single-consumer rings. A producer publishes whole, aligned
// records, and requests an interrupt by exchanging an armed bit after publishing. When a
// consumer finds no more work, it must arm, fence, and look again before waiting for an IRQ.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <limits>

namespace completion_service {

struct Header {
  uint32_t type = 0;
  uint32_t size = 0;
};

enum class Fault { kOverrun, kInvalidSize };

constexpr size_t kBatchRecords = 8;
constexpr size_t kUnlimitedRecords = std::numeric_limits<size_t>::max();

// Ring supplies capacity(), producer(), read(offset, destination, size), publish_consumer()
// and arm(). Snapshot copies everything the handler needs before the consumer frees those
// bytes for reuse. Padding counts against the budget too. Return true only when records
// remain; a budget ending never requires another interrupt to continue the service.
template <typename Ring, typename Snapshot, typename Handle, typename Broken>
bool drain(Ring& ring, uint64_t& consumed, size_t budget, Snapshot snapshot, Handle handle,
           Broken broken) {
  size_t taken = 0;
  for (;;) {
    const uint64_t produced = ring.producer();
    if (produced - consumed > ring.capacity()) {
      broken(Fault::kOverrun, Header{});
      return false;
    }
    while (consumed != produced && taken < budget) {
      Header h;
      const uint64_t offset = consumed % ring.capacity();
      if (produced - consumed < sizeof h || ring.capacity() - offset < sizeof h) {
        broken(Fault::kInvalidSize, h);
        return false;
      }
      ring.read(offset, &h, sizeof h);
      if (h.size < sizeof h || h.size % 8 || h.size > ring.capacity() - offset ||
          h.size > produced - consumed) {
        broken(Fault::kInvalidSize, h);
        return false;
      }
      auto value = snapshot(h, offset);
      consumed += h.size;
      ring.publish_consumer(consumed);
      ++taken;
      handle(h, value);
    }
    if (consumed != produced) return true;
    ring.arm();
    std::atomic_thread_fence(std::memory_order_seq_cst);
    if (ring.producer() == consumed) return false;
    if (taken == budget) return true;
  }
}

// Every busy round services display signals, control answers and client queue wakeups.
// Both drains must run even when the first reports more work. The caller continues without
// sleeping whenever either returns true. The old order remains available for device A/B.
template <typename Control, typename Display, typename Queues>
bool round(bool fair, Control control, Display display, Queues queues) {
  bool control_pending, display_pending;
  if (fair) {
    display_pending = display(kBatchRecords);
    control_pending = control(kBatchRecords);
  } else {
    control_pending = control(kUnlimitedRecords);
    display_pending = display(kUnlimitedRecords);
  }
  queues();
  return control_pending || display_pending;
}

}  // namespace completion_service
