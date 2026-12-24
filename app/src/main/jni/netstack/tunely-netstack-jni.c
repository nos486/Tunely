/* The natives of app.tunely.tunnel.Netstack. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include "tunely-netstack.h"
#ifdef TUNELY_KQUEUE
#include "kqueue.h"
#endif

#define EXPORT(ret, name) \
    JNIEXPORT ret JNICALL Java_app_tunely_tunnel_Netstack_##name

/*
 * Two connected sockets that pass whole packets, standing in for a VPN interface: one end goes to
 * the tunnel library, which reads and writes it like a tun device, the other to the netstack.
 * Returns { library's end, netstack's end, inode of the library's end }, or null.
 */
EXPORT (jlongArray, pair) (JNIEnv *env, jclass cls)
{
    int fds[2];
    struct stat st;

    (void)cls;
    int size = 1 << 20;
#ifdef TUNELY_KQUEUE
    if (socketpair (AF_UNIX, SOCK_DGRAM, 0, fds))
        return NULL;
    /* On a Mac packets wait at the receiving end, which has room for two or three by itself. */
    for (int i = 0; i < 2; i++)
        setsockopt (quiet_socket (fds[i]), SOL_SOCKET, SO_RCVBUF, &size, sizeof (size));
#else
    if (socketpair (AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, fds))
        return NULL;
#endif
    for (int i = 0; i < 2; i++)
        setsockopt (fds[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof (size));

    jlongArray out = fstat (fds[0], &st) ? NULL : (*env)->NewLongArray (env, 3);
    if (!out) {
        close (fds[0]);
        close (fds[1]);
        return NULL;
    }
    jlong values[3] = { fds[0], fds[1], (jlong)st.st_ino };
    (*env)->SetLongArrayRegion (env, out, 0, 3, values);
    return out;
}

/*
 * Closes fd if it is still the socket with this inode (0: whatever it is). The library is given its
 * end for good and may have closed it already, and by then the number may belong to another file.
 */
EXPORT (void, release) (JNIEnv *env, jclass cls, jint fd, jlong inode)
{
    struct stat st;

    (void)env;
    (void)cls;
    if (inode == 0 || (fstat (fd, &st) == 0 && S_ISSOCK (st.st_mode) && (jlong)st.st_ino == inode))
        close (fd);
}

#define MAX_PACKET 2048

/*
 * Waits up to timeout ms for one packet and puts it at buf[offset]. Returns its length, 0 if none
 * came, or -1 once the socket is shut down.
 */
EXPORT (jint, read) (JNIEnv *env, jclass cls, jint fd, jbyteArray buf, jint offset, jint timeout)
{
    struct pollfd p = { .fd = fd, .events = POLLIN };
    jbyte packet[MAX_PACKET];
    ssize_t n;

    (void)cls;
    n = recv (fd, packet, sizeof (packet), MSG_DONTWAIT);
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        if (poll (&p, 1, timeout) <= 0)
            return 0;
        n = recv (fd, packet, sizeof (packet), MSG_DONTWAIT);
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR))
            return 0;
    }
    if (n <= 0)
        return -1;
    (*env)->SetByteArrayRegion (env, buf, offset, (jsize)n, packet);
    return (jint)n;
}

/* Sends one packet. A full queue drops it, like a busy link. */
EXPORT (void, write) (JNIEnv *env, jclass cls, jint fd, jbyteArray buf, jint offset, jint length)
{
    jbyte packet[MAX_PACKET];

    (void)cls;
    if (length <= 0 || length > MAX_PACKET)
        return;
    (*env)->GetByteArrayRegion (env, buf, offset, length, packet);
    if ((*env)->ExceptionCheck (env))
        return;
    if (send (fd, packet, (size_t)length, MSG_DONTWAIT | MSG_NOSIGNAL) < 0) {
        /* Dropped. */
    }
}

/* Makes read return -1, also in a thread that is waiting in it. */
EXPORT (void, shutdown) (JNIEnv *env, jclass cls, jint fd)
{
    (void)env;
    (void)cls;
    shutdown (fd, SHUT_RDWR);
}

static int
read_addresses (JNIEnv *env, jobjectArray list, uint32_t *out)
{
    int count = 0;
    jsize n = (*env)->GetArrayLength (env, list);

    for (jsize i = 0; i < n && count < NETSTACK_MAX_DNS; i++) {
        jstring s = (*env)->GetObjectArrayElement (env, list, i);
        const char *text = s ? (*env)->GetStringUTFChars (env, s, NULL) : NULL;
        if (text) {
            count += inet_pton (AF_INET, text, &out[count]) == 1;
            (*env)->ReleaseStringUTFChars (env, s, text);
        }
        (*env)->DeleteLocalRef (env, s);
    }
    return count;
}

/* Returns the id for stop and stats, or an errno value below 0. */
EXPORT (jint, start) (JNIEnv *env, jclass cls, jint fd, jstring address, jint mtu, jint port,
                      jobjectArray dns, jobjectArray direct_dns)
{
    NetstackConfig config = { .tun_fd = fd, .mtu = mtu, .port = port };

    (void)cls;
    const char *text = (*env)->GetStringUTFChars (env, address, NULL);
    if (!text)
        return -ENOMEM;
    int id = 0, err, ok = inet_pton (AF_INET, text, &config.address) == 1;
    (*env)->ReleaseStringUTFChars (env, address, text);
    if (!ok)
        return -EINVAL;

    config.dns_count = read_addresses (env, dns, config.dns);
    config.direct_dns_count = read_addresses (env, direct_dns, config.direct_dns);
    err = tunely_netstack_start (&config, &id);
    return err ? -err : id;
}

EXPORT (void, stop) (JNIEnv *env, jclass cls, jint id)
{
    (void)env;
    (void)cls;
    tunely_netstack_stop (id);
}

/* { bytes sent, bytes received } since the start, or null if it is not running. */
EXPORT (jlongArray, stats) (JNIEnv *env, jclass cls, jint id)
{
    uint64_t sent = 0, received = 0;

    (void)cls;
    if (!tunely_netstack_stats (id, &sent, &received))
        return NULL;
    jlongArray out = (*env)->NewLongArray (env, 2);
    if (out) {
        jlong values[2] = { (jlong)sent, (jlong)received };
        (*env)->SetLongArrayRegion (env, out, 0, 2, values);
    }
    return out;
}
