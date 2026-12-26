/*
 * Counts what each app sends and receives through hev-socks5-tunnel, for the Data usage screen.
 *
 * It costs next to nothing: the engine adds to a counter for data it has in its hands anyway, and
 * nothing here ever wakes the phone. The one thing Android has to be asked is which app a new
 * connection belongs to. A thread of AppMeter.kt waits in tunely_meter_next for that, and answers with
 * tunely_meter_owner. Counters are read only when somebody looks at them.
 *
 * As in tunely-flows.c, functions of the engine are replaced at link time (--wrap in Android.mk).
 * They all run in the engine's one thread. What is counted is what the apps send and receive, without
 * the headers of packets.
 */

#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <lwip/tcp.h>
#include <lwip/udp.h>

#include <hev-task.h>
#include <hev-task-mutex.h>

#include "hev-socks5-udp.h"
#include "hev-socks5-session-tcp.h"
#include "hev-socks5-session-udp.h"

#include "tunely-flows.h"

#define MAX_USES 4096 /* connections at once; more are carried, but not counted */
#define MAX_APPS 1024 /* a power of two */
#define BUCKETS 256
#define NOBODY -1

/* An app was used when this much went through one connection in so many seconds. Less is only a sign
   of life, which many apps send all day. */
#define USE_BYTES 2048
#define USE_SECONDS 10

/* One connection of an app, from its start until it has ended and its app is known. */
typedef struct _Use Use;
struct _Use
{
    Use *next; /* in its bucket, or in the list of free ones */
    void *session;
    atomic_ullong up;
    atomic_ullong down;
    atomic_llong last; /* when the app was used, in seconds since 1970; 0 if it wasn't */
    int64_t since; /* only for the engine's thread, as is the next one */
    uint64_t burst; /* bytes since then */
    uint8_t flow[FLOW_LEN];
    uint8_t taken;
    uint8_t ended;
    uint8_t known;
    int uid;
};

typedef struct
{
    int used;
    int uid;
    uint64_t up, down; /* of connections that have ended */
    uint64_t live_up, live_down; /* of the others, only while they are read */
    int64_t last; /* of all of them */
} App;

static atomic_int counting;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t arrived = PTHREAD_COND_INITIALIZER;

static Use *uses;
static int uses_made; /* those before it were in use at some time */
static Use *uses_free;
static App apps[MAX_APPS];

/* New connections, whose app is not known yet. */
static int waiting[MAX_USES];
static int waiting_first, waiting_count;

/* Only for the engine's thread. */
static Use *buckets[BUCKETS];

void __real_hev_socks5_session_run (HevSocks5Session *self);
void __real_tcp_recved (struct tcp_pcb *pcb, u16_t len);
err_t __real_tcp_write (struct tcp_pcb *pcb, const void *data, u16_t len,
                        u8_t flags);
err_t __real_udp_sendfrom (struct udp_pcb *pcb, struct pbuf *p,
                           const ip_addr_t *ip, u16_t port);
int __real_hev_socks5_udp_sendmmsg (HevSocks5UDP *self, HevSocks5UDPMsg *msgv,
                                    unsigned int num);

int
tunely_meter_count (int on)
{
    int ok = 1;

    pthread_mutex_lock (&lock);
    if (on && !uses)
        uses = calloc (MAX_USES, sizeof (Use));
    if (on && !uses)
        ok = 0;
    atomic_store (&counting, on && ok);
    pthread_cond_broadcast (&arrived);
    pthread_mutex_unlock (&lock);

    return ok;
}

/* Waits for a new connection and writes its addresses to flow, as in tunely-flows.c. Returns its
   number for tunely_meter_owner, or -1 once counting is off. */
int
tunely_meter_next (uint8_t flow[FLOW_LEN])
{
    int n = -1;

    pthread_mutex_lock (&lock);
    while (atomic_load (&counting) && !waiting_count)
        pthread_cond_wait (&arrived, &lock);
    if (atomic_load (&counting)) {
        n = waiting[waiting_first];
        waiting_first = (waiting_first + 1) % MAX_USES;
        waiting_count--;
        memcpy (flow, uses[n].flow, FLOW_LEN);
    }
    pthread_mutex_unlock (&lock);

    return n;
}

