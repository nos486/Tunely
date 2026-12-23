/*
 * Loads Keyhan's Android library and calls it.
 *
 * The library talks to Java only, through JNI, so this file plays the part of the Java side: it
 * hands the library a table of JNI functions that work on the few classes in
 * app/src/main/java/com/ppnetsec/corejni. A JNI function that isn't here stops the program with
 * its number, rather than going on with a wrong answer.
 */
#define _GNU_SOURCE
#include "keyhan.h"

#include <dlfcn.h>
#include <jni.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define PACKAGE "com/ppnetsec/corejni/"

typedef enum
{
    CLASS,
    TEXT,
    BYTES,
    LONGS,
    OBJECTS,
    INSTANCE,
} Kind;

/* Any Java object. Those the library makes are few and small, and are kept until the end, except text. */
typedef struct Object
{
    Kind kind;
    char class[64];
    int length;
    union
    {
        char *text;
        jbyte *bytes;
        jlong *longs;
        struct Object **objects;
    };
    /* INSTANCE: what its constructor or setters were given. */
    KeyhanPolicies *policies;
    KeyhanServer server;
    struct Object *simple, *pat;
} Object;

typedef struct
{
    char name[64];
    char args[128]; /* one letter each, as in the signature, with L for every object */
} Method;

static const KeyhanEvents *events;
static JNIEnv env;
static JavaVM vm;
static Object self = { .kind = INSTANCE, .class = PACKAGE "CoreJniWrapper" };
static struct
{
    char name[64];
    void *function;
} natives[64];
static int native_count;

static void *
allocate (size_t size)
{
    void *p = calloc (1, size ? size : 1);

    if (!p)
        abort ();
    return p;
}

static Object *
object (Kind kind, const char *class)
{
    Object *o = allocate (sizeof (*o));

    o->kind = kind;
    snprintf (o->class, sizeof (o->class), "%s", class);
    return o;
}

static Object *
text_object (const char *s)
{
    Object *o = object (TEXT, "java/lang/String");

    o->text = strdup (s ? s : "");
    o->length = (int)strlen (o->text);
    return o;
}

static const char *
text_of (void *o)
{
    return o ? ((Object *)o)->text : "";
}

static Object *
bytes_object (const void *p, int length)
{
    Object *o = object (BYTES, "[B");

    o->bytes = allocate (length);
    o->length = length;
    memcpy (o->bytes, p, length);
    return o;
}

/* What the library calls on the Java side. */

static int
is (const Method *m, const char *name)
{
    return strcmp (m->name, name) == 0;
}

static void
call (Object *o, const Method *m, const jvalue *a)
{
    if (o == &self) {
        if (is (m, "nativeAuthenticationSucceededCallback"))
            events->signed_in (a[1].j);
        else if (is (m, "nativeAuthenticationFailedCallback"))
            events->failed (a[1].j);
        else if (is (m, "nativeAuthenticationStoppedCallback"))
            events->stopped ();
        else if (is (m, "nativeServerDisconnectCallback"))
            events->disconnected (a[1].i);
        else if (is (m, "nativeDialogGetStringCallback"))
            events->text_wanted (text_of (a[0].l), text_of (a[1].l));
        else if (is (m, "nativeSelectMfaCallback"))
            events->method_wanted (a[0].i);
        else if (is (m, "nativeSendOtpCallback"))
            events->code_wanted (text_of (a[0].l));
        else if (is (m, "nativeSendPushCallback"))
            events->push_sent ();
        else if (is (m, "nativeSendQrCode"))
            events->registration_code (text_of (a[0].l));
        else if (is (m, "nativeLogMessageCallback"))
            events->log (text_of (a[1].l));
        return;
    }
    if (!o)
        return;
    if (!o->policies)
        o->policies = allocate (sizeof (*o->policies));
    KeyhanPolicies *p = o->policies;
    if (is (m, "setVip")) {
        snprintf (p->address, sizeof (p->address), "%s", text_of (a[0].l));
    } else if (is (m, "setClientDns")) {
        for (int i = 0; i < 2 && a[0].i; i++)
            snprintf (p->dns[i], sizeof (p->dns[i]), "%s", text_of (a[1 + i].l));
    } else if (is (m, "setRandomServerOrder")) {
        p->random = a[0].i;
    } else if (is (m, "setPatAddresses")) {
        o->pat = (Object *)a[0].l;
    }
}

