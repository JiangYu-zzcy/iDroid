// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstdint>

namespace idroid::avc {
inline constexpr unsigned kAvc = 1, kHevc = 2;
// Reject the old unqualified acknowledgement (1) on a mixed-version reattach.
constexpr bool admitted(uint8_t reply, unsigned codec) {
  return (reply & ~(kAvc | kHevc)) == 0x80 && (reply & codec);
}
inline unsigned requested = 0;
inline std::atomic<unsigned> registered{0};
inline constexpr char kService[] = "/usr/libexec/videocodecd";
inline constexpr char kDevice[] = "/dev/idroid-avc";
inline constexpr char kHevcDevice[] = "/dev/idroid-hevc";

// iPhone14,7 24B156. VTRegisterVideoDecoderWithInfo and dlsym are guest exports.
// The avc1 and hvc1 factories are registration arguments observed on this cache. Never
// assume the same entry points or decoder ABI on another release or device.
inline constexpr uint64_t kCacheFingerprint = 0x8f9fb4f80a791a26ull;  // FNV-1a of the release cache UUID
inline constexpr uintptr_t kRegistration = 0x18e93db08;
inline constexpr uintptr_t kFactory = 0x245fc5234;
inline constexpr uintptr_t kHevcFactory = 0x246181c98;
inline constexpr uintptr_t kResolve = 0x18046058c;

// Called in guest context, with the VideoToolbox decoder factory ABI.
int create(unsigned codec, void* allocator, void** decoder);
int create_hevc(unsigned codec, void* allocator, void** decoder);
}  // namespace idroid::avc
