/* The natives of app.tunely.keyhan.Netstack. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <jni.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include "tunely-netstack.h"

#define EXPORT(ret, name) \
    JNIEXPORT ret JNICALL Java_app_tunely_keyhan_Netstack_##name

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
    if (socketpair (AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, fds))
        return NULL;

    int size = 1 << 20;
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

/* Returns 0, or an errno value. */
EXPORT (jint, start) (JNIEnv *env, jclass cls, jint fd, jstring address, jint mtu, jint port,
                      jobjectArray dns, jobjectArray direct_dns)
{
    NetstackConfig config = { .tun_fd = fd, .mtu = mtu, .port = port };

    (void)cls;
    const char *text = (*env)->GetStringUTFChars (env, address, NULL);
    if (!text)
        return ENOMEM;
    int ok = inet_pton (AF_INET, text, &config.address) == 1;
    (*env)->ReleaseStringUTFChars (env, address, text);
    if (!ok)
        return EINVAL;

    config.dns_count = read_addresses (env, dns, config.dns);
    config.direct_dns_count = read_addresses (env, direct_dns, config.direct_dns);
    return tunely_netstack_start (&config);
}

EXPORT (void, stop) (JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    tunely_netstack_stop ();
}

/* { bytes sent, bytes received } since the start. */
EXPORT (jlongArray, stats) (JNIEnv *env, jclass cls)
{
    uint64_t sent = 0, received = 0;

    (void)cls;
    tunely_netstack_stats (&sent, &received);
    jlongArray out = (*env)->NewLongArray (env, 2);
    if (out) {
        jlong values[2] = { (jlong)sent, (jlong)received };
        (*env)->SetLongArrayRegion (env, out, 0, 2, values);
    }
    return out;
}
