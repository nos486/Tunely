/*
 * See tunely-netstack.h. One thread runs everything: an epoll loop over the tunnels, the SOCKS
 * clients and their UDP sockets, with lwIP (NO_SYS) as the TCP/IP stack behind it.
 *
 * lwIP keeps its state in globals, so all tunnels share the thread and the stack. Each is a netif
 * of its own and every connection is bound to its tunnel's netif, so two tunnels may even have the
 * same address. The loop holds [control] whenever it isn't waiting; only the loop frees anything.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE /* accept4 */
#endif

#include "tunely-netstack.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#ifdef TUNELY_KQUEUE
#include "kqueue.h"
#else
#include <sys/epoll.h>
#endif

#include <lwip/init.h>
#include <lwip/ip4_frag.h>
#include <lwip/netif.h>
#include <lwip/priv/tcp_priv.h>
#include <lwip/tcp.h>
#include <lwip/udp.h>

#define MAX_CLIENTS 1024
#define MAX_PACKET 2048
#define MAX_DATAGRAM 65535
#define HANDSHAKE_MAX 520 /* the longest greeting or request is 262 bytes */
#define TCP_TICK_MS 250
#define TCP_IDLE_TICK_MS 10000 /* while no connection waits for anything */
#define CONNECT_TIMEOUT_MS 20000
#define DNS_RETRY_MS 2000
#define DNS_TRIES 4
#define DNS_CACHE 256
#define DNS_MIN_TTL 30
#define DNS_MAX_TTL 600

enum
{
    REPLY_OK = 0,
    REPLY_FAILED = 1,
    REPLY_HOST_UNREACHABLE = 4,
    REPLY_REFUSED = 5,
    REPLY_BAD_COMMAND = 7,
    REPLY_BAD_ADDRESS = 8,
};

/* What an epoll event is about. The first member of everything registered with epoll. */
typedef enum
{
    SRC_TUN,
    SRC_LISTEN,
    SRC_WAKE,
    SRC_CLIENT,
    SRC_CLIENT_UDP,
    SRC_DNS,
} SourceKind;

typedef struct
{
    SourceKind kind;
    void *owner;
} Source;

typedef struct
{
    char name[256];
    uint32_t address;
    int64_t expires;
} CacheEntry;

typedef struct Tunnel
{
    struct Tunnel *next;
    int id;
    NetstackConfig cfg;
    struct netif netif;
    int listen_fd;
    Source tun_source, listen_source;
    int client_count;
    unsigned dns_server;
    int stopping;
    uint64_t sent, received;
    CacheEntry cache[DNS_CACHE];
} Tunnel;

typedef void (*ResolveDone) (void *arg, uint32_t address); /* address 0: not found */

typedef struct Query
{
    Source source;
    struct Query *next;
    Tunnel *tunnel;
    char name[256];
    uint16_t id;
    int tries;
    int64_t retry_at;
    struct udp_pcb *pcb; /* through the tunnel */
    int fd;              /* or from the phone's own network */
    ResolveDone done;
    void *arg;
    int dead;
} Query;

typedef enum
{
    ST_GREETING,
    ST_REQUEST,
    ST_CONNECTING, /* looking the name up, or waiting for the TCP handshake */
    ST_OPEN,
    ST_UDP,
} ClientState;

typedef struct Client
{
    Source source;
    struct Client *next;
    Tunnel *tunnel;
    ClientState state;
    int dead;
    int fd;
    uint32_t events;
    int64_t deadline; /* 0: none */

    uint8_t in[HANDSHAKE_MAX];
    size_t in_len;

    uint16_t port; /* host byte order */
    Query *query;
    struct tcp_pcb *pcb;
    struct pbuf *pending; /* from the tunnel, not yet taken by the client */
    int client_done;      /* the client sent everything it will */
    int remote_done;      /* so did the far end */
    int remote_reset;

    Source udp_source;
    int udp_fd;
    int udp_known;
    struct sockaddr_in udp_peer;
    struct udp_pcb *udp;
} Client;

/* A datagram waiting for its target's name to be looked up. */
typedef struct Datagram
{
    struct Datagram *next;
    Client *client;
    Query *query;
    uint16_t port;
    size_t len;
    uint8_t data[];
} Datagram;

static pthread_mutex_t control = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t stopped = PTHREAD_COND_INITIALIZER;
static int epoll_fd = -1, wake_fds[2] = { -1, -1 }; /* set once the loop runs, which is then for good */
static Tunnel *tunnels;
static Client *clients;
static Query *queries;
static Datagram *datagrams;
static uint8_t scratch[MAX_DATAGRAM + 32];

