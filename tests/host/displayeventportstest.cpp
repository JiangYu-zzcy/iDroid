// SPDX-License-Identifier: GPL-3.0-or-later

// Display-event ownership, early import signals and stale completion routing. Native host
// test: no Vulkan, Android service or device is needed.
#include <array>
#include <cstdint>
#include <cstdio>
#include <map>
#include <random>
#include <type_traits>
#include <vector>

#include "../../gpu/host/display_event_ports.hpp"

namespace {

int failures;

void check(bool ok, const char* what) {
  std::printf("%s %s\n", ok ? "ok" : "FAIL", what);
  failures += !ok;
}

bool same(const DisplayEventPorts::Port& a, const DisplayEventPorts::Port& b) {
  return a.exporting == b.exporting && a.exported == b.exported &&
         a.display_obj == b.display_obj && a.value == b.value;
}

void test_port_ownership() {
  DisplayEventPorts ports;
  check(!ports.create(0) && ports.size() == 0, "zero is not a port name");
  check(ports.create(7) && ports.size() == 1 && !ports.find(8),
        "creating a port owns one default state and an unknown name finds none");
  auto* port = ports.find(7);
  port->exporting = true;
  port->value = 19;
  check(!ports.create(7) && ports.find(7) == port && port->exporting && port->value == 19,
        "a duplicate name preserves the existing state and node");
  const auto& view = ports;
  check(view.find(7) == port && !view.find(0) && view.entries().begin()->first == 7,
        "const lookup and entries expose the owned state");
  DisplayEventPorts::Port removed;
  check(!ports.erase(8, &removed) && ports.size() == 1 && ports.erase(7, &removed) &&
            removed.exporting && removed.value == 19 && ports.size() == 0,
        "erase returns the removed state without inserting unknown names");
}

void test_import_and_early_signals() {
  DisplayEventPorts ports;
  ports.create(1);
  auto* port = ports.find(1);
  check(!ports.bind_display(1, 11) && !ports.bind_display(2, 11),
        "an import requires an existing exported port");
  port->exported = true;
  check(!ports.bind_display(1, 0) && ports.bind_display(1, 11) &&
            !ports.bind_display(1, 12),
        "a port binds one nonzero display object at a time");
  check(ports.advance_display(11, 40) && port->value == 40 &&
            ports.finish_display(1, 11, true, 9) && port->value == 40,
        "a signal before the import reply is retained over a smaller initial value");
  check(ports.finish_display(1, 11, true, 50) && port->value == 50 &&
            !ports.advance_display(11, 50) && !ports.advance_display(11, 1) &&
            !ports.advance_display(0, 100) && !ports.advance_display(99, 100),
        "values advance monotonically and equal, regressed or unknown signals do nothing");
  ports.create(2);
  ports.find(2)->exported = true;
  check(!ports.bind_display(2, 11) && ports.find(2)->display_obj == 0 &&
            ports.advance_display(11, 60) && port->value == 60 && ports.find(2)->value == 0,
        "duplicate display objects cannot redirect an existing port's signals");
  check(ports.finish_display(1, 11, false, 1000) && port->display_obj == 0 &&
            port->value == 60 && !ports.advance_display(11, 1000),
        "an import refusal removes its route but keeps an early notification's value");
  check(ports.bind_display(1, 12) && !ports.finish_display(1, 11, false, 0) &&
            !ports.finish_display(1, 11, true, 1000) && port->display_obj == 12 &&
            port->value == 60 && ports.advance_display(12, 61),
        "a stale reply cannot remove or overwrite a newer binding");
  check(!ports.finish_display(1, 0, true, 1000) &&
            !ports.finish_display(99, 12, true, 1000) && ports.find(99) == nullptr,
        "zero and unknown import completions leave the registry untouched");
}

void test_unname_while_import_waits() {
  DisplayEventPorts ports;
  ports.create(3);
  ports.find(3)->exported = true;
  ports.bind_display(3, 31);
  ports.advance_display(31, 70);
  DisplayEventPorts::Port removed;
  check(ports.erase(3, &removed) && removed.display_obj == 31 && removed.value == 70 &&
            !ports.find(3) && !ports.advance_display(31, 71) &&
            !ports.finish_display(3, 31, true, 72),
        "unname during an import removes the port before a delayed signal or reply");
  ports.create(3);
  ports.find(3)->exported = true;
  ports.bind_display(3, 32);
  check(!ports.advance_display(31, 100) && !ports.finish_display(3, 31, false, 0) &&
            !ports.finish_display(3, 31, true, 100) && ports.find(3)->display_obj == 32 &&
            ports.find(3)->value == 0 && ports.advance_display(32, 1),
        "recreating a name cannot route the erased object's notification to its replacement");
  check(ports.create(4) && ports.bind_display(4, 31) == false,
        "a newly created unexported port still cannot bind a retired object");
  ports.find(4)->exported = true;
  check(ports.bind_display(4, 31) && ports.advance_display(31, 5) &&
            ports.find(4)->value == 5 && ports.find(3)->value == 1,
        "a retired object's number can be explicitly rebound to a different live port");
}

void test_index_growth_and_node_stability() {
  DisplayEventPorts ports;
  constexpr uint64_t kPorts = 8192;
  std::vector<DisplayEventPorts::Port*> nodes;
  nodes.reserve(kPorts);
  bool valid = true;
  for (uint64_t name = 1; name <= kPorts; ++name) {
    valid &= ports.create(name);
    auto* port = ports.find(name);
    nodes.push_back(port);
    port->exported = true;
    valid &= ports.bind_display(name, name + kPorts);
  }
  for (uint64_t name = 1; name <= kPorts; ++name) {
    valid &= ports.find(name) == nodes[name - 1];
    valid &= ports.advance_display(name + kPorts, name);
    valid &= nodes[name - 1]->value == name;
  }
  check(valid && ports.size() == kPorts,
        "map growth and reverse-index rehash preserve every bound port's node and route");
  for (uint64_t name = 1; name <= kPorts; name += 2) valid &= ports.erase(name);
  for (uint64_t name = 1; name <= kPorts; ++name) {
    const bool exists = name % 2 == 0;
    valid &= ports.advance_display(name + kPorts, name + 1) == exists;
    if (exists) valid &= ports.find(name) == nodes[name - 1];
  }
  check(valid && ports.size() == kPorts / 2,
        "erasing alternating nodes drops only their routes and preserves surviving pointers");
}

// A deliberately unindexed reference: route every signal by scanning every live port.
// It shares the required state shape, but has no pointer index or registry helpers.
struct Reference {
  std::map<uint64_t, DisplayEventPorts::Port> ports;

