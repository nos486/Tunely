/*
 * What tunely-netstack.c needs of Linux on a Mac: epoll on top of kqueue, and sockets that neither
 * block nor raise SIGPIPE. Only as much of epoll as the netstack uses.
 */
#ifndef TUNELY_KQUEUE_H
#define TUNELY_KQUEUE_H

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>

#define EPOLL_CLOEXEC 1
#define EPOLL_CTL_ADD 1
#define EPOLL_CTL_DEL 2
#define EPOLL_CTL_MOD 3
#define EPOLLIN 0x001u
#define EPOLLOUT 0x004u
#define EPOLLERR 0x008u
#define EPOLLHUP 0x010u
#define EPOLLRDHUP 0x2000u

#ifdef __APPLE__
/* Newer systems have it, older ones refuse it. SO_NOSIGPIPE does the same on all of them. */
#undef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif

struct epoll_event
{
    uint32_t events;
    union
    {
        void *ptr;
    } data;
};

static inline int
quiet_socket (int fd)
{
    if (fd >= 0) {
        fcntl (fd, F_SETFL, fcntl (fd, F_GETFL) | O_NONBLOCK);
        fcntl (fd, F_SETFD, FD_CLOEXEC);
#ifdef SO_NOSIGPIPE
        int one = 1;
        setsockopt (fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof (one));
#endif
    }
    return fd;
}

static inline int
epoll_create1 (int flags)
{
    int kq = kqueue ();

    (void)flags;
    if (kq >= 0)
        fcntl (kq, F_SETFD, FD_CLOEXEC);
    return kq;
}

static inline void
epoll_filter (int kq, int fd, int filter, int flags, void *ptr)
{
    struct kevent ev;

    /* Fails if there is nothing to delete, which is fine. */
    EV_SET (&ev, fd, filter, flags, 0, 0, ptr);
    kevent (kq, &ev, 1, NULL, 0, NULL);
}

static inline int
epoll_ctl (int kq, int op, int fd, struct epoll_event *ev)
{
    if (op != EPOLL_CTL_ADD) {
        epoll_filter (kq, fd, EVFILT_READ, EV_DELETE, NULL);
        epoll_filter (kq, fd, EVFILT_WRITE, EV_DELETE, NULL);
    }
    if (op == EPOLL_CTL_DEL)
        return 0;
    if (ev->events & EPOLLIN)
        epoll_filter (kq, fd, EVFILT_READ, EV_ADD, ev->data.ptr);
    if (ev->events & EPOLLOUT)
        epoll_filter (kq, fd, EVFILT_WRITE, EV_ADD, ev->data.ptr);
    /* epoll always tells of a hangup. With EV_CLEAR this one wakes the loop for changes only. */
    if (!(ev->events & (EPOLLIN | EPOLLOUT)))
        epoll_filter (kq, fd, EVFILT_WRITE, EV_ADD | EV_CLEAR, ev->data.ptr);
    return 0;
}

static inline int
epoll_wait (int kq, struct epoll_event *out, int max, int timeout_ms)
{
    struct kevent got[64];
    struct timespec wait = { .tv_sec = timeout_ms / 1000, .tv_nsec = timeout_ms % 1000 * 1000000L };
    int count = 0;
    int n = kevent (kq, NULL, 0, got, max < 64 ? max : 64, timeout_ms < 0 ? NULL : &wait);

    for (int i = 0; i < n; i++) {
        uint32_t events;
        int at = 0;

        if (got[i].filter == EVFILT_READ) {
            events = EPOLLIN;
            /* The end of a stream is for recv to find, after what came before it. Datagrams have none. */
            if (got[i].flags & EV_EOF) {
                int type = 0;
                socklen_t len = sizeof (type);

                if (!getsockopt ((int)got[i].ident, SOL_SOCKET, SO_TYPE, &type, &len) && type == SOCK_DGRAM)
                    events |= EPOLLHUP;
            }
        } else {
            events = got[i].flags & EV_EOF ? EPOLLHUP | EPOLLERR : EPOLLOUT;
        }
        /* Reading and writing come one by one, and belong together. */
        while (at < count && out[at].data.ptr != got[i].udata)
            at++;
        if (at == count) {
            out[count].events = 0;
            out[count++].data.ptr = got[i].udata;
        }
        out[at].events |= events;
    }
    return n < 0 ? n : count;
}

#endif