static int64_t
now_ms (void)
{
    struct timespec ts;

    clock_gettime (CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

u32_t
sys_now (void)
{
    return (u32_t)now_ms ();
}

unsigned int
lwip_port_rand (void)
{
    static int fd = -1;
    unsigned int v;

    if (fd < 0)
        fd = open ("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0 || read (fd, &v, sizeof (v)) != sizeof (v))
        v = (unsigned int)now_ms () * 2654435761u;
    return v;
}

/* An IPv4 socket that never blocks. */
static int
open_socket (int type)
{
#ifdef TUNELY_KQUEUE
    return quiet_socket (socket (AF_INET, type, 0));
#else
    return socket (AF_INET, type | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
#endif
}

static void
watch (int fd, Source *source, uint32_t events, int op)
{
    struct epoll_event ev = { .events = events, .data.ptr = source };

    epoll_ctl (epoll_fd, op, fd, &ev);
}

static void
close_watched (int fd)
{
    epoll_ctl (epoll_fd, EPOLL_CTL_DEL, fd, NULL);
    close (fd);
}

/* ---- The tunnel ---- */

static err_t
tunnel_output (struct netif *netif, struct pbuf *p, const ip4_addr_t *to)
{
    uint8_t buf[MAX_PACKET];
    ssize_t n;

    Tunnel *t = netif->state;

    (void)to;
    if (p->tot_len > sizeof (buf))
        return ERR_BUF;
    pbuf_copy_partial (p, buf, p->tot_len, 0);
    do
        n = write (t->cfg.tun_fd, buf, p->tot_len);
    while (n < 0 && errno == EINTR);
    /* A full queue is like a busy link: TCP sends it again. */
    if (n < 0)
        return ERR_WOULDBLOCK;
    t->sent += (uint64_t)n;
    return ERR_OK;
}

static err_t
tunnel_init (struct netif *netif)
{
    netif->name[0] = 't';
    netif->name[1] = 'n';
    netif->mtu = (u16_t)((Tunnel *)netif->state)->cfg.mtu;
    netif->output = tunnel_output;
    return ERR_OK;
}

static void
tunnel_readable (Tunnel *t)
{
    uint8_t buf[MAX_PACKET];

    /* Bounded, so a fast download can't starve the clients that should take it. */
    for (int i = 0; i < 64; i++) {
        ssize_t n = read (t->cfg.tun_fd, buf, sizeof (buf));
        struct pbuf *p;

        if (n <= 0)
            return;
        t->received += (uint64_t)n;
        if (buf[0] >> 4 != 4)
            continue;
        p = pbuf_alloc (PBUF_RAW, (u16_t)n, PBUF_RAM);
        if (!p)
            return;
        pbuf_take (p, buf, (u16_t)n);
        if (t->netif.input (p, &t->netif) != ERR_OK)
            pbuf_free (p);
    }
}

/* ---- Names ---- */

static int
use_direct_dns (const Tunnel *t)
{
    return t->cfg.dns_count == 0;
}

/* Reads a possibly compressed name at *pos into out, and moves *pos past it. */
static int
dns_read_name (const uint8_t *msg, size_t len, size_t *pos, char *out, size_t out_size)
{
    size_t at = *pos, used = 0;
    int jumps = 0, jumped = 0;

    for (;;) {
        uint8_t n;

        if (at >= len)
            return -1;
        n = msg[at];
        if (n == 0) {
            if (!jumped)
                *pos = at + 1;
            out[used ? used - 1 : 0] = 0;
            return 0;
        }
        if ((n & 0xC0) == 0xC0) {
            if (at + 1 >= len || ++jumps > 16)
                return -1;
            if (!jumped)
                *pos = at + 2;
            jumped = 1;
            at = (size_t)(n & 0x3F) << 8 | msg[at + 1];
            continue;
        }
        if (n & 0xC0 || at + 1 + n > len || used + n + 1 >= out_size)
            return -1;
        memcpy (out + used, msg + at + 1, n);
        used += n;
        out[used++] = '.';
        at += (size_t)n + 1;
    }
}

static size_t
dns_write_question (const Query *q, uint8_t *out, size_t size)
{
    static const uint8_t flags[10] = { 1, 0, 0, 1, 0, 0, 0, 0, 0, 0 }; /* RD, one question */
    const char *label = q->name;
    size_t n = 12;

    out[0] = (uint8_t)(q->id >> 8);
    out[1] = (uint8_t)q->id;
    memcpy (out + 2, flags, sizeof (flags));
    while (*label) {
        size_t l = strcspn (label, ".");

        if (l == 0 || l > 63 || n + l + 6 > size)
            return 0;
        out[n++] = (uint8_t)l;
        memcpy (out + n, label, l);
        n += l;
        label += l;
        if (*label == '.')
            label++;
    }
    memcpy (out + n, "\0\0\1\0\1", 5); /* end of name, type A, class IN */
    return n + 5;
}

static CacheEntry *
cache_slot (Tunnel *t, const char *name)
{
    uint32_t h = 2166136261u;

    for (; *name; name++)
        h = (h ^ (uint8_t)*name) * 16777619u;
    return &t->cache[h % DNS_CACHE];
}

static void
query_finish (Query *q, uint32_t address)
{
    ResolveDone done = q->done;

    if (q->dead)
        return;
    q->dead = 1;
    if (done)
        done (q->arg, address);
}

static void
query_answer (Query *q, const uint8_t *msg, size_t len)
{
    char name[256];
    size_t pos = 12;
    int answers;
    uint32_t address = 0, ttl = DNS_MAX_TTL;

    /* Not an answer to this very question: keep waiting. */
    if (q->dead || len < 12 || (msg[0] << 8 | msg[1]) != q->id || !(msg[2] & 0x80))
        return;
    if ((msg[4] << 8 | msg[5]) != 1)
        return;
    if (dns_read_name (msg, len, &pos, name, sizeof (name)) || strcasecmp (name, q->name))
        return;
    pos += 4;

    /* This server can't answer; another one may. NXDOMAIN (3) is an answer. */
    if ((msg[3] & 0x0F) != 0 && (msg[3] & 0x0F) != 3) {
        q->retry_at = 0;
        return;
    }
    answers = msg[6] << 8 | msg[7];
    while (answers-- > 0 && dns_read_name (msg, len, &pos, name, sizeof (name)) == 0) {
        const uint8_t *r = msg + pos;
        size_t data;

        if (pos + 10 > len)
            break;
        data = (size_t)(r[8] << 8 | r[9]);
        if (pos + 10 + data > len)
            break;
        if (r[0] == 0 && r[1] == 1 && data == 4) {
            uint32_t t = (uint32_t)r[4] << 24 | (uint32_t)r[5] << 16 | (uint32_t)r[6] << 8 | r[7];

            memcpy (&address, r + 10, 4);
            if (t < ttl)
                ttl = t;
            break;
        }
        pos += 10 + data;
    }
    if (address) {
        CacheEntry *e = cache_slot (q->tunnel, q->name);

        strcpy (e->name, q->name);
        e->address = address;
        e->expires = now_ms () + (int64_t)(ttl < DNS_MIN_TTL ? DNS_MIN_TTL : ttl) * 1000;
    }
    query_finish (q, address);
}

static void
query_received (void *arg, struct udp_pcb *pcb, struct pbuf *p, const ip_addr_t *from, u16_t port)
{
    uint8_t msg[1500];
    u16_t n;

    (void)pcb;
    (void)from;
    if (!p)
        return;
    n = pbuf_copy_partial (p, msg, sizeof (msg), 0);
    pbuf_free (p);
    if (port == 53)
        query_answer (arg, msg, n);
}

static void
query_send (Query *q)
{
    uint8_t msg[300];
    size_t n = dns_write_question (q, msg, sizeof (msg));
    Tunnel *t = q->tunnel;

    q->retry_at = now_ms () + DNS_RETRY_MS;
    if (n == 0 || q->tries >= DNS_TRIES) {
        query_finish (q, 0);
        return;
    }
    /* Stay with a server while it answers; go to the next one after a failure. */
    if (q->tries++ > 0)
        t->dns_server++;
    if (q->pcb) {
        struct pbuf *p = pbuf_alloc (PBUF_TRANSPORT, (u16_t)n, PBUF_RAM);
        ip_addr_t to = IPADDR4_INIT (t->cfg.dns[t->dns_server % (unsigned)t->cfg.dns_count]);

        if (!p)
            return;
        pbuf_take (p, msg, (u16_t)n);
        udp_sendto (q->pcb, p, &to, 53);
        pbuf_free (p);
    } else if (q->fd >= 0) {
        struct sockaddr_in to = { .sin_family = AF_INET, .sin_port = htons (53) };

        to.sin_addr.s_addr = t->cfg.direct_dns[t->dns_server % (unsigned)t->cfg.direct_dns_count];
        sendto (q->fd, msg, n, MSG_DONTWAIT | MSG_NOSIGNAL, (struct sockaddr *)&to, sizeof (to));
    }
}

/*
 * Looks [name] up and calls [done] later, never from inside this call. Returns NULL if that can't
 * even start; done is not called then. Forget a query by setting its done to NULL.
 */
static Query *
query_start (Tunnel *t, const char *name, ResolveDone done, void *arg)
{
    Query *q;
    size_t len = strlen (name);

    if (len && name[len - 1] == '.')
        len--;
    if (len == 0 || len >= sizeof (q->name) - 2)
        return NULL;
    if (use_direct_dns (t) && t->cfg.direct_dns_count == 0)
        return NULL;
    q = calloc (1, sizeof (*q));
    if (!q)
        return NULL;
    memcpy (q->name, name, len);
    q->source.kind = SRC_DNS;
    q->source.owner = q;
    q->tunnel = t;
    q->fd = -1;
    q->id = (uint16_t)lwip_port_rand ();
    q->done = done;
    q->arg = arg;
    if (use_direct_dns (t)) {
        q->fd = open_socket (SOCK_DGRAM);
        if (q->fd >= 0)
            watch (q->fd, &q->source, EPOLLIN, EPOLL_CTL_ADD);
    } else {
        q->pcb = udp_new ();
        if (q->pcb) {
            udp_bind_netif (q->pcb, &t->netif);
            udp_bind (q->pcb, IP4_ADDR_ANY, 0);
            udp_recv (q->pcb, query_received, q);
        }
    }
    q->next = queries;
    queries = q;
    /* Sent by the loop's next pass over the queries: retry_at is 0. */
    return q;
}

static uint32_t
cached_address (Tunnel *t, const char *name)
{
    CacheEntry *e = cache_slot (t, name);

    return e->address && !strcmp (e->name, name) && e->expires > now_ms () ? e->address : 0;
}

/* ---- SOCKS clients ---- */

static void
client_events (Client *c, uint32_t events)
{
    if (c->events == events || c->fd < 0)
        return;
    c->events = events;
    watch (c->fd, &c->source, events, EPOLL_CTL_MOD);
}

/* Marks the client for removal; the loop frees it once no event can refer to it. */
static void
client_close (Client *c)
{
    if (c->dead)
        return;
    c->dead = 1;
    if (c->query) {
        c->query->done = NULL;
        c->query->dead = 1;
        c->query = NULL;
    }
    if (c->pcb) {
        struct tcp_pcb *pcb = c->pcb;

        c->pcb = NULL;
        tcp_arg (pcb, NULL);
        tcp_recv (pcb, NULL);
        tcp_sent (pcb, NULL);
        tcp_err (pcb, NULL);
        /* With both directions finished this is an ordinary close. Otherwise the far end is told. */
        if (!(c->client_done && c->remote_done) || tcp_close (pcb) != ERR_OK)
            tcp_abort (pcb);
    }
    if (c->pending) {
        pbuf_free (c->pending);
        c->pending = NULL;
    }
    if (c->udp) {
        udp_remove (c->udp);
        c->udp = NULL;
    }
    for (Datagram *d = datagrams; d; d = d->next) {
        if (d->client == c)
            d->client = NULL;
    }
    if (c->udp_fd >= 0)
        close_watched (c->udp_fd);
    if (c->remote_reset) {
        struct linger l = { .l_onoff = 1, .l_linger = 0 };

        setsockopt (c->fd, SOL_SOCKET, SO_LINGER, &l, sizeof (l));
    }
    close_watched (c->fd);
    c->fd = c->udp_fd = -1;
}

static void
client_reply (Client *c, int code, uint16_t port)
{
    uint8_t r[10] = { 5, (uint8_t)code, 0, 1, 127, 0, 0, 1, (uint8_t)(port >> 8), (uint8_t)port };

    /* The first bytes on an idle loopback socket, so they always fit. */
    if (send (c->fd, r, sizeof (r), MSG_NOSIGNAL) != sizeof (r))
        client_close (c);
}

static void
client_refuse (Client *c, int code)
{
    if (c->dead)
        return;
    client_reply (c, code, 0);
    client_close (c);
}

/* Gives the client what has arrived for it, and opens the TCP window by as much. */
static void
client_flush (Client *c)
{
    while (c->pending) {
        struct pbuf *p = c->pending;
        ssize_t n = send (c->fd, p->payload, p->len, MSG_NOSIGNAL | MSG_DONTWAIT);

        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            client_events (c, c->events | EPOLLOUT);
            return;
        }
        if (n < 0) {
            client_close (c);
            return;
        }
        if (c->pcb)
            tcp_recved (c->pcb, (u16_t)n);
        c->pending = pbuf_free_header (p, (u16_t)n);
    }
    client_events (c, c->events & ~(uint32_t)EPOLLOUT);
    if (c->remote_reset) {
        client_close (c);
        return;
    }
    if (c->remote_done) {
        shutdown (c->fd, SHUT_WR);
        if (c->client_done)
            client_close (c);
    }
}

/* Takes what the client sent, as much as TCP has room for. */
static void
client_forward (Client *c)
{
    while (!c->dead && c->pcb && !c->client_done) {
        size_t room = tcp_sndbuf (c->pcb);
        ssize_t n;

        if (room == 0 || tcp_sndqueuelen (c->pcb) >= TCP_SND_QUEUELEN - 16) {
            /* client_sent turns reading on again. */
            client_events (c, c->events & ~(uint32_t)EPOLLIN);
            break;
        }
        n = recv (c->fd, scratch, room < 16384 ? room : 16384, MSG_DONTWAIT);
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            break;
        if (n < 0) {
            client_close (c);
            return;
        }
        if (n == 0) {
            c->client_done = 1;
            client_events (c, c->events & ~(uint32_t)(EPOLLIN | EPOLLRDHUP));
            if (c->remote_done && !c->pending)
                client_close (c);
            else
                tcp_shutdown (c->pcb, 0, 1);
            return;
        }
        if (tcp_write (c->pcb, scratch, (u16_t)n, TCP_WRITE_FLAG_COPY) != ERR_OK) {
            /* Out of memory with the bytes already taken: this connection can't go on. */
            client_close (c);
            return;
        }
    }
    if (!c->dead && c->pcb)
        tcp_output (c->pcb);
}

static err_t
client_sent (void *arg, struct tcp_pcb *pcb, u16_t len)
{
    Client *c = arg;

    (void)pcb;
    (void)len;
    if (c && !c->client_done && c->state == ST_OPEN)
        client_events (c, c->events | EPOLLIN);
    return ERR_OK;
}

static err_t
client_received (void *arg, struct tcp_pcb *pcb, struct pbuf *p, err_t err)
{
    Client *c = arg;

    (void)err;
    if (!c) {
        if (p) {
            tcp_recved (pcb, p->tot_len);
            pbuf_free (p);
        }
        return ERR_OK;
    }
    if (!p)
        c->remote_done = 1;
    else if (c->pending)
        pbuf_cat (c->pending, p);
    else
        c->pending = p;
    /* Closing here could free the pcb under lwIP, so the loop does the rest. */
    client_events (c, c->events | EPOLLOUT);
    return ERR_OK;
}

/* lwIP has already freed the pcb. */
static void
client_failed (void *arg, err_t err)
{
    Client *c = arg;

    if (!c)
        return;
    c->pcb = NULL;
    if (c->state == ST_CONNECTING) {
        client_refuse (c, err == ERR_RST ? REPLY_REFUSED : REPLY_HOST_UNREACHABLE);
        return;
    }
    c->remote_reset = 1;
    client_events (c, EPOLLOUT);
}

static err_t
client_connected (void *arg, struct tcp_pcb *pcb, err_t err)
{
    Client *c = arg;

    (void)pcb;
    (void)err;
    if (!c)
        return ERR_OK;
    c->state = ST_OPEN;
    c->deadline = 0;
    client_reply (c, REPLY_OK, 0);
    if (c->dead)
        return ERR_ABRT;
    client_events (c, EPOLLIN);
    return ERR_OK;
}

static void
client_connect (Client *c, uint32_t address)
{
    ip_addr_t to;

    ip_addr_set_ip4_u32 (&to, address);
    c->pcb = tcp_new ();
    if (!c->pcb) {
        client_refuse (c, REPLY_FAILED);
        return;
    }
    tcp_bind_netif (c->pcb, &c->tunnel->netif);
    tcp_arg (c->pcb, c);
    tcp_recv (c->pcb, client_received);
    tcp_sent (c->pcb, client_sent);
    tcp_err (c->pcb, client_failed);
    tcp_nagle_disable (c->pcb);
    ip_set_option (c->pcb, SOF_KEEPALIVE);
    c->pcb->keep_idle = 120000;
    c->pcb->keep_intvl = 30000;
    c->pcb->keep_cnt = 4;
    if (tcp_connect (c->pcb, &to, c->port, client_connected) != ERR_OK)
        client_refuse (c, REPLY_FAILED);
}

static void
client_resolved (void *arg, uint32_t address)
{
    Client *c = arg;

    c->query = NULL;
    if (address)
        client_connect (c, address);
    else
        client_refuse (c, REPLY_HOST_UNREACHABLE);
}

/* ---- UDP ASSOCIATE ---- */

static void
udp_from_tunnel (void *arg, struct udp_pcb *pcb, struct pbuf *p, const ip_addr_t *from, u16_t port)
{
    Client *c = arg;
    uint32_t address = ip_addr_get_ip4_u32 (from);
    uint8_t head[10] = { 0, 0, 0, 1 };

    (void)pcb;
    if (!p)
        return;
    if (c->udp_known) {
        memcpy (head + 4, &address, 4);
        head[8] = (uint8_t)(port >> 8);
        head[9] = (uint8_t)port;
        memcpy (scratch, head, sizeof (head));
        pbuf_copy_partial (p, scratch + sizeof (head), p->tot_len, 0);
        sendto (c->udp_fd, scratch, sizeof (head) + p->tot_len, MSG_DONTWAIT | MSG_NOSIGNAL,
                (struct sockaddr *)&c->udp_peer, sizeof (c->udp_peer));
    }
    pbuf_free (p);
}

static void
udp_to_tunnel (Client *c, uint32_t address, uint16_t port, const uint8_t *data, size_t len)
{
    struct pbuf *p = pbuf_alloc (PBUF_TRANSPORT, (u16_t)len, PBUF_RAM);
    ip_addr_t to = IPADDR4_INIT (address);

    if (!p)
        return;
    pbuf_take (p, data, (u16_t)len);
    udp_sendto (c->udp, p, &to, port);
    pbuf_free (p);
}

static void
datagram_resolved (void *arg, uint32_t address)
{
    Datagram *d = arg, **at = &datagrams;

    while (*at && *at != d)
        at = &(*at)->next;
    if (*at)
        *at = d->next;
    if (address && d->client)
        udp_to_tunnel (d->client, address, d->port, d->data, d->len);
    free (d);
}

static void
udp_readable (Client *c)
{
    for (int i = 0; i < 64 && !c->dead; i++) {
        struct sockaddr_in from;
        socklen_t from_len = sizeof (from);
        ssize_t n = recvfrom (c->udp_fd, scratch, MAX_DATAGRAM, MSG_DONTWAIT, (struct sockaddr *)&from, &from_len);
        size_t head;
        uint32_t address = 0;
        char name[256] = "";
        uint16_t port;

        if (n < 0)
            return;
        /* The association belongs to the first one who uses it. */
        if (c->udp_known && (from.sin_port != c->udp_peer.sin_port || from.sin_addr.s_addr != c->udp_peer.sin_addr.s_addr))
            continue;
        if (n < 10 || scratch[2] != 0)
            continue;
        if (scratch[3] == 1) {
            memcpy (&address, scratch + 4, 4);
            head = 8;
        } else if (scratch[3] == 3) {
            size_t l = scratch[4];

            head = 5 + l;
            if (l == 0 || head + 2 > (size_t)n)
                continue;
            memcpy (name, scratch + 5, l);
            name[l] = 0;
            if (strlen (name) != l)
                continue;
        } else {
            continue;
        }
        c->udp_peer = from;
        c->udp_known = 1;
        port = (uint16_t)(scratch[head] << 8 | scratch[head + 1]);
        head += 2;
        if (name[0]) {
            struct in_addr literal;

            address = inet_pton (AF_INET, name, &literal) == 1 ? literal.s_addr : cached_address (c->tunnel, name);
        }
        if (address) {
            udp_to_tunnel (c, address, port, scratch + head, (size_t)n - head);
        } else if (name[0]) {
            size_t len = (size_t)n - head;
            Datagram *d = malloc (sizeof (*d) + len);

            if (!d)
                continue;
            d->client = c;
            d->port = port;
            d->len = len;
            memcpy (d->data, scratch + head, len);
            d->query = query_start (c->tunnel, name, datagram_resolved, d);
            if (!d->query) {
                free (d);
                continue;
            }
            d->next = datagrams;
            datagrams = d;
        }
    }
}

static void
client_associate (Client *c)
{
    struct sockaddr_in local = { .sin_family = AF_INET };
    socklen_t len = sizeof (local);

    local.sin_addr.s_addr = htonl (INADDR_LOOPBACK);
    c->udp_fd = open_socket (SOCK_DGRAM);
    c->udp = udp_new ();
    /* Before udp_bind: this lwIP lets only one socket without an interface be bound at a time. */
    if (c->udp)
        udp_bind_netif (c->udp, &c->tunnel->netif);
    if (c->udp_fd < 0 || !c->udp || bind (c->udp_fd, (struct sockaddr *)&local, sizeof (local)) ||
        getsockname (c->udp_fd, (struct sockaddr *)&local, &len) || udp_bind (c->udp, IP4_ADDR_ANY, 0) != ERR_OK) {
        client_refuse (c, REPLY_FAILED);
        return;
    }
    udp_recv (c->udp, udp_from_tunnel, c);
    c->udp_source.kind = SRC_CLIENT_UDP;
    c->udp_source.owner = c;
    watch (c->udp_fd, &c->udp_source, EPOLLIN, EPOLL_CTL_ADD);
    c->state = ST_UDP;
    c->deadline = 0;
    client_reply (c, REPLY_OK, ntohs (local.sin_port));
}

/* ---- The SOCKS5 handshake ---- */

/* Takes n bytes off the front of the input. */
static void
client_consume (Client *c, size_t n)
{
    c->in_len -= n;
    memmove (c->in, c->in + n, c->in_len);
}

static void
client_request (Client *c)
{
    const uint8_t *b = c->in;
    char name[256] = "";
    uint32_t address = 0;
    size_t need;
    int command;

    if (c->in_len < 5)
        return;
    if (b[0] != 5) {
        client_close (c);
        return;
    }
    need = b[3] == 1 ? 10 : b[3] == 3 ? (size_t)b[4] + 7 : b[3] == 4 ? 22 : 0;
    if (need == 0) {
        client_refuse (c, REPLY_BAD_ADDRESS);
        return;
    }
    if (c->in_len < need)
        return;
    command = b[1];
    if (b[3] == 1) {
        memcpy (&address, b + 4, 4);
    } else if (b[3] == 3) {
        struct in_addr literal;

        memcpy (name, b + 5, b[4]);
        if (strlen (name) != b[4]) {
            client_refuse (c, REPLY_BAD_ADDRESS);
            return;
        }
        if (inet_pton (AF_INET, name, &literal) == 1)
            address = literal.s_addr;
    }
    c->port = (uint16_t)(b[need - 2] << 8 | b[need - 1]);
    if (command == 3) {
        client_consume (c, need);
        client_associate (c);
        return;
    }
    if (command != 1) {
        client_refuse (c, REPLY_BAD_COMMAND);
        return;
    }
    if (b[3] == 4) {
        client_refuse (c, REPLY_BAD_ADDRESS); /* no IPv6 in the tunnel */
        return;
    }
    client_consume (c, need);
    c->state = ST_CONNECTING;
    c->deadline = now_ms () + CONNECT_TIMEOUT_MS;
    client_events (c, 0);
    if (!address)
        address = cached_address (c->tunnel, name);
    if (address) {
        client_connect (c, address);
        return;
    }
    c->query = name[0] ? query_start (c->tunnel, name, client_resolved, c) : NULL;
    if (!c->query)
        client_refuse (c, REPLY_HOST_UNREACHABLE);
}

static void
client_handshake (Client *c)
{
    /* No more than the handshake needs: whatever follows it stays in the socket for client_forward. */
    size_t want = c->state == ST_GREETING ? (c->in_len < 2 ? 2 - c->in_len : 2u + c->in[1] - c->in_len)
                  : c->in_len < 5         ? 5 - c->in_len
                                          : (c->in[3] == 1   ? 10u
                                             : c->in[3] == 3 ? c->in[4] + 7u
                                                             : 22u) - c->in_len;
    ssize_t n = recv (c->fd, c->in + c->in_len, want, MSG_DONTWAIT);

    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR))
        return;
    if (n <= 0) {
        client_close (c);
        return;
    }
    c->in_len += (size_t)n;
    if (c->state == ST_GREETING) {
        static const uint8_t accept[2] = { 5, 0 }, refuse[2] = { 5, 0xFF };
        size_t need;

        if (c->in[0] != 5) {
            client_close (c);
            return;
        }
        if (c->in_len < 2 || c->in_len < (need = 2u + c->in[1]))
            return;
        if (!memchr (c->in + 2, 0, c->in[1])) {
            send (c->fd, refuse, 2, MSG_NOSIGNAL);
            client_close (c);
            return;
        }
        if (send (c->fd, accept, 2, MSG_NOSIGNAL) != 2) {
            client_close (c);
            return;
        }
        client_consume (c, need);
        c->state = ST_REQUEST;
    } else {
        client_request (c);
    }
}

static void
client_accept (Tunnel *t)
{
    for (;;) {
        int one = 1;
#ifdef TUNELY_KQUEUE
        int fd = quiet_socket (accept (t->listen_fd, NULL, NULL));
#else
        int fd = accept4 (t->listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
#endif
        Client *c;

        if (fd < 0)
            return;
        c = t->client_count < MAX_CLIENTS ? calloc (1, sizeof (*c)) : NULL;
        if (!c) {
            close (fd);
            continue;
        }
        setsockopt (fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof (one));
        c->source.kind = SRC_CLIENT;
        c->source.owner = c;
        c->tunnel = t;
        c->fd = fd;
        c->udp_fd = -1;
        c->events = EPOLLIN;
        c->deadline = now_ms () + CONNECT_TIMEOUT_MS;
        c->next = clients;
        clients = c;
        t->client_count++;
        watch (fd, &c->source, EPOLLIN, EPOLL_CTL_ADD);
    }
}

static void
client_event (Client *c, uint32_t events)
{
    if (c->dead)
        return;
    switch (c->state) {
    case ST_GREETING:
    case ST_REQUEST:
        client_handshake (c);
        break;
    case ST_CONNECTING:
        /* Nothing is asked for, so this is a hangup. */
        if (events & (EPOLLHUP | EPOLLERR))
            client_close (c);
        break;
    case ST_OPEN:
        if (events & (EPOLLOUT | EPOLLERR | EPOLLHUP))
            client_flush (c);
        if (!c->dead && events & EPOLLIN)
            client_forward (c);
        /* Gone in both directions: nobody is left to take the rest. */
        if (!c->dead && events & (EPOLLERR | EPOLLHUP) && !(events & EPOLLIN))
            client_close (c);
        break;
    case ST_UDP: {
        uint8_t ignored[256];
        ssize_t n = recv (c->fd, ignored, sizeof (ignored), MSG_DONTWAIT);

        /* The association lasts as long as its TCP connection. */
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR))
            client_close (c);
        break;
    }
    }
}

