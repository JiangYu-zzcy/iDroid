// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of a path's trailing slash: XNU's namei takes it as a requirement that the
// last component is a directory (REQUIREDIR), so a file is ENOTDIR, a name that is not
// there ENOENT, and a symbolic link is followed even by a call that would not follow its
// last component.
//   scripts/test-host.sh
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sys/stat.h>
#include <unistd.h>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures;

// Resolves path; it has to fail with want (0: succeed), into host_want when given.
static void expect(const char* path, int want, const char* host_want = nullptr,
                   bool follow = true) {
  char host[path::kMax];
  int e = path::resolve(path, follow, host);
  if (e != want) {
    fprintf(stderr, "FAIL %s: errno %d, want %d\n", path, e, want);
    ++failures;
  } else if (want == 0 && host_want && strcmp(host, host_want) != 0) {
    fprintf(stderr, "FAIL %s: host %s, want %s\n", path, host, host_want);
    ++failures;
  } else {
    printf("ok %s\n", path);
  }
}

int main() {
  char root[path::kMax], p[path::kMax], dir[path::kMax], file[path::kMax], link[path::kMax];
  snprintf(root, sizeof root, "/tmp/pathtrailtest.XXXXXX");
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  auto at = [&](const char* rel, char* out) { snprintf(out, path::kMax, "%s%s", root, rel); };
  at("/dir", p); mkdir(p, 0755);
  at("/dir/sub", p); mkdir(p, 0755);
  at("/dir/file", p); if (FILE* f = fopen(p, "w")) fclose(f);
  at("/linkdir", p); symlink("dir", p);
  at("/linkfile", p); symlink("dir/file", p);
  at("/dangling", p); symlink("nowhere", p);
  path::set_root(root);
  at("/dir", dir);
  at("/dir/file", file);
  at("/linkdir", link);

  // A slash after the name asks for a directory: the name is looked up as one...
  expect("/dir/", 0, dir);
  expect("/dir/", 0, dir, false);  // even when the caller would not follow a last link
  expect("/dir//", 0, dir);
  expect("/dir/./", 0, dir);
  expect("/dir/sub/../", 0, dir);
  expect("/", 0);
  // ... which a file is not, and a name that is not there is not there at all.
  expect("/dir/file/", darwin::ENOTDIR_);
  expect("/dir/file/", darwin::ENOTDIR_, nullptr, false);
  expect("/dir/file/.", darwin::ENOTDIR_);
  expect("/missing/", darwin::ENOENT_);
  // ... and a symbolic link is followed to what it names, however the call would take it.
  expect("/linkdir/", 0, dir);
  expect("/linkdir/", 0, dir, false);
  expect("/linkfile/", darwin::ENOTDIR_);
  expect("/dangling/", darwin::ENOENT_);
  // Without the slash, a non-following call addresses the link itself.
  expect("/linkdir", 0, link, false);
  // "/.nofollow/" forbids passing through a link, and the slash makes the last one a pass.
  expect("/.nofollow/linkdir/", darwin::ELOOP_);
  expect("/.nofollow/dir/", 0, dir);
  // The name alone is not the prefix: it is an ordinary component.
  char named[path::kMax];
  at("/.nofollow", named);
  expect("/.nofollow", 0, named);

  at("/dir/sub", p); rmdir(p);
  at("/dir/file", p); unlink(p);
  at("/linkdir", p); unlink(p);
  at("/linkfile", p); unlink(p);
  at("/dangling", p); unlink(p);
  at("/dir", p); rmdir(p);
  rmdir(root);

  if (failures) {
    fprintf(stderr, "%d failures\n", failures);
    return 1;
  }
  printf("pathtrailtest: all ok\n");
  return 0;
}