static void
construct (Object *o, const jvalue *a)
{
    if (strcmp (o->class, PACKAGE "KipsPolicies") == 0) {
        o->simple = (Object *)a[0].l;
    } else if (strcmp (o->class, PACKAGE "ServerNeighborInfo") == 0) {
        o->server.id = a[0].j;
        snprintf (o->server.name, sizeof (o->server.name), "%s", text_of (a[1].l));
        snprintf (o->server.address, sizeof (o->server.address), "%s", text_of (a[2].l));
    } else if (strcmp (o->class, PACKAGE "ServerNeighborPolicies") == 0) {
        Object *list = (Object *)a[0].l;
        o->policies = allocate (sizeof (*o->policies));
        for (int i = 0; list && i < list->length && o->policies->server_count < KEYHAN_MAX_SERVERS; i++)
            if (list->objects[i] && list->objects[i]->server.address[0])
                o->policies->servers[o->policies->server_count++] = list->objects[i]->server;
    }
}

/* The JNI functions. */

static void
read_arguments (const Method *m, va_list list, jvalue *out)
{
    for (int i = 0; m->args[i] && i < 16; i++) {
        switch (m->args[i]) {
        case 'J':
            out[i].j = va_arg (list, jlong);
            break;
        case 'L':
            out[i].l = va_arg (list, jobject);
            break;
        case 'F':
        case 'D':
            out[i].d = va_arg (list, double);
            break;
        default:
            out[i].i = va_arg (list, jint);
        }
    }
}

static jint JNICALL
GetVersion (JNIEnv *e)
{
    return JNI_VERSION_1_6;
}

static jclass JNICALL
FindClass (JNIEnv *e, const char *name)
{
    return (jclass)object (CLASS, name);
}

static jclass JNICALL
GetObjectClass (JNIEnv *e, jobject o)
{
    return (jclass)object (CLASS, ((Object *)o)->class);
}

static jobject JNICALL
NewRef (JNIEnv *e, jobject o)
{
    return o;
}

static void JNICALL
DeleteGlobalRef (JNIEnv *e, jobject o)
{
}

/* The library asks before using an object of its own. */
static jobjectRefType JNICALL
GetObjectRefType (JNIEnv *e, jobject o)
{
    return o ? JNIGlobalRefType : JNIInvalidRefType;
}

static void JNICALL
DeleteLocalRef (JNIEnv *e, jobject ref)
{
    Object *o = (Object *)ref;

    /* Log lines come all the time; the rest is not worth counting references for. */
    if (o && o->kind == TEXT) {
        free (o->text);
        free (o);
    }
}

static jboolean JNICALL
IsSameObject (JNIEnv *e, jobject a, jobject b)
{
    return a == b;
}

static jmethodID JNICALL
GetMethodID (JNIEnv *e, jclass class, const char *name, const char *signature)
{
    Method *m = allocate (sizeof (*m));
    size_t n = 0;

    snprintf (m->name, sizeof (m->name), "%s", name);
    for (const char *s = signature + 1; *s && *s != ')' && n < sizeof (m->args) - 1; s++) {
        int array = 0;
        for (; *s == '['; s++)
            array = 1;
        if (*s == 'L') {
            array = 1;
            s = strchr (s, ';');
            if (!s)
                break;
        }
        m->args[n++] = array ? 'L' : *s;
    }
    return (jmethodID)m;
}

static jfieldID JNICALL
GetStaticFieldID (JNIEnv *e, jclass class, const char *name, const char *signature)
{
    return (jfieldID)strdup (name);
}

/* What the library is told about this client, set from the Mac. Defaults are what the sample used
 * before these could be set. */
static int client_version[4] = { 6, 11, 1, 44903 };
static char client_manufacturer[64] = "Apple";
static char client_model[64] = "Mac";
static char client_os_version[32] = "14";

void
keyhan_set_version (int major, int minor, int patch, int build)
{
    client_version[0] = major;
    client_version[1] = minor;
    client_version[2] = patch;
    client_version[3] = build;
}

void
keyhan_set_client_info (const char *manufacturer, const char *model, const char *os_version)
{
    if (manufacturer && *manufacturer)
        snprintf (client_manufacturer, sizeof (client_manufacturer), "%s", manufacturer);
    if (model && *model)
        snprintf (client_model, sizeof (client_model), "%s", model);
    if (os_version && *os_version)
        snprintf (client_os_version, sizeof (client_os_version), "%s", os_version);
}

/* android.os.Build: MANUFACTURER, MODEL and VERSION.RELEASE, which the server may be told. */
static jobject JNICALL
GetStaticObjectField (JNIEnv *e, jclass class, jfieldID field)
{
    const char *name = (const char *)field;

    return (jobject)text_object (strcmp (name, "MANUFACTURER") == 0 ? client_manufacturer
                                 : strcmp (name, "MODEL") == 0      ? client_model
                                                                    : client_os_version);
}