/* ---- The loop ---- */

/* Timeouts and lookups that are due, then frees what was closed. */
static void
housekeeping (int64_t now)
{
    Client **c = &clients;
    Query **q;

    for (Client *i = clients; i; i = i->next) {
        if (!i->dead && i->deadline && now >= i->deadline) {
            if (i->state == ST_CONNECTING)
                client_refuse (i, REPLY_HOST_UNREACHABLE);
            else
                client_close (i);
        }
    }
    for (Query *i = queries; i; i = i->next) {
        if (!i->dead && now >= i->retry_at)
            query_send (i);
    }
    while (*c) {
        Client *i = *c;

        if (i->dead) {
            *c = i->next;
            i->tunnel->client_count--;
            free (i);
        } else {
            c = &i->next;
        }
    }
    q = &queries;
    while (*q) {
        Query *i = *q;

        if (i->dead) {
            *q = i->next;
            if (i->pcb)
                udp_remove (i->pcb);
            if (i->fd >= 0)
                close_watched (i->fd);
            free (i);
        } else {
            q = &i->next;
        }
    }
}

/* Drops what is left of a tunnel that was told to stop, and the tunnel itself. */
static void
tunnel_free (Tunnel *t)
{
    struct tcp_pcb *pcb;
    Tunnel **at = &tunnels;
    u8_t netif = netif_get_index (&t->netif);

    for (Client *i = clients; i; i = i->next) {
        if (i->tunnel == t)
            client_close (i);
    }
    for (Query *i = queries; i; i = i->next) {
        if (i->tunnel != t)
            continue;
        if (!i->dead && i->done == datagram_resolved)
            i->done (i->arg, 0);
        i->dead = 1;
    }
    housekeeping (now_ms ());
    for (pcb = tcp_active_pcbs; pcb;) {
        if (pcb->netif_idx == netif) {
            tcp_abort (pcb);
            pcb = tcp_active_pcbs; /* the list has changed */
        } else {
            pcb = pcb->next;
        }
    }
    for (pcb = tcp_tw_pcbs; pcb;) {
        if (pcb->netif_idx == netif) {
            tcp_abort (pcb);
            pcb = tcp_tw_pcbs;
        } else {
            pcb = pcb->next;
        }
    }
    /* With an address, netif_remove would also end the connections of a tunnel that has the same one. */
    ip_addr_set_zero_ip4 (&t->netif.ip_addr);
    netif_remove (&t->netif);
    epoll_ctl (epoll_fd, EPOLL_CTL_DEL, t->cfg.tun_fd, NULL);
    close_watched (t->listen_fd);
    while (*at != t)
        at = &(*at)->next;
    *at = t->next;
    free (t);
}

