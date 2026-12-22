/*
 * A libc.so for libraries built for Android, on top of glibc. See bionic.py for how names reach it.
 *
 * Only what differs between the two is here: Android's locks and semaphores are smaller than
 * glibc's, its stdout and stderr are elements of an array, and a few constants have other values.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <pthread.h>
#include <semaphore.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/select.h>
#include <time.h>
#include <unistd.h>

/* The strerror_r that returns a number, which <string.h> hides behind GNU's. */
int __xpg_strerror_r (int error, char *buf, size_t size);

extern void *bionic_table[];
extern const char bionic_names[];

#define ANDROID_FILE_SIZE 152
char c___sF[3 * ANDROID_FILE_SIZE];
__asm__ (".symver c___sF, __sF@LIBC");

/* Runs before the constructors of the libraries that use this one. */
__attribute__ ((constructor)) static void
find_functions (void)
{
    void *libs[] = { dlopen ("libc.so.6", RTLD_NOW), dlopen ("libm.so.6", RTLD_NOW) };
    int i = 0;

    for (const char *n = bionic_names; *n; n += strlen (n) + 1, i++) {
        for (int k = 0; k < 2 && !bionic_table[i]; k++)
            bionic_table[i] = libs[k] ? dlsym (libs[k], n) : NULL;
        if (!bionic_table[i]) {
            fprintf (stderr, "bionic: glibc has no %s\n", n);
            _exit (127);
        }
    }
}

static FILE *
file (void *f)
{
    uintptr_t at = (uintptr_t)f - (uintptr_t)c___sF;

    if (at >= sizeof (c___sF))
        return f;
    return at < ANDROID_FILE_SIZE ? stdin : at < 2 * ANDROID_FILE_SIZE ? stdout : stderr;
}

int
c_fprintf (void *f, const char *format, ...)
{
    va_list args;

    va_start (args, format);
    int n = vfprintf (file (f), format, args);
    va_end (args);
    return n;
}

int
c_vfprintf (void *f, const char *format, va_list args)
{
    return vfprintf (file (f), format, args);
}

int
c_fputc (int c, void *f)
{
    return fputc (c, file (f));
}

int
c_fputs (const char *s, void *f)
{
    return fputs (s, file (f));
}

size_t
c_fwrite (const void *p, size_t size, size_t count, void *f)
{
    return fwrite (p, size, count, file (f));
}

int
c_fflush (void *f)
{
    return fflush (f ? file (f) : NULL);
}

int *
c___errno (void)
{
    return &errno;
}

/* There are no Android properties here. */
int
c___system_property_get (const char *name, char *value)
{
    (void)name;
    value[0] = 0;
    return 0;
}

void
c_android_set_abort_message (const char *message)
{
    fprintf (stderr, "keyhan: %s\n", message);
}

void
c___assert2 (const char *path, int line, const char *function, const char *what)
{
    fprintf (stderr, "keyhan: %s:%d: %s: %s\n", path, line, function, what);
    abort ();
}

size_t
c___strlen_chk (const char *s, size_t size)
{
    size_t n = strnlen (s, size);

    if (n == size)
        abort ();
    return n;
}

ssize_t
c___write_chk (int fd, const void *p, size_t count, size_t size)
{
    if (count > size)
        abort ();
    return write (fd, p, count);
}

void
c___FD_SET_chk (int fd, fd_set *set, size_t size)
{
    if (fd < 0 || fd >= FD_SETSIZE || size < sizeof (fd_set))
        abort ();
    FD_SET (fd, set);
}

int
c_strerror_r (int error, char *buf, size_t size)
{
    return __xpg_strerror_r (error, buf, size);
}

long
c_sysconf (int name)
{
    switch (name) {
    case 0x27:
    case 0x28:
        return sysconf (_SC_PAGESIZE);
    case 0x60:
        return sysconf (_SC_NPROCESSORS_CONF);
    case 0x61:
        return sysconf (_SC_NPROCESSORS_ONLN);
    default:
        errno = EINVAL;
        return -1;
    }
}

/* Android has ai_canonname before ai_addr. */
static void
swap_fields (struct addrinfo *a)
{
    for (; a; a = a->ai_next) {
        void *addr = a->ai_addr;
        a->ai_addr = (void *)a->ai_canonname;
        a->ai_canonname = addr;
    }
}

int
c_getaddrinfo (const char *host, const char *service, const struct addrinfo *hints, struct addrinfo **out)
{
    struct addrinfo h = { 0 };

    if (hints) {
        int f = hints->ai_flags;
        h.ai_flags = (f & 7) | (f & 0x8 ? AI_NUMERICSERV : 0) | (f & 0x400 ? AI_ADDRCONFIG : 0)
                     | (f & 0x800 ? AI_V4MAPPED : 0);
        h.ai_family = hints->ai_family;
        h.ai_socktype = hints->ai_socktype;
        h.ai_protocol = hints->ai_protocol;
    }
    int error = getaddrinfo (host, service, hints ? &h : NULL, out);
    if (!error)
        swap_fields (*out);
    return error;
}