static void JNICALL
CallVoidMethodA (JNIEnv *e, jobject o, jmethodID m, const jvalue *args)
{
    call ((Object *)o, (Method *)m, args);
}

static void JNICALL
CallVoidMethodV (JNIEnv *e, jobject o, jmethodID m, va_list list)
{
    jvalue args[16] = { 0 };

    read_arguments ((Method *)m, list, args);
    call ((Object *)o, (Method *)m, args);
}

static void JNICALL
CallVoidMethod (JNIEnv *e, jobject o, jmethodID m, ...)
{
    va_list list;

    va_start (list, m);
    CallVoidMethodV (e, o, m, list);
    va_end (list);
}

static jobject JNICALL
NewObjectA (JNIEnv *e, jclass class, jmethodID m, const jvalue *args)
{
    Object *o = object (INSTANCE, ((Object *)class)->class);

    construct (o, args);
    return (jobject)o;
}

static jobject JNICALL
NewObjectV (JNIEnv *e, jclass class, jmethodID m, va_list list)
{
    jvalue args[16] = { 0 };

    read_arguments ((Method *)m, list, args);
    return NewObjectA (e, class, m, args);
}

static jobject JNICALL
NewObject (JNIEnv *e, jclass class, jmethodID m, ...)
{
    va_list list;

    va_start (list, m);
    jobject o = NewObjectV (e, class, m, list);
    va_end (list);
    return o;
}

static jstring JNICALL
NewStringUTF (JNIEnv *e, const char *s)
{
    return s ? (jstring)text_object (s) : NULL;
}

static const char *JNICALL
GetStringUTFChars (JNIEnv *e, jstring s, jboolean *copied)
{
    if (copied)
        *copied = JNI_FALSE;
    return ((Object *)s)->text;
}

static void JNICALL
ReleaseStringUTFChars (JNIEnv *e, jstring s, const char *chars)
{
}

static jsize JNICALL
GetLength (JNIEnv *e, jarray o)
{
    return ((Object *)o)->length;
}

static jbyteArray JNICALL
NewByteArray (JNIEnv *e, jsize n)
{
    Object *o = object (BYTES, "[B");

    o->bytes = allocate (n);
    o->length = n;
    return (jbyteArray)o;
}

static jlongArray JNICALL
NewLongArray (JNIEnv *e, jsize n)
{
    Object *o = object (LONGS, "[J");

    o->longs = allocate (n * sizeof (jlong));
    o->length = n;
    return (jlongArray)o;
}

static jobjectArray JNICALL
NewObjectArray (JNIEnv *e, jsize n, jclass class, jobject first)
{
    Object *o = object (OBJECTS, "[L");

    o->objects = allocate (n * sizeof (Object *));
    o->length = n;
    for (int i = 0; i < n; i++)
        o->objects[i] = (Object *)first;
    return (jobjectArray)o;
}

static jobject JNICALL
GetObjectArrayElement (JNIEnv *e, jobjectArray o, jsize i)
{
    return (jobject)((Object *)o)->objects[i];
}

static void JNICALL
SetObjectArrayElement (JNIEnv *e, jobjectArray o, jsize i, jobject value)
{
    ((Object *)o)->objects[i] = (Object *)value;
}

static jbyte *JNICALL
GetByteArrayElements (JNIEnv *e, jbyteArray o, jboolean *copied)
{
    if (copied)
        *copied = JNI_FALSE;
    return ((Object *)o)->bytes;
}

static void JNICALL
ReleaseByteArrayElements (JNIEnv *e, jbyteArray o, jbyte *p, jint mode)
{
}

static jlong *JNICALL
GetLongArrayElements (JNIEnv *e, jlongArray o, jboolean *copied)
{
    if (copied)
        *copied = JNI_FALSE;
    return ((Object *)o)->longs;
}

static void JNICALL
ReleaseLongArrayElements (JNIEnv *e, jlongArray o, jlong *p, jint mode)
{
}

static void JNICALL
GetByteArrayRegion (JNIEnv *e, jbyteArray o, jsize at, jsize n, jbyte *out)
{
    memcpy (out, ((Object *)o)->bytes + at, n);
}

static void JNICALL
SetByteArrayRegion (JNIEnv *e, jbyteArray o, jsize at, jsize n, const jbyte *in)
{
    memcpy (((Object *)o)->bytes + at, in, n);
}

static void JNICALL
SetLongArrayRegion (JNIEnv *e, jlongArray o, jsize at, jsize n, const jlong *in)
{
    memcpy (((Object *)o)->longs + at, in, n * sizeof (jlong));
}