/* Whether lwIP has to look at a connection by the clock: to send again, to acknowledge, to close. */
static int
tcp_waiting (void)
{
    for (const struct tcp_pcb *p = tcp_active_pcbs; p; p = p->next) {
        if (p->state != ESTABLISHED && p->state != CLOSE_WAIT && p->state != FIN_WAIT_2)
            return 1;
        if (p->unacked || p->unsent || p->ooseq || p->refused_data || p->persist_backoff)
            return 1;
        if (p->flags & (TF_ACK_DELAY | TF_ACK_NOW | TF_CLOSEPEND | TF_NAGLEMEMERR | TF_RTO))
            return 1;
    }
    return 0;
}

/*
 * How long the loop may sleep, or -1 for until something happens. A phone's processor can't rest while
 * it is woken all the time, and programs keep connections open for hours without a word.
 */
static int
sleep_ms (int64_t now, int64_t next_tick)
{
    int64_t until = INT64_MAX;

    if (tcp_active_pcbs || tcp_tw_pcbs)
        until = next_tick + (tcp_waiting () ? 0 : TCP_IDLE_TICK_MS);
    for (const Client *c = clients; c; c = c->next) {
        if (c->dead)
            return 0;
        if (c->deadline && c->deadline < until)
            until = c->deadline;
    }
    for (const Query *q = queries; q; q = q->next) {
        if (q->dead)
            return 0;
        if (q->retry_at < until)
            until = q->retry_at;
    }
    if (until == INT64_MAX)
        return -1;
    return until <= now ? 0 : (int)(until - now);
}