  bool create(uint64_t name) { return name && ports.emplace(name, DisplayEventPorts::Port{}).second; }

  bool erase(uint64_t name, DisplayEventPorts::Port* removed) {
    auto it = ports.find(name);
    if (it == ports.end()) return false;
    *removed = it->second;
    ports.erase(it);
    return true;
  }

  bool bind(uint64_t name, uint64_t obj) {
    auto it = ports.find(name);
    if (!obj || it == ports.end() || !it->second.exported || it->second.display_obj) return false;
    for (const auto& [unused, port] : ports)
      if (port.display_obj == obj) return false;
    it->second.display_obj = obj;
    return true;
  }

  bool finish(uint64_t name, uint64_t obj, bool success, uint64_t value) {
    auto it = ports.find(name);
    if (!obj || it == ports.end() || it->second.display_obj != obj) return false;
    if (!success)
      it->second.display_obj = 0;
    else if (it->second.value < value)
      it->second.value = value;
    return true;
  }

  bool advance(uint64_t obj, uint64_t value) {
    if (!obj) return false;
    for (auto& [unused, port] : ports) {
      if (port.display_obj == obj && port.value < value) {
        port.value = value;
        return true;
      }
    }
    return false;
  }
};

bool same(const DisplayEventPorts& indexed, const Reference& reference) {
  if (indexed.size() != reference.ports.size()) return false;
  auto a = indexed.entries().begin();
  auto b = reference.ports.begin();
  for (; b != reference.ports.end(); ++a, ++b)
    if (a->first != b->first || !same(a->second, b->second)) return false;
  return true;
}

void test_randomized_reference() {
  bool valid = true;
  for (uint32_t seed : {0u, 1u, 0x12345678u, 0xfeedbeefu}) {
    std::mt19937 random(seed);
    DisplayEventPorts indexed;
    Reference reference;
    for (uint32_t step = 0; step < 50000 && valid; ++step) {
      const uint64_t name = random() % 128;
      const uint64_t obj = random() % 192;
      const uint64_t value = random() % 1024;
      switch (random() % 7) {
        case 0:
          valid &= indexed.create(name) == reference.create(name);
          break;
        case 1: {
          auto* port = indexed.find(name);
          auto it = reference.ports.find(name);
          valid &= (port != nullptr) == (it != reference.ports.end());
          if (port) {
            port->exporting = (value % 2) != 0;
            port->exported = true;
            it->second.exporting = port->exporting;
            it->second.exported = true;
          }
          break;
        }
        case 2:
          valid &= indexed.bind_display(name, obj) == reference.bind(name, obj);
          break;
        case 3: {
          const bool success = value % 2 != 0;
          valid &= indexed.finish_display(name, obj, success, value) ==
                   reference.finish(name, obj, success, value);
          break;
        }
        case 4:
          valid &= indexed.advance_display(obj, value) == reference.advance(obj, value);
          break;
        case 5: {
          DisplayEventPorts::Port a, b;
          const bool erased = indexed.erase(name, &a);
          valid &= erased == reference.erase(name, &b);
          if (erased) valid &= same(a, b);
          break;
        }
        case 6: {
          // Finish an actual in-flight import often enough to exercise both outcomes,
          // followed by a signal that must be routed or rejected against that result.
          const auto* port = indexed.find(name);
          const uint64_t current = port ? port->display_obj : 0;
          const bool success = value % 2 != 0;
          valid &= indexed.finish_display(name, current, success, value) ==
                   reference.finish(name, current, success, value);
          valid &= indexed.advance_display(current, value + 1) ==
                   reference.advance(current, value + 1);
          break;
        }
      }
      valid &= same(indexed, reference);
      if (!valid) std::printf("random mismatch: seed %u step %u\n", seed, step);
    }
  }
  check(valid, "200000 seeded lifecycle operations match the linear-scan reference after every step");
}

static_assert(!std::is_copy_constructible_v<DisplayEventPorts>);
static_assert(!std::is_copy_assignable_v<DisplayEventPorts>);
static_assert(!std::is_move_constructible_v<DisplayEventPorts>);
static_assert(!std::is_move_assignable_v<DisplayEventPorts>);

}  // namespace

int main() {
  test_port_ownership();
  test_import_and_early_signals();
  test_unname_while_import_waits();
  test_index_growth_and_node_stability();
  test_randomized_reference();
  std::printf("%s: %d failure(s)\n", failures ? "FAILED" : "done", failures);
  return failures ? 1 : 0;
}
