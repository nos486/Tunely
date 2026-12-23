/*
 * The only program in the small Linux that runs Keyhan on a Mac. It is the machine's init.
 *
 * The Mac side (../host) connects to CONTROL_PORT and sends lines; answers come back the same way.
 * Fields are separated by spaces, and text is base64 ("-" when empty).
 *
 *   to here    time <seconds>, module <n> <params>, password <text>, user <id>, client <port> <machine id>,
 *              version <major> <minor> <patch> <build>, info <manufacturer> <model> <os version>,
 *              address <ip>, dns <ip>, server <ip> <id> <name>, connect, text <text>, code <text>,
 *              method <n>, cancel, quit
 *   from here  ready, log <text>, up, address <ip>, server <address> <id> <name>, random <0|1>, want-text <title> <hint>,
 *              want-code <phone>, want-method <bits>, push, register <code>, failed <again 0|1> <text>
 *
 * Each connection to PROXY_PORT is passed on to Keyhan's SOCKS5 proxy. Both ports are vsock ones, which
 * only the Mac program can reach. "agent.tcp" on the kernel's command line makes them TCP ports, to
 * test the machine without a Mac.
 */
#define _GNU_SOURCE
#include "keyhan.h"
#include "tunely-netstack.h"

#include <arpa/inet.h>
#include <errno.h>
#include <linux/vm_sockets.h>
#include <net/if.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define CONTROL_PORT 5000
#define PROXY_PORT 5001
#define SOCKS_PORT 1080
#define MTU 1300
#define SIGN_IN_SECONDS 60
#define PROMPT_SECONDS 300
#define CHANGE_PASSWORD 258
#define MAX_SERVERS 16

static int over_tcp;
static FILE *control;
static pthread_mutex_t control_lock = PTHREAD_MUTEX_INITIALIZER;

/* What the Mac sent. */
static struct
{
    int module, params_length, client_port, server_count, dns_count;
    unsigned char params[1024];
    char password[256];
    int64_t user, machine;
    char address[32];
    char dns[NETSTACK_MAX_DNS][32];
    int version[4];
    char manufacturer[64], model[64], os_version[32];
    struct
    {
        char ip[32], name[96];
        int64_t id;
    } servers[MAX_SERVERS];
} setup = {
    .client_port = 999,
    .version = { 6, 11, 1, 44903 },
    .manufacturer = "Apple",
    .model = "Mac",
    .os_version = "14",
};

/* The last thing the library said about the sign-in. */
typedef enum
{
    NOTHING,
    SIGNED_IN,
    REFUSED,
    LOST,
    CANCELLED,
} Event;
static pthread_mutex_t event_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t event_changed = PTHREAD_COND_INITIALIZER;
static Event event;
static int64_t event_value;
static int asking, stopped, signing_in;

static void
say (const char *format, ...)
{
    va_list args;

    pthread_mutex_lock (&control_lock);
    va_start (args, format);
    vfprintf (control ? control : stderr, format, args);
    va_end (args);
    fputc ('\n', control ? control : stderr);
    fflush (control ? control : stderr);
    pthread_mutex_unlock (&control_lock);
}