static void *
run (void *arg)
{
    struct epoll_event events[64];
    int64_t next_tick = now_ms (), next_reassembly = next_tick;

    (void)arg;
    pthread_mutex_lock (&control);
    for (;;) {
        int64_t now;
        int freed = 0;
        int timeout = sleep_ms (now_ms (), next_tick);
        int n;

        pthread_mutex_unlock (&control);
        n = epoll_wait (epoll_fd, events, 64, timeout);
        pthread_mutex_lock (&control);

        /* lwIP counts time in ticks. The ones slept through have to be there before anything is handled. */
        now = now_ms ();
        if (now >= next_tick + 2 * TCP_TICK_MS) {
            int64_t slow = (now - next_tick) / (2 * TCP_TICK_MS);

            tcp_ticks += (u32_t)slow;
            next_tick += slow * 2 * TCP_TICK_MS;
        }
        if (now >= next_reassembly) {
            /* This many drop everything there is. */
            for (int i = 0; i <= IP_REASS_MAXAGE && next_reassembly <= now; i++, next_reassembly += IP_TMR_INTERVAL)
                ip_reass_tmr ();
            next_reassembly = now + IP_TMR_INTERVAL;
        }

        for (int i = 0; i < n; i++) {
            Source *s = events[i].data.ptr;

            switch (s->kind) {
            case SRC_TUN:
                /* Hung up: nothing more will come, and it would wake the loop for ever. */
                if (events[i].events & (EPOLLHUP | EPOLLERR))
                    epoll_ctl (epoll_fd, EPOLL_CTL_DEL, ((Tunnel *)s->owner)->cfg.tun_fd, NULL);
                else
                    tunnel_readable (s->owner);
                break;
            case SRC_LISTEN:
                client_accept (s->owner);
                break;
            case SRC_WAKE: {
                uint8_t bytes[64];

                if (read (wake_fds[0], bytes, sizeof (bytes)) < 0) {
                    /* Woken already. */
                }
                break;
            }
            case SRC_CLIENT:
                client_event (s->owner, events[i].events);
                break;
            case SRC_CLIENT_UDP:
                if (!((Client *)s->owner)->dead)
                    udp_readable (s->owner);
                break;
            case SRC_DNS: {
                Query *q = s->owner;
                uint8_t msg[1500];
                ssize_t len;

                while (!q->dead && (len = recv (q->fd, msg, sizeof (msg), MSG_DONTWAIT)) > 0)
                    query_answer (q, msg, (size_t)len);
                break;
            }
            }
        }
        now = now_ms ();
        if (now >= next_tick) {
            tcp_tmr ();
            next_tick = now + TCP_TICK_MS;
        }
        housekeeping (now);
        for (Tunnel *t = tunnels, *next; t; t = next) {
            next = t->next;
            if (t->stopping) {
                tunnel_free (t);
                freed = 1;
            }
        }
        if (freed)
            pthread_cond_broadcast (&stopped);
    }
    return NULL;
}