static jint JNICALL
RegisterNatives (JNIEnv *e, jclass class, const JNINativeMethod *methods, jint n)
{
    for (int i = 0; i < n && native_count < 64; i++) {
        snprintf (natives[native_count].name, sizeof (natives[0].name), "%s", methods[i].name);
        natives[native_count++].function = methods[i].fnPtr;
    }
    return 0;
}

static jint JNICALL
GetJavaVM (JNIEnv *e, JavaVM **out)
{
    *out = &vm;
    return 0;
}

static jboolean JNICALL
ExceptionCheck (JNIEnv *e)
{
    return JNI_FALSE;
}

static jthrowable JNICALL
ExceptionOccurred (JNIEnv *e)
{
    return NULL;
}

static void JNICALL
ExceptionClear (JNIEnv *e)
{
}

static jint JNICALL
GetEnv (JavaVM *v, void **out, jint version)
{
    *out = &env;
    return JNI_OK;
}

static jint JNICALL
AttachCurrentThread (JavaVM *v, void **out, void *args)
{
    *out = &env;
    return JNI_OK;
}

static jint JNICALL
DetachCurrentThread (JavaVM *v)
{
    return JNI_OK;
}

static void
missing (int slot)
{
    fprintf (stderr, "keyhan: the library called JNI function %d, which library.c does not have\n", slot);
    abort ();
}

