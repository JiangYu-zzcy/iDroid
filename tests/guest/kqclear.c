// SPDX-License-Identifier: GPL-3.0-or-later
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <unistd.h>

struct race {
  int fd, replacement, use_dup3;
  atomic_int go;
};

// Puts the replacement under the racing number once, as soon as the main thread starts
// registering on it.
static void *replace_fd(void *arg) {
  struct race *r = arg;
  while (!atomic_load_explicit(&r->go, memory_order_acquire)) {
  }
  if (r->use_dup3) assert(dup3(r->replacement, r->fd, O_CLOEXEC) == r->fd);
  else assert(dup2(r->replacement, r->fd) == r->fd);
  return NULL;
}

int main(void) {
  int s[2], q = kqueue();
  assert(q >= 0 && socketpair(AF_UNIX, SOCK_STREAM, 0, s) == 0);
  struct kevent change, event;
  struct timespec wait = {1, 0}, quiet = {0, 50000000};
  EV_SET(&change, s[0], EVFILT_WRITE, EV_ADD | EV_CLEAR, 0, 0, NULL);
  assert(kevent(q, &change, 1, &event, 1, &wait) == 1);
  assert(!(event.flags & EV_ERROR) && event.ident == s[0] && event.filter == EVFILT_WRITE);
  EV_SET(&change, s[0], EVFILT_READ, EV_ADD | EV_CLEAR, 0, 0, NULL);
  assert(kevent(q, &change, 1, &event, 1, &quiet) == 0);
  for (int i = 0; i < 2; ++i) {
    char c;
    assert(write(s[1], "x", 1) == 1);
    assert(kevent(q, NULL, 0, &event, 1, &wait) == 1);
    assert(!(event.flags & EV_ERROR) && event.ident == s[0] && event.filter == EVFILT_READ);
    assert(kevent(q, NULL, 0, &event, 1, &quiet) == 0);
    assert(read(s[0], &c, 1) == 1);
  }
  // Replace the read watch's private duplicate. The watch must keep working,
  // and closing the queue must leave the guest's replacement alone.
  assert(dup2(s[1], 901) == 901);
  assert(write(s[1], "y", 1) == 1);
  assert(kevent(q, NULL, 0, &event, 1, &wait) == 1);
  assert(!(event.flags & EV_ERROR) && event.ident == s[0] && event.filter == EVFILT_READ);
  assert(dup2(s[1], 900) == 900);
  close(q);
  assert(fcntl(900, F_GETFD) >= 0);
  assert(fcntl(901, F_GETFD) >= 0);
  close(900);
  close(901);
  close(s[0]);
  close(s[1]);

  // Concurrent EVFILT_READ registration and descriptor replacement must not leak a watch
  // on the replaced socket. Each round races dup2 or dup3 onto a descriptor number never
  // watched before (below kEdgeFdMin, 900), so the first registration on it is the one
  // racing fd_closed. The replacement's peer stays open and idle, so a watch on the new
  // socket reports nothing; the old socket's peer stays open too, so a byte written to it
  // reports only through a watch the race left on the old socket. That is checked before
  // any other close or dup2 on the number could clean such a watch up.
  signal(SIGPIPE, SIG_IGN);  // with no watch holding it, the old socket is gone
  int tq = kqueue();
  assert(tq >= 0);
  assert(fcntl(799, F_GETFD) < 0);
  EV_SET(&change, 799, EVFILT_READ, EV_ADD | EV_CLEAR, 0, 0, NULL);
  assert(kevent(tq, &change, 1, NULL, 0, NULL) == -1 && errno == EBADF);
  struct kevent64_s change64 = {.ident = 799, .filter = EVFILT_READ, .flags = EV_ADD | EV_CLEAR};
  assert(kevent64(tq, &change64, 1, NULL, 0, 0, NULL) == -1 && errno == EBADF);
  int sp[2];
  for (int round = 0; round < 64; ++round) {
    int old_sp[2], new_sp[2];
    struct race r = {.fd = 700 + round, .use_dup3 = round % 2};
    assert(fcntl(r.fd, F_GETFD) < 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, old_sp) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, new_sp) == 0);
    assert(dup2(old_sp[0], r.fd) == r.fd);
    close(old_sp[0]);
    r.replacement = new_sp[0];
    pthread_t th;
    assert(pthread_create(&th, NULL, replace_fd, &r) == 0);
    atomic_store_explicit(&r.go, 1, memory_order_release);
    for (int i = 0; i < 4; ++i) {
      EV_SET(&change, r.fd, EVFILT_READ, EV_ADD | EV_CLEAR, 0, 0, NULL);
      int result = kevent(tq, &change, 1, NULL, 0, NULL);
      assert(result == 0 || (result == -1 && errno == EBADF));
    }
    pthread_join(th, NULL);
    (void)write(old_sp[1], "w", 1);
    assert(kevent(tq, NULL, 0, &event, 1, &quiet) == 0);

    // Replacing the descriptor again drops every watch on it: nothing is left to delete.
    // With EV_RECEIPT the error comes back as an event.
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sp) == 0);
    assert(dup2(sp[0], r.fd) == r.fd);
    EV_SET(&change, r.fd, EVFILT_READ, EV_DELETE | EV_RECEIPT, 0, 0, NULL);
    assert(kevent(tq, &change, 1, &event, 1, &quiet) == 1);
    assert((event.flags & EV_ERROR) && event.ident == (uintptr_t)r.fd && event.data == ENOENT);
    close(r.fd);
    close(sp[0]);
    close(sp[1]);
    close(old_sp[1]);
    close(new_sp[0]);
    close(new_sp[1]);
  }
  assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sp) == 0);
  assert(write(sp[1], "z", 1) == 1);
  EV_SET(&change, sp[0], EVFILT_READ, EV_ADD | EV_ONESHOT, 0, 0, NULL);
  assert(kevent(tq, &change, 1, &event, 1, &wait) == 1);
  assert(!(event.flags & EV_ERROR) && event.ident == sp[0]);
  close(sp[0]);
  close(sp[1]);

  // Arming a short EVFILT_TIMER after a long one must wake promptly.
  EV_SET(&change, 1, EVFILT_TIMER, EV_ADD | EV_ONESHOT, 0, 60000, NULL);
  assert(kevent(tq, &change, 1, NULL, 0, NULL) == 0);
  EV_SET(&change, 2, EVFILT_TIMER, EV_ADD | EV_ONESHOT, 0, 20, NULL);
  assert(kevent(tq, &change, 1, &event, 1, &wait) == 1);
  assert(!(event.flags & EV_ERROR) && event.ident == 2);
  close(tq);

  puts("done");
}