/* Starts the loop, once. Returns 0, or an errno value. */
static int
start_loop (void)
{
    static Source wake_source = { SRC_WAKE, NULL };
    pthread_t thread;
    int err = 0;

    if (epoll_fd >= 0)
        return 0;
    epoll_fd = epoll_create1 (EPOLL_CLOEXEC);
    if (epoll_fd < 0 || pipe (wake_fds)) {
        err = errno;
    } else {
        for (int i = 0; i < 2; i++) {
            fcntl (wake_fds[i], F_SETFL, O_NONBLOCK);
            fcntl (wake_fds[i], F_SETFD, FD_CLOEXEC);
        }
        lwip_init ();
        watch (wake_fds[0], &wake_source, EPOLLIN, EPOLL_CTL_ADD);
        err = pthread_create (&thread, NULL, run, NULL);
    }
    if (!err) {
        pthread_detach (thread);
        return 0;
    }
    if (epoll_fd >= 0)
        close (epoll_fd);
    for (int i = 0; i < 2; i++) {
        if (wake_fds[i] >= 0)
            close (wake_fds[i]);
        wake_fds[i] = -1;
    }
    epoll_fd = -1;
    return err;
}

static void
wake_loop (void)
{
    uint8_t one = 1;

    if (write (wake_fds[1], &one, sizeof (one)) < 0) {
        /* The pipe is full, so the loop is waking up anyway. */
    }
}