static const char digits[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/* s in base64, cut short if out is too small for it. */
static char *
encode (const char *s, char *out, size_t size)
{
    size_t n = strlen (s), o = 0;

    if (n > (size - 1) / 4 * 3)
        n = (size - 1) / 4 * 3;
    if (!n)
        return strcpy (out, "-");
    for (size_t i = 0; i < n; i += 3) {
        uint32_t v = (uint8_t)s[i] << 16 | (i + 1 < n ? (uint8_t)s[i + 1] << 8 : 0) | (i + 2 < n ? (uint8_t)s[i + 2] : 0);
        out[o++] = digits[v >> 18];
        out[o++] = digits[v >> 12 & 63];
        out[o++] = i + 1 < n ? digits[v >> 6 & 63] : '=';
        out[o++] = i + 2 < n ? digits[v & 63] : '=';
    }
    out[o] = 0;
    return out;
}

/* Returns the length; out also gets a zero after it. */
static int
decode (const char *s, void *out, size_t size)
{
    unsigned char *p = out;
    size_t n = 0;
    uint32_t v = 0;
    int bits = 0;

    for (; *s && *s != '=' && n + 1 < size; s++) {
        const char *d = strchr (digits, *s);
        if (!d)
            break;
        v = v << 6 | (uint32_t)(d - digits);
        bits += 6;
        if (bits >= 8)
            p[n++] = (unsigned char)(v >> (bits -= 8));
    }
    p[n] = 0;
    return (int)n;
}

static void
say_log (const char *text)
{
    char b[1400];

    say ("log %s", encode (text, b, sizeof (b)));
}

static void
fail (int again, const char *format, ...)
{
    char text[400], b[600];
    va_list args;

    va_start (args, format);
    vsnprintf (text, sizeof (text), format, args);
    va_end (args);
    say ("failed %d %s", again, encode (text, b, sizeof (b)));
}

/* From the library, on its threads. */

static void
post (Event e, int64_t value)
{
    pthread_mutex_lock (&event_lock);
    event = e;
    event_value = value;
    asking = 0;
    pthread_cond_broadcast (&event_changed);
    pthread_mutex_unlock (&event_lock);
}

static void
on_signed_in (int64_t user)
{
    post (SIGNED_IN, user);
}

static void
on_failed (int64_t code)
{
    post (REFUSED, code);
}

static void
on_stopped (void)
{
    pthread_mutex_lock (&event_lock);
    stopped = 1;
    pthread_cond_broadcast (&event_changed);
    pthread_mutex_unlock (&event_lock);
}

static void
on_disconnected (int retry)
{
    post (LOST, retry);
}

static void
on_ask (void)
{
    pthread_mutex_lock (&event_lock);
    asking = 1;
    pthread_mutex_unlock (&event_lock);
}

static void
on_text_wanted (const char *title, const char *hint)
{
    char a[600], b[600];

    on_ask ();
    say ("want-text %s %s", encode (title, a, sizeof (a)), encode (hint, b, sizeof (b)));
}

static void
on_method_wanted (int methods)
{
    on_ask ();
    say ("want-method %d", methods);
}

static void
on_code_wanted (const char *phone)
{
    char b[200];

    on_ask ();
    say ("want-code %s", encode (phone, b, sizeof (b)));
}

static void
on_push_sent (void)
{
    on_ask ();
    say ("push");
}

static void
on_registration_code (const char *code)
{
    char b[600];

    on_ask ();
    say ("register %s", encode (code, b, sizeof (b)));
}

static const KeyhanEvents callbacks = {
    on_signed_in, on_failed, on_stopped, on_disconnected, on_text_wanted,
    on_method_wanted, on_code_wanted, on_push_sent, on_registration_code, say_log,
};

/* The next event, or NOTHING when the server stays silent. The user gets longer to answer a question. */
static Event
next_event (int64_t *value)
{
    time_t start = time (NULL);

    pthread_mutex_lock (&event_lock);
    while (event == NOTHING && time (NULL) - start < (asking ? PROMPT_SECONDS : SIGN_IN_SECONDS)) {
        struct timespec until = { .tv_sec = time (NULL) + 1 };
        pthread_cond_timedwait (&event_changed, &event_lock, &until);
    }
    Event e = event;
    *value = event_value;
    event = NOTHING;
    pthread_mutex_unlock (&event_lock);
    return e;
}

/* The DNS servers the machine got from the Mac, for when Keyhan names none. */
static int
machine_dns (uint32_t *out)
{
    char line[128], ip[64];
    int n = 0;
    FILE *f = fopen ("/proc/net/pnp", "re");

    while (f && n < NETSTACK_MAX_DNS && fgets (line, sizeof (line), f))
        if (sscanf (line, "nameserver %63s", ip) == 1 && strcmp (ip, "0.0.0.0") && inet_pton (AF_INET, ip, &out[n]) == 1)
            n++;
    if (f)
        fclose (f);
    return n;
}

static int
start_proxy (int fd, const KeyhanPolicies *policies)
{
    NetstackConfig config = { .tun_fd = fd, .mtu = MTU, .port = SOCKS_PORT };

    inet_pton (AF_INET, setup.address, &config.address);
    for (int i = 0; i < setup.dns_count; i++)
        config.dns_count += inet_pton (AF_INET, setup.dns[i], &config.dns[config.dns_count]) == 1;
    for (int i = 0; i < 2 && !setup.dns_count; i++)
        config.dns_count += inet_pton (AF_INET, policies->dns[i], &config.dns[config.dns_count]) == 1;
    if (!config.dns_count)
        config.direct_dns_count = machine_dns (config.direct_dns);

    int id;
    return tunely_netstack_start (&config, &id);
}

static int
packet_sockets (int fds[2])
{
    int size = 1 << 20;

    if (socketpair (AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, fds))
        return -1;
    for (int i = 0; i < 2; i++)
        setsockopt (fds[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof (size));
    return 0;
}

/* The same steps, in the same order, as KeyhanLink.kt. */
static void *
connect_keyhan (void *arg)
{
    static KeyhanPolicies policies;
    int fds[2], error;
    int64_t value;
    char a[128], b[200];

    (void)arg;
    if (packet_sockets (fds))
        return fail (1, "Could not create the packet sockets"), NULL;
    const char *problem = keyhan_load ("/lib/libcore-api.so", &callbacks);
    if (problem)
        return fail (0, "Keyhan's library does not run here: %s", problem), NULL;
    keyhan_set_version (setup.version[0], setup.version[1], setup.version[2], setup.version[3]);
    keyhan_set_client_info (setup.manufacturer, setup.model, setup.os_version);
    if ((error = keyhan_start (setup.address, setup.client_port, fds[0])))
        return fail (1, "Keyhan could not start its tunnel (error %d)", error), NULL;
    if ((error = keyhan_open_licence (setup.module, setup.params, setup.params_length)))
        return fail (0, "Keyhan does not accept this licence file (error %d)", error), NULL;
    /* Never tried again by itself: a wrong password could lock the licence. */
    error = keyhan_password (setup.password);
    memset (setup.password, 0, sizeof (setup.password));
    if (error)
        return fail (0, "Wrong Keyhan password (error %d)", error), NULL;
    if ((error = keyhan_prepare (setup.address, setup.machine)))
        return fail (1, "Keyhan could not prepare the sign-in (error %d)", error), NULL;

    snprintf (a, sizeof (a), "No answer from the Keyhan server");
    int up = 0;
    for (int i = 0; i < setup.server_count && !up; i++) {
        snprintf (b, sizeof (b), "Signing in to %s", setup.servers[i].name[0] ? setup.servers[i].name : setup.servers[i].ip);
        say_log (b);
        pthread_mutex_lock (&event_lock);
        event = NOTHING;
        signing_in = 1;
        pthread_mutex_unlock (&event_lock);
        if (keyhan_sign_in (setup.servers[i].ip, setup.servers[i].id, setup.user)) {
            snprintf (a, sizeof (a), "Keyhan could not reach its server");
            continue;
        }
        switch (next_event (&value)) {
        case SIGNED_IN:
            up = 1;
            break;
        case REFUSED:
            if (value == CHANGE_PASSWORD)
                return fail (0, "The Keyhan server wants a new password. Change it in the Keyhan app first"), NULL;
            snprintf (a, sizeof (a), "The Keyhan server refused the sign-in (code %lld)", (long long)value);
            break;
        case LOST:
            snprintf (a, sizeof (a), "The Keyhan server closed the connection");
            if (!value)
                return fail (0, "%s", a), NULL;
            break;
        case CANCELLED:
            return fail (0, "Keyhan sign-in was cancelled"), NULL;
        case NOTHING:
            break;
        }
        if (!up)
            say_log (a);
    }
    if (!up)
        return fail (1, "%s", a), NULL;

    keyhan_apply_policies (value, &policies);
    if (policies.address[0])
        say ("address %s", policies.address);
    for (int i = 0; i < policies.server_count; i++)
        say ("server %s %lld %s", policies.servers[i].address, (long long)policies.servers[i].id,
             encode (policies.servers[i].name, b, sizeof (b)));
    if (policies.server_count)
        say ("random %d", policies.random);
    if ((error = start_proxy (fds[1], &policies)))
        return fail (1, "Keyhan's proxy could not start (error %d)", error), NULL;
    say ("up");

    for (;;) {
        pthread_mutex_lock (&event_lock);
        while (event == NOTHING)
            pthread_cond_wait (&event_changed, &event_lock);
        Event e = event;
        value = event_value;
        event = NOTHING;
        pthread_mutex_unlock (&event_lock);
        if (e == SIGNED_IN)
            continue; /* signed in again by itself */
        return fail (e != LOST || value, "The Keyhan server ended the connection"), NULL;
    }
}

static int
listen_on (int port)
{
    int on = 1, fd = socket (over_tcp ? AF_INET : AF_VSOCK, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_vm v = { .svm_family = AF_VSOCK, .svm_cid = VMADDR_CID_ANY, .svm_port = (unsigned)port };
    struct sockaddr_in t = { .sin_family = AF_INET, .sin_port = htons ((uint16_t)port) };

    setsockopt (fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof (on));
    if (fd < 0 || bind (fd, over_tcp ? (void *)&t : (void *)&v, over_tcp ? sizeof (t) : sizeof (v)) || listen (fd, 128)) {
        fprintf (stderr, "agent: cannot listen on %d: %s\n", port, strerror (errno));
        reboot (RB_POWER_OFF);
    }
    return fd;
}

static int
write_all (int fd, const char *p, ssize_t n)
{
    while (n > 0) {
        ssize_t w = send (fd, p, (size_t)n, MSG_NOSIGNAL);
        if (w <= 0)
            return -1;
        p += w;
        n -= w;
    }
    return 0;
}

/* Copies both ways between a Mac program's connection and the proxy, until both sides are done. */
static void *
relay (void *arg)
{
    int fds[2] = { (int)(intptr_t)arg, socket (AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0) };
    struct sockaddr_in to = { .sin_family = AF_INET, .sin_port = htons (SOCKS_PORT), .sin_addr.s_addr = htonl (INADDR_LOOPBACK) };
    char *buf = malloc (65536);
    int open[2] = { 1, 1 };

    if (buf && connect (fds[1], (void *)&to, sizeof (to)) == 0) {
        while (open[0] || open[1]) {
            struct pollfd p[2] = { { open[0] ? fds[0] : -1, POLLIN, 0 }, { open[1] ? fds[1] : -1, POLLIN, 0 } };
            if (poll (p, 2, -1) < 0 && errno != EINTR)
                break;
            int broken = 0;
            for (int i = 0; i < 2; i++) {
                if (!p[i].revents)
                    continue;
                ssize_t n = read (fds[i], buf, 65536);
                if (n > 0) {
                    broken |= write_all (fds[!i], buf, n);
                } else {
                    open[i] = 0;
                    shutdown (fds[!i], SHUT_WR);
                    broken |= n < 0;
                }
            }
            if (broken)
                break;
        }
    }
    free (buf);
    close (fds[0]);
    close (fds[1]);
    return NULL;
}

static void
detached (void *(*run) (void *), void *arg, size_t stack)
{
    pthread_t t;
    pthread_attr_t attr;

    pthread_attr_init (&attr);
    pthread_attr_setdetachstate (&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize (&attr, stack);
    if (pthread_create (&t, &attr, run, arg) && run == relay)
        close ((int)(intptr_t)arg);
    pthread_attr_destroy (&attr);
}

static void *
accept_proxy (void *arg)
{
    int listener = (int)(intptr_t)arg;

    for (;;) {
        int fd = accept4 (listener, NULL, NULL, SOCK_CLOEXEC);
        if (fd >= 0)
            detached (relay, (void *)(intptr_t)fd, 128 << 10);
        else
            usleep (10000);
    }
    return NULL;
}

static void
quit (void)
{
    if (signing_in) {
        struct timespec until = { .tv_sec = time (NULL) + 5 };
        keyhan_sign_out ();
        pthread_mutex_lock (&event_lock);
        while (!stopped && pthread_cond_timedwait (&event_changed, &event_lock, &until) == 0)
            ;
        pthread_mutex_unlock (&event_lock);
    }
    reboot (RB_POWER_OFF);
}

static void
answered (void)
{
    pthread_mutex_lock (&event_lock);
    asking = 0;
    pthread_mutex_unlock (&event_lock);
}

/* One line from the Mac. */
static void
command (char *line)
{
    char *word = strtok (line, " \n"), *a = strtok (NULL, " \n"), *b = strtok (NULL, " \n"), *c = strtok (NULL, " \n"), *d = strtok (NULL, " \n");
    static int connecting;

    if (!word)
        return;
#define IS(name, last) (strcmp (word, name) == 0 && (last))
    if (IS ("time", a)) {
        struct timeval now = { .tv_sec = atoll (a) };
        settimeofday (&now, NULL);
    } else if (IS ("module", b)) {
        setup.module = atoi (a);
        setup.params_length = decode (b, setup.params, sizeof (setup.params));
    } else if (IS ("password", a)) {
        decode (a, setup.password, sizeof (setup.password));
    } else if (IS ("user", a)) {
        setup.user = atoll (a);
    } else if (IS ("client", b)) {
        setup.client_port = atoi (a);
        setup.machine = atoll (b);
    } else if (IS ("version", d)) {
        setup.version[0] = atoi (a);
        setup.version[1] = atoi (b);
        setup.version[2] = atoi (c);
        setup.version[3] = atoi (d);
    } else if (IS ("info", c)) {
        decode (a, setup.manufacturer, sizeof (setup.manufacturer));
        decode (b, setup.model, sizeof (setup.model));
        decode (c, setup.os_version, sizeof (setup.os_version));
    } else if (IS ("address", a)) {
        snprintf (setup.address, sizeof (setup.address), "%s", a);
    } else if (IS ("dns", a)) {
        if (setup.dns_count < NETSTACK_MAX_DNS)
            snprintf (setup.dns[setup.dns_count++], sizeof (setup.dns[0]), "%s", a);
    } else if (IS ("server", c)) {
        if (setup.server_count < MAX_SERVERS) {
            int i = setup.server_count++;
            snprintf (setup.servers[i].ip, sizeof (setup.servers[i].ip), "%s", a);
            setup.servers[i].id = atoll (b);
            decode (c, setup.servers[i].name, sizeof (setup.servers[i].name));
        }
    } else if (IS ("connect", !connecting)) {
        connecting = 1;
        detached (connect_keyhan, NULL, 8 << 20);
    } else if (IS ("text", a)) {
        char text[512];
        decode (a, text, sizeof (text));
        answered ();
        keyhan_answer_text (text);
    } else if (IS ("code", a)) {
        char text[512];
        decode (a, text, sizeof (text));
        answered ();
        keyhan_answer_code (text);
    } else if (IS ("method", a)) {
        answered ();
        keyhan_answer_method (atoi (a));
    } else if (IS ("cancel", 1)) {
        post (CANCELLED, 0);
    } else if (IS ("quit", 1)) {
        quit ();
    }
}

static void
set_up_machine (void)
{
    char line[1024] = "";

    mount ("proc", "/proc", "proc", 0, NULL);
    mount ("dev", "/dev", "devtmpfs", 0, NULL);
    mount ("tmp", "/tmp", "tmpfs", 0, NULL);
    FILE *f = fopen ("/proc/cmdline", "re");
    if (f) {
        over_tcp = fgets (line, sizeof (line), f) && strstr (line, "agent.tcp") != NULL;
        fclose (f);
    }
    int fd = socket (AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct ifreq lo = { .ifr_name = "lo", .ifr_flags = IFF_UP | IFF_RUNNING };
    ioctl (fd, SIOCSIFFLAGS, &lo);
    close (fd);
}

int
main (void)
{
    static char line[4096];

    set_up_machine ();
    detached (accept_proxy, (void *)(intptr_t)listen_on (PROXY_PORT), 64 << 10);
    int fd = accept4 (listen_on (CONTROL_PORT), NULL, NULL, SOCK_CLOEXEC);
    FILE *in = fdopen (fd, "r");
    control = fdopen (dup (fd), "w");
    say ("ready");
    while (in && fgets (line, sizeof (line), in))
        command (line);
    quit (); /* the Mac program is gone */
}