#define SLOTS (sizeof (struct JNINativeInterface_) / sizeof (void *))
#define M1(n) static void missing_##n (void) { missing (0x##n); }
#define M16(n) M1 (n##0) M1 (n##1) M1 (n##2) M1 (n##3) M1 (n##4) M1 (n##5) M1 (n##6) M1 (n##7) \
               M1 (n##8) M1 (n##9) M1 (n##a) M1 (n##b) M1 (n##c) M1 (n##d) M1 (n##e) M1 (n##f)
#define L1(n) missing_##n,
#define L16(n) L1 (n##0) L1 (n##1) L1 (n##2) L1 (n##3) L1 (n##4) L1 (n##5) L1 (n##6) L1 (n##7) \
               L1 (n##8) L1 (n##9) L1 (n##a) L1 (n##b) L1 (n##c) L1 (n##d) L1 (n##e) L1 (n##f)
#define ALL(X) X (0) X (1) X (2) X (3) X (4) X (5) X (6) X (7) X (8) X (9) X (a) X (b) X (c) X (d) X (e)
ALL (M16)
static void (*const missing_table[]) (void) = { ALL (L16) };
_Static_assert (sizeof (missing_table) / sizeof (void *) >= SLOTS, "a JNI slot has no function");

static struct JNINativeInterface_ functions;
static const struct JNIInvokeInterface_ invoke = {
    .GetEnv = GetEnv,
    .AttachCurrentThread = AttachCurrentThread,
    .AttachCurrentThreadAsDaemon = AttachCurrentThread,
    .DetachCurrentThread = DetachCurrentThread,
};

static void *
native (const char *name)
{
    for (int i = 0; i < native_count; i++)
        if (strcmp (natives[i].name, name) == 0)
            return natives[i].function;
    fprintf (stderr, "keyhan: the library has no %s\n", name);
    abort ();
}

/* native (name) called with the given C types: CALL (jint, "kipsStart", (jint), fd) */
#define CALL(ret, name, types, ...) ((ret (*) (JNIEnv *, jobject, EXPAND types))native (name)) (&env, (jobject)&self, __VA_ARGS__)
#define CALL0(ret, name) ((ret (*) (JNIEnv *, jobject))native (name)) (&env, (jobject)&self)
#define EXPAND(...) __VA_ARGS__

/*
 * Code built for Android keeps its stack guard at a fixed place next to the thread pointer (TLS slot
 * 5). In glibc that place belongs to the main program's thread variables, so they are only this:
 * room that never changes. keyhan_load checks that it is where it has to be.
 */
__thread volatile uint64_t android_tls_slots[8] = { [0 ... 7] = 0x5ca1ab1e0ff1ce00 };

const char *
keyhan_load (const char *path, const KeyhanEvents *callbacks)
{
    uintptr_t guard = (uintptr_t)__builtin_thread_pointer () + 5 * sizeof (void *);
    uintptr_t room = (uintptr_t)android_tls_slots;

    if (guard < room || guard + 8 > room + sizeof (android_tls_slots))
        return "the stack guard has no room";

    events = callbacks;
    memcpy (&functions, missing_table, sizeof (functions));
#define SET(name) functions.name = name
    SET (GetVersion), SET (FindClass), SET (GetObjectClass), SET (GetObjectRefType), SET (DeleteLocalRef);
    SET (DeleteGlobalRef), SET (IsSameObject), SET (GetMethodID), SET (GetStaticFieldID), SET (GetStaticObjectField);
    SET (CallVoidMethod), SET (CallVoidMethodV), SET (CallVoidMethodA), SET (NewObject), SET (NewObjectV), SET (NewObjectA);
    SET (NewStringUTF), SET (GetStringUTFChars), SET (ReleaseStringUTFChars), SET (NewByteArray), SET (NewLongArray);
    SET (NewObjectArray), SET (GetObjectArrayElement), SET (SetObjectArrayElement), SET (GetByteArrayElements);
    SET (ReleaseByteArrayElements), SET (GetLongArrayElements), SET (ReleaseLongArrayElements), SET (GetByteArrayRegion);
    SET (SetByteArrayRegion), SET (SetLongArrayRegion), SET (RegisterNatives), SET (GetJavaVM), SET (ExceptionCheck);
    SET (ExceptionOccurred), SET (ExceptionClear);
    functions.NewGlobalRef = functions.NewLocalRef = NewRef;
    functions.GetArrayLength = GetLength;
    functions.GetStringUTFLength = (jsize (*) (JNIEnv *, jstring))GetLength;
    env = &functions;
    vm = &invoke;

    void *library = dlopen (path, RTLD_NOW);
    if (!library)
        return dlerror ();
    jint (*on_load) (JavaVM *, void *) = dlsym (library, "JNI_OnLoad");
    if (!on_load || on_load (&vm, NULL) < 0)
        return "the library did not start";
    return NULL;
}

int
keyhan_start (const char *address, int port, int tun_fd)
{
    CALL (void, "jniSetVersionInfo", (jint, jint, jint, jint), client_version[0], client_version[1], client_version[2], client_version[3]);
    if (!CALL (jboolean, "jniInitialize", (jstring, jint), (jstring)text_object ("/tmp/keyhan.log"), 100))
        return -1;
    int error = CALL (jint, "kipsInit", (jstring, jint), (jstring)text_object (address), port);
    return error ? error : CALL (jint, "kipsStart", (jint), tun_fd);
}

int
keyhan_open_licence (int module, const void *params, int length)
{
    return CALL (jint, "moduleInitialize", (jint, jbyteArray), module, (jbyteArray)bytes_object (params, length));
}

int
keyhan_password (const char *password)
{
    return CALL (jint, "moduleLogin", (jbyteArray), (jbyteArray)bytes_object (password, (int)strlen (password)));
}

int
keyhan_prepare (const char *address, int64_t machine)
{
    return CALL (jint, "authenticationInit", (jint, jstring, jlong), 1, (jstring)text_object (address), machine);
}

int
keyhan_sign_in (const char *ip, int64_t server, int64_t user)
{
    int error = CALL (jint, "kipsChangeServer", (jstring), (jstring)text_object (ip));

    return error ? error : CALL (jint, "authenticationStart", (jstring, jlong, jlong), (jstring)text_object (ip), server, user);
}

void
keyhan_apply_policies (int64_t user, KeyhanPolicies *out)
{
    memset (out, 0, sizeof (*out));
    Object *rules = CALL0 (Object *, "getKipsPolicies");
    if (rules) {
        int error = CALL (jint, "kipsAddSimplePolicies", (jlong, jbyteArray, jlongArray), user, (jbyteArray)rules->simple, (jlongArray)rules->pat);
        if (error) {
            char line[80];
            snprintf (line, sizeof (line), "could not apply the server's rules (error %d)", error);
            events->log (line);
        }
    }
    Object *client = CALL0 (Object *, "getClientPolicies");
    if (client && client->policies)
        *out = *client->policies;
    Object *servers = CALL0 (Object *, "getServerNeighborPolicies");
    if (servers && servers->policies) {
        out->random = servers->policies->random;
        out->server_count = servers->policies->server_count;
        memcpy (out->servers, servers->policies->servers, sizeof (out->servers));
    }
}

void
keyhan_answer_text (const char *text)
{
    CALL (void, "setDialogGetStringResult", (jstring), text ? (jstring)text_object (text) : NULL);
}

void
keyhan_answer_code (const char *code)
{
    CALL (void, "setOtpValue", (jstring), (jstring)text_object (code));
}

void
keyhan_answer_method (int method)
{
    CALL (void, "setAuthenticationMethod", (jint), method);
}

void
keyhan_sign_out (void)
{
    CALL0 (void, "authenticationStop");
}