void
c_freeaddrinfo (struct addrinfo *a)
{
    swap_fields (a);
    freeaddrinfo (a);
}

/*
 * Android's locks are too small, and not aligned enough, to hold glibc's. Each holds a pointer to a
 * real one instead, made the first time it is used, because a lock may be set up by its initial
 * value alone: zero, or for a mutex its kind in bits 14 and 15 of the first word.
 */
static void **
slot (void *lock)
{
    return (void **)(((uintptr_t)lock + 7) & ~(uintptr_t)7);
}

static void *
keep (void **s, void *seen, void *made)
{
    if (__atomic_compare_exchange_n (s, &seen, made, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE))
        return made;
    free (made);
    return seen;
}

static void *
allocate (size_t size)
{
    void *p = calloc (1, size);

    if (!p)
        abort ();
    return p;
}

#define MADE(p) ((uintptr_t)(p) > UINT32_MAX)

static pthread_mutex_t *
mutex (void *lock)
{
    uint32_t first = __atomic_load_n ((uint32_t *)lock, __ATOMIC_ACQUIRE);
    void *p = __atomic_load_n (slot (lock), __ATOMIC_ACQUIRE);

    if (MADE (p))
        return p;
    pthread_mutexattr_t attr;
    pthread_mutexattr_init (&attr);
    pthread_mutexattr_settype (&attr, first == 0x4000   ? PTHREAD_MUTEX_RECURSIVE
                                      : first == 0x8000 ? PTHREAD_MUTEX_ERRORCHECK
                                                        : PTHREAD_MUTEX_NORMAL);
    pthread_mutex_t *m = allocate (sizeof (*m));
    pthread_mutex_init (m, &attr);
    return keep (slot (lock), p, m);
}

static pthread_cond_t *
cond (void *lock)
{
    void *p = __atomic_load_n (slot (lock), __ATOMIC_ACQUIRE);

    return MADE (p) ? p : keep (slot (lock), p, allocate (sizeof (pthread_cond_t)));
}

static pthread_rwlock_t *
rwlock (void *lock)
{
    void *p = __atomic_load_n (slot (lock), __ATOMIC_ACQUIRE);

    return MADE (p) ? p : keep (slot (lock), p, allocate (sizeof (pthread_rwlock_t)));
}

int
c_pthread_mutex_init (void *lock, const pthread_mutexattr_t *attr)
{
    pthread_mutex_t *m = allocate (sizeof (*m));

    *slot (lock) = m;
    return pthread_mutex_init (m, attr);
}

int
c_pthread_mutex_destroy (void *lock)
{
    pthread_mutex_t *m = mutex (lock);
    int error = pthread_mutex_destroy (m);

    if (!error) {
        *slot (lock) = NULL;
        free (m);
    }
    return error;
}

int
c_pthread_mutex_lock (void *lock)
{
    return pthread_mutex_lock (mutex (lock));
}

int
c_pthread_mutex_trylock (void *lock)
{
    return pthread_mutex_trylock (mutex (lock));
}

int
c_pthread_mutex_unlock (void *lock)
{
    return pthread_mutex_unlock (mutex (lock));
}

int
c_pthread_cond_wait (void *c, void *lock)
{
    return pthread_cond_wait (cond (c), mutex (lock));
}

int
c_pthread_cond_timedwait (void *c, void *lock, const struct timespec *until)
{
    return pthread_cond_timedwait (cond (c), mutex (lock), until);
}

int
c_pthread_cond_signal (void *c)
{
    return pthread_cond_signal (cond (c));
}

int
c_pthread_cond_broadcast (void *c)
{
    return pthread_cond_broadcast (cond (c));
}

int
c_pthread_cond_destroy (void *c)
{
    pthread_cond_t *p = cond (c);

    pthread_cond_destroy (p);
    *slot (c) = NULL;
    free (p);
    return 0;
}

int
c_pthread_rwlock_rdlock (void *lock)
{
    return pthread_rwlock_rdlock (rwlock (lock));
}

int
c_pthread_rwlock_wrlock (void *lock)
{
    return pthread_rwlock_wrlock (rwlock (lock));
}

int
c_pthread_rwlock_unlock (void *lock)
{
    return pthread_rwlock_unlock (rwlock (lock));
}

int
c_sem_init (void *s, int shared, unsigned value)
{
    sem_t *p = allocate (sizeof (*p));

    *slot (s) = p;
    return sem_init (p, shared, value);
}

int
c_sem_destroy (void *s)
{
    sem_t *p = *slot (s);
    int error = sem_destroy (p);

    *slot (s) = NULL;
    free (p);
    return error;
}

int
c_sem_post (void *s)
{
    return sem_post (*slot (s));
}

int
c_sem_wait (void *s)
{
    return sem_wait (*slot (s));
}

int
c_sem_timedwait (void *s, const struct timespec *until)
{
    return sem_timedwait (*slot (s), until);
}

int
c_sem_getvalue (void *s, int *value)
{
    return sem_getvalue (*slot (s), value);
}

#include "bionic-symbols.h"
