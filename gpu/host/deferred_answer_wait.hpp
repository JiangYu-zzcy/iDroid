// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <chrono>
#include <condition_variable>

namespace deferred_answers {

// Waits for the requested answer or another terminal state. The peer check runs with `hold`
// unlocked; after it returns, the predicate is checked again to cover an answer or close that
// raced with the socket probe. False means the peer connection has gone away.
template <typename Lock, typename Ready, typename PeerGone>
bool wait_for_answer(std::condition_variable& changed, Lock& hold, std::chrono::milliseconds interval,
                     Ready ready, PeerGone peer_gone) {
  while (!ready()) {
    if (changed.wait_for(hold, interval, ready)) break;
    hold.unlock();
    const bool gone = peer_gone();
    hold.lock();
    if (gone) return false;
  }
  return true;
}

}  // namespace deferred_answers