static App *
app_of (int uid)
{
    unsigned int i, n;

    for (n = 0, i = (unsigned int)uid; n < MAX_APPS; n++, i++) {
        App *a = &apps[i & (MAX_APPS - 1)];
        if (!a->used) {
            a->used = 1;
            a->uid = uid;
        }
        if (a->uid == uid)
            return a;
    }

    return NULL;
}

/* Adds an ended connection to its app, and frees it. */
static void
settle (Use *u)
{
    App *a = app_of (u->uid);

    if (a) {
        a->up += atomic_load (&u->up);
        a->down += atomic_load (&u->down);
        if (a->last < atomic_load (&u->last))
            a->last = atomic_load (&u->last);
    }
    u->taken = 0;
    u->next = uses_free;
    uses_free = u;
}

/* Connection n, from tunely_meter_next, belongs to the app with this uid; -1 if nobody knows. */
void
tunely_meter_owner (int n, int uid)
{
    Use *u;

    pthread_mutex_lock (&lock);
    if (uses && n >= 0 && n < uses_made) {
        u = &uses[n];
        if (u->taken && !u->known) {
            u->uid = uid;
            u->known = 1;
            if (u->ended)
                settle (u);
        }
    }
    pthread_mutex_unlock (&lock);
}

/* Writes four numbers for each app: its uid, the bytes sent and received since the program started, and
   when it was last used, in seconds since 1970 (0 if it wasn't). Returns how many apps there are; no
   more than max are written. */
int
tunely_meter_read (int64_t *out, int max)
{
    int i, n = 0;

    pthread_mutex_lock (&lock);
    for (i = 0; i < uses_made; i++) {
        Use *u = &uses[i];
        App *a = (u->taken && u->known) ? app_of (u->uid) : NULL;
        if (!a)
            continue;
        a->live_up += atomic_load_explicit (&u->up, memory_order_relaxed);
        a->live_down += atomic_load_explicit (&u->down, memory_order_relaxed);
        if (a->last < atomic_load_explicit (&u->last, memory_order_relaxed))
            a->last = atomic_load_explicit (&u->last, memory_order_relaxed);
    }
    for (i = 0; i < MAX_APPS; i++) {
        App *a = &apps[i];
        if (!a->used)
            continue;
        if (n < max) {
            out[n * 4] = a->uid;
            out[n * 4 + 1] = a->up + a->live_up;
            out[n * 4 + 2] = a->down + a->live_down;
            out[n * 4 + 3] = a->last;
        }
        n++;
        a->live_up = a->live_down = 0;
    }
    pthread_mutex_unlock (&lock);

    return n;
}

static Use **
bucket_of (const void *session)
{
    return &buckets[((uintptr_t)session >> 6) % BUCKETS];
}

static Use *
find (const void *session)
{
    Use *u;

    for (u = *bucket_of (session); u; u = u->next)
        if (u->session == session)
            return u;

    return NULL;
}

static Use *
begin (HevSocks5 *self)
{
    uint8_t flow[FLOW_LEN];
    Use **b, *u = NULL;

    if (!tunely_flow_of (self, flow))
        return NULL;

    pthread_mutex_lock (&lock);
    if (uses_free) {
        u = uses_free;
        uses_free = u->next;
    } else if (uses_made < MAX_USES) {
        u = &uses[uses_made++];
    }
    if (u) {
        memcpy (u->flow, flow, FLOW_LEN);
        atomic_store (&u->up, 0);
        atomic_store (&u->down, 0);
        atomic_store (&u->last, 0);
        u->since = 0;
        u->burst = 0;
        u->session = self;
        u->uid = NOBODY;
        u->known = u->ended = 0;
        u->taken = 1;
        /* Never full: a connection waits once, and there are no more than MAX_USES. */
        waiting[(waiting_first + waiting_count++) % MAX_USES] = u - uses;
        pthread_cond_signal (&arrived);
    }
    pthread_mutex_unlock (&lock);

    if (u) {
        b = bucket_of (self);
        u->next = *b;
        *b = u;
    }

    return u;
}