static Tunnel *
find_tunnel (int id)
{
    Tunnel *t = tunnels;

    while (t && t->id != id)
        t = t->next;
    return t;
}

int
tunely_netstack_start (const NetstackConfig *config, int *id)
{
    static int last_id;
    struct sockaddr_in local = { .sin_family = AF_INET };
    ip4_addr_t address, mask, gateway;
    int one = 1, err;
    Tunnel *t = calloc (1, sizeof (*t));

    if (!t)
        return ENOMEM;
    t->cfg = *config;
    t->tun_source = (Source){ SRC_TUN, t };
    t->listen_source = (Source){ SRC_LISTEN, t };
    local.sin_addr.s_addr = htonl (INADDR_LOOPBACK);
    local.sin_port = htons ((uint16_t)t->cfg.port);
    t->listen_fd = open_socket (SOCK_STREAM);
    if (t->listen_fd < 0) {
        err = errno;
        free (t);
        return err;
    }
    setsockopt (t->listen_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof (one));
    if (bind (t->listen_fd, (struct sockaddr *)&local, sizeof (local)) || listen (t->listen_fd, 128)) {
        err = errno;
        close (t->listen_fd);
        free (t);
        return err;
    }
    fcntl (t->cfg.tun_fd, F_SETFL, fcntl (t->cfg.tun_fd, F_GETFL) | O_NONBLOCK);

    pthread_mutex_lock (&control);
    err = start_loop ();
    if (err) {
        pthread_mutex_unlock (&control);
        close (t->listen_fd);
        free (t);
        return err;
    }
    ip4_addr_set_u32 (&address, t->cfg.address);
    ip4_addr_set_u32 (&mask, 0xFFFFFFFFu);
    ip4_addr_set_zero (&gateway);
    netif_add (&t->netif, &address, &mask, &gateway, t, tunnel_init, ip4_input);
    netif_set_up (&t->netif);
    netif_set_link_up (&t->netif);
    t->id = *id = ++last_id;
    t->next = tunnels;
    tunnels = t;
    watch (t->cfg.tun_fd, &t->tun_source, EPOLLIN, EPOLL_CTL_ADD);
    watch (t->listen_fd, &t->listen_source, EPOLLIN, EPOLL_CTL_ADD);
    wake_loop ();
    pthread_mutex_unlock (&control);
    return 0;
}

void
tunely_netstack_stop (int id)
{
    Tunnel *t;

    pthread_mutex_lock (&control);
    t = find_tunnel (id);
    if (t) {
        t->stopping = 1;
        wake_loop ();
        while (find_tunnel (id))
            pthread_cond_wait (&stopped, &control);
    }
    pthread_mutex_unlock (&control);
}

int
tunely_netstack_stats (int id, uint64_t *sent, uint64_t *received)
{
    Tunnel *t;

    pthread_mutex_lock (&control);
    t = find_tunnel (id);
    if (t) {
        *sent = t->sent;
        *received = t->received;
    }
    pthread_mutex_unlock (&control);
    return t != NULL;
}
