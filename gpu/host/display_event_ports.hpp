// SPDX-License-Identifier: GPL-3.0-or-later

// Shared-event ports owned by the host. Callers hold Host::lock_ for every access, including
// reads, and keep no pointer or reference after unlocking. Only this registry changes
// display_obj: its reverse index routes a display signal without scanning unrelated ports.
#pragma once

#include <cstddef>
#include <cstdint>
#include <map>
#include <unordered_map>

class DisplayEventPorts {
 public:
  struct Port {
    bool exporting = false;
    bool exported = false;
    uint64_t display_obj = 0;
    uint64_t value = 0;
  };

  DisplayEventPorts() = default;
  DisplayEventPorts(const DisplayEventPorts&) = delete;
  DisplayEventPorts& operator=(const DisplayEventPorts&) = delete;
  DisplayEventPorts(DisplayEventPorts&&) = delete;
  DisplayEventPorts& operator=(DisplayEventPorts&&) = delete;

  bool create(uint64_t name) { return name && ports_.emplace(name, Port{}).second; }

  Port* find(uint64_t name) {
    auto it = ports_.find(name);
    return it == ports_.end() ? nullptr : &it->second;
  }

  const Port* find(uint64_t name) const {
    auto it = ports_.find(name);
    return it == ports_.end() ? nullptr : &it->second;
  }

  const std::map<uint64_t, Port>& entries() const { return ports_; }
  size_t size() const { return ports_.size(); }

  // Remove the reverse route before freeing its stable map node. `removed`, where given,
  // receives the old port's state so the caller can destroy/unname it after unlocking.
  bool erase(uint64_t name, Port* removed = nullptr) {
    auto it = ports_.find(name);
    if (it == ports_.end()) return false;
    if (it->second.display_obj) display_.erase(it->second.display_obj);
    if (removed) *removed = it->second;
    ports_.erase(it);
    return true;
  }

  // Publish the binding before posting the import: its listen queue can signal it before
  // the import reply is handled. Every display object belongs to at most one live port.
  bool bind_display(uint64_t name, uint64_t obj) {
    Port* port = find(name);
    if (!obj || !port || !port->exported || port->display_obj) return false;
    if (!display_.emplace(obj, port).second) return false;
    port->display_obj = obj;
    return true;
  }

  // Complete only this import, leaving a newer binding untouched. Neither the import's
  // initial value nor a failed import rolls back a value learned from an early signal.
  bool finish_display(uint64_t name, uint64_t obj, bool success, uint64_t value) {
    Port* port = find(name);
    if (!obj || !port || port->display_obj != obj) return false;
    if (!success) {
      display_.erase(obj);
      port->display_obj = 0;
    } else if (port->value < value) {
      port->value = value;
    }
    return true;
  }

  // True only when a live display object's value advanced. Unknown, erased, equal and
  // regressed notifications do not wake event waiters.
  bool advance_display(uint64_t obj, uint64_t value) {
    auto it = display_.find(obj);
    if (it == display_.end() || it->second->value >= value) return false;
    it->second->value = value;
    return true;
  }

 private:
  std::map<uint64_t, Port> ports_;  // stable nodes for the reverse index
  std::unordered_map<uint64_t, Port*> display_;
};