static void
end (Use *u)
{
    Use **p;

    for (p = bucket_of (u->session); *p; p = &(*p)->next) {
        if (*p == u) {
            *p = u->next;
            break;
        }
    }

    pthread_mutex_lock (&lock);
    u->ended = 1;
    if (u->known)
        settle (u);
    pthread_mutex_unlock (&lock);
}

/* From the start of a connection to its end. */
void
__wrap_hev_socks5_session_run (HevSocks5Session *self)
{
    Use *u = atomic_load (&counting) ? begin (HEV_SOCKS5 (self)) : NULL;

    __real_hev_socks5_session_run (self);
    if (u)
        end (u);
}

static void
add (const void *session, size_t up, size_t down)
{
    Use *u = session ? find (session) : NULL;
    struct timespec now;

    if (!u)
        return;
    if (up)
        atomic_fetch_add_explicit (&u->up, up, memory_order_relaxed);
    if (down)
        atomic_fetch_add_explicit (&u->down, down, memory_order_relaxed);

    /* The coarse clock is read from memory, without asking the kernel. */
    clock_gettime (CLOCK_REALTIME_COARSE, &now);
    if (now.tv_sec < u->since || now.tv_sec - u->since > USE_SECONDS) {
        u->since = now.tv_sec;
        u->burst = 0;
    }
    u->burst += up + down;
    if (u->burst >= USE_BYTES)
        atomic_store_explicit (&u->last, now.tv_sec, memory_order_relaxed);
}

/* The proxy has taken what the app sent. */
void
__wrap_tcp_recved (struct tcp_pcb *pcb, u16_t len)
{
    add (pcb->callback_arg, len, 0);
    __real_tcp_recved (pcb, len);
}

err_t
__wrap_tcp_write (struct tcp_pcb *pcb, const void *data, u16_t len, u8_t flags)
{
    err_t err = __real_tcp_write (pcb, data, len, flags);

    if (err == ERR_OK)
        add (pcb->callback_arg, 0, len);

    return err;
}

err_t
__wrap_udp_sendfrom (struct udp_pcb *pcb, struct pbuf *p, const ip_addr_t *ip,
                     u16_t port)
{
    size_t len = p->tot_len;
    err_t err = __real_udp_sendfrom (pcb, p, ip, port);

    if (err == ERR_OK)
        add (pcb->recv_arg, 0, len);

    return err;
}

int
__wrap_hev_socks5_udp_sendmmsg (HevSocks5UDP *self, HevSocks5UDPMsg *msgv,
                                unsigned int num)
{
    int i, res = __real_hev_socks5_udp_sendmmsg (self, msgv, num);
    size_t len = 0;

    for (i = 0; i < res; i++)
        len += msgv[i].len;
    if (len)
        add (self, len, 0);

    return res;
}

#ifdef ANDROID
#include <jni.h>

JNIEXPORT jboolean JNICALL
Java_app_tunely_vpn_Meter_count (JNIEnv *env, jclass cls, jboolean on)
{
    return tunely_meter_count (on) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_app_tunely_vpn_Meter_next (JNIEnv *env, jclass cls, jbyteArray flow)
{
    uint8_t data[FLOW_LEN];
    int n = tunely_meter_next (data);

    if (n >= 0)
        (*env)->SetByteArrayRegion (env, flow, 0, FLOW_LEN, (jbyte *)data);

    return n;
}

JNIEXPORT void JNICALL
Java_app_tunely_vpn_Meter_owner (JNIEnv *env, jclass cls, jint n, jint uid)
{
    tunely_meter_owner (n, uid);
}

JNIEXPORT jlongArray JNICALL
Java_app_tunely_vpn_Meter_read (JNIEnv *env, jclass cls)
{
    int64_t *all = malloc (MAX_APPS * 4 * sizeof (int64_t));
    jlongArray res = NULL;
    int n;

    if (!all)
        return NULL;
    n = tunely_meter_read (all, MAX_APPS);
    res = (*env)->NewLongArray (env, n * 4);
    if (res)
        (*env)->SetLongArrayRegion (env, res, 0, n * 4, (jlong *)all);
    free (all);

    return res;
}
#endif
