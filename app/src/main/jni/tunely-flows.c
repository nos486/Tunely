/*
 * Remembers which app connection each of hev-socks5-tunnel's SOCKS connections carries.
 *
 * Tunely's SOCKS front (DnsFront.kt) sees every connection come from hev on 127.0.0.1, so it can't
 * tell which app it belongs to. While tracking is on, each SOCKS socket is bound to a loopback port
 * before it connects, and that port is noted here with the app's own addresses. The front looks its
 * client's port up and asks Android who owns that connection (AppRouter.kt).
 *
 * hev_socks5_session_bind is replaced at link time (--wrap in Android.mk), so the submodule stays
 * untouched. While tracking is off, only the original function runs.
 */

#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include <lwip/tcp.h>
#include <lwip/udp.h>

#include <hev-task.h>
#include <hev-task-mutex.h>

#include "hev-socks5-session-tcp.h"
#include "hev-socks5-session-udp.h"

#include "tunely-flows.h"

typedef struct
{
    uint8_t data[FLOW_LEN];
} Flow;

static atomic_int tracking;
static Flow *flows; /* by SOCKS client port, allocated the first time tracking is turned on */
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

int __real_hev_socks5_session_bind (HevSocks5 *self, int fd,
                                    const struct sockaddr *dest);

int
tunely_flows_track (int on)
{
    int ok = 1;

    pthread_mutex_lock (&lock);
    if (on && !flows)
        flows = calloc (65536, sizeof (Flow));
    if (on && !flows)
        ok = 0;
    atomic_store (&tracking, on && ok);
    pthread_mutex_unlock (&lock);

    return ok;
}

/* Moves the flow behind SOCKS client port into out, so a reused port never finds an old one.
   Returns 0 if there is none. */
int
tunely_flows_take (int port, uint8_t out[FLOW_LEN])
{
    int found = 0;

    if (port <= 0 || port > 65535)
        return 0;

    pthread_mutex_lock (&lock);
    if (flows && flows[port].data[0]) {
        memcpy (out, flows[port].data, FLOW_LEN);
        flows[port].data[0] = 0;
        found = 1;
    }
    pthread_mutex_unlock (&lock);

    return found;
}

static int
put_ip (uint8_t *to, const ip_addr_t *ip)
{
    if (IP_IS_V4 (ip)) {
        memcpy (to, ip_2_ip4 (ip), 4);
        return 4;
    }
    memcpy (to, ip_2_ip6 (ip)->addr, 16);
    return 16;
}

static void
put_flow (uint8_t *f, int proto, const ip_addr_t *app, uint16_t app_port,
          const ip_addr_t *target, uint16_t target_port)
{
    memset (f, 0, FLOW_LEN);
    f[0] = proto;
    f[1] = put_ip (f + 6, app);
    f[2] = app_port >> 8;
    f[3] = app_port & 0xff;
    f[4] = target_port >> 8;
    f[5] = target_port & 0xff;
    put_ip (f + 22, target);
}

int
tunely_flow_of (HevSocks5 *self, uint8_t out[FLOW_LEN])
{
    if (HEV_OBJECT_GET_CLASS (self) == HEV_SOCKS5_SESSION_TCP_TYPE) {
        struct tcp_pcb *pcb = HEV_SOCKS5_SESSION_TCP (self)->pcb;
        if (!pcb)
            return 0;
        put_flow (out, IPPROTO_TCP, &pcb->remote_ip, pcb->remote_port,
                  &pcb->local_ip, pcb->local_port);
    } else {
        struct udp_pcb *pcb = HEV_SOCKS5_SESSION_UDP (self)->pcb;
        if (!pcb)
            return 0;
        put_flow (out, IPPROTO_UDP, &pcb->remote_ip, pcb->remote_port,
                  &pcb->local_ip, pcb->local_port);
    }

    return 1;
}

/* Binds fd to a free loopback port and returns it, or 0. */
static int
bind_loopback (int fd)
{
    struct sockaddr_storage ss;
    socklen_t len = sizeof (ss);

    if (getsockname (fd, (struct sockaddr *)&ss, &len) < 0)
        return 0;

    if (ss.ss_family == AF_INET6) {
        struct sockaddr_in6 *a = (struct sockaddr_in6 *)&ss;
        static const uint8_t mapped[16] = { [10] = 0xff, [11] = 0xff,
                                            [12] = 127, [15] = 1 };
        memcpy (&a->sin6_addr, mapped, 16);
        a->sin6_port = 0;
        len = sizeof (*a);
    } else if (ss.ss_family == AF_INET) {
        struct sockaddr_in *a = (struct sockaddr_in *)&ss;
        a->sin_addr.s_addr = htonl (INADDR_LOOPBACK);
        a->sin_port = 0;
        len = sizeof (*a);
    } else {
        return 0;
    }

    if (bind (fd, (struct sockaddr *)&ss, len) < 0)
        return 0;
    len = sizeof (ss);
    if (getsockname (fd, (struct sockaddr *)&ss, &len) < 0)
        return 0;

    return ntohs (ss.ss_family == AF_INET6 ?
                      ((struct sockaddr_in6 *)&ss)->sin6_port :
                      ((struct sockaddr_in *)&ss)->sin_port);
}

int
__wrap_hev_socks5_session_bind (HevSocks5 *self, int fd,
                                const struct sockaddr *dest)
{
    socklen_t len = sizeof (int);
    int type = 0;
    int port;
    Flow f;

    if (__real_hev_socks5_session_bind (self, fd, dest) < 0)
        return -1;
    if (!atomic_load (&tracking))
        return 0;
    /* A UDP session binds its datagram socket too; the front goes by the TCP one. */
    if (getsockopt (fd, SOL_SOCKET, SO_TYPE, &type, &len) < 0 ||
        type != SOCK_STREAM)
        return 0;

    if (!tunely_flow_of (self, f.data))
        return 0;

    /* Without a port the front can't identify the app and uses the default connection. */
    port = bind_loopback (fd);
    if (port) {
        pthread_mutex_lock (&lock);
        flows[port] = f;
        pthread_mutex_unlock (&lock);
    }

    return 0;
}

#ifdef ANDROID
#include <jni.h>

JNIEXPORT jboolean JNICALL
Java_app_tunely_vpn_Flows_track (JNIEnv *env, jclass cls, jboolean on)
{
    return tunely_flows_track (on) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_app_tunely_vpn_Flows_take (JNIEnv *env, jclass cls, jint port)
{
    uint8_t data[FLOW_LEN];
    jbyteArray res;

    if (!tunely_flows_take (port, data))
        return NULL;
    res = (*env)->NewByteArray (env, FLOW_LEN);
    if (res)
        (*env)->SetByteArrayRegion (env, res, 0, FLOW_LEN, (jbyte *)data);

    return res;
}
#endif
