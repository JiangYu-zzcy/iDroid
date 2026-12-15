// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-hostd: the host bridges that live in iOS's userland, one daemon for all of them.
// Each bridge is a module in its own file here, which registers itself (IDHOST_MODULE) and
// is started on the daemon's queue. Modules and the app talk through small files in
// kIDHostDir in the root, which is a directory of the app's on the Android side:
//   iOS to Android: the module writes a file (idhost_write: beside it, then renamed), and
//     the app (HostBridge.java) sees it at once (inotify);
//   Android to iOS: the app writes a file the same way, and the module looks at it
//     (idhost_watch: a few times a second at most, only when it changed).
// Each file is one line of text whose first word is its format's version.
#pragma once
#import <Foundation/Foundation.h>
#include <stdbool.h>
#include <stddef.h>

#define kIDHostDir "/private/var/idroid"

typedef struct {
  const char* name;
  void (*start)(dispatch_queue_t queue);
} IDHostModule;

void idhost_register(const IDHostModule* module);

// Registers `start` as module `name`, before main runs.
#define IDHOST_MODULE(name, start_fn)                                    \
  __attribute__((constructor)) static void idhost_register_##name(void) { \
    static const IDHostModule m = {#name, start_fn};                      \
    idhost_register(&m);                                                 \
  }

// Says something in the daemon's log (stderr: kIDHostDir/hostd.log), prefixed with the module's name.
void idhost_log(const char* module, const char* format, ...) __attribute__((format(printf, 2, 3)));

// Replaces kIDHostDir/name with `text` whole. false (and errno) if it cannot.
bool idhost_write(const char* name, const char* text);

// The same with `size` bytes that need not be text.
bool idhost_write_bytes(const char* name, const void* bytes, size_t size);

// kIDHostDir/name into `buf` (NUL-terminated, at most size - 1 bytes). false if there is none.
bool idhost_read(const char* name, char* buf, size_t size);

// Calls `changed` on `queue` with kIDHostDir/name's text when the file appears or changes
// (by its modification time and size), looking every `interval` seconds; at once for a
// file already there.
void idhost_watch(dispatch_queue_t queue, const char* name, double interval, void (^changed)(const char* text));

// Whether `text`, read from kIDHostDir/name, differs from what idhost_applied last recorded
// for it (kIDHostDir/name.applied, kept across the daemon's runs): a setting the app wrote
// that was already applied is not applied again after a restart, so what the user chose in
// iOS since stays.
bool idhost_is_new(const char* name, const char* text);
// Records `text` as applied for kIDHostDir/name.
void idhost_applied(const char* name, const char* text);

// Calls `tick` on `queue` every `interval` seconds, the first time at once.
void idhost_every(dispatch_queue_t queue, double interval, void (^tick)(void));

// A private framework of the firmware, loaded by name ("BackBoardServices"); NULL, said in
// the log, if the firmware has none.
void* idhost_framework(const char* module, const char* name);
