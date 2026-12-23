/* Keyhan's library, called from C. See library.c. */
#ifndef KEYHAN_H
#define KEYHAN_H

#include <stdint.h>

#define KEYHAN_MAX_SERVERS 16

typedef struct
{
    int64_t id;
    char address[64];
    char name[64];
} KeyhanServer;

/* What the server sends once signed in. */
typedef struct
{
    char address[32]; /* this client's, for the next connection */
    char dns[2][32];
    int server_count;
    int random;
    KeyhanServer servers[KEYHAN_MAX_SERVERS];
} KeyhanPolicies;

/* Called on the library's own threads. Text is only valid during the call. */
typedef struct
{
    void (*signed_in) (int64_t user);
    void (*failed) (int64_t code);
    void (*stopped) (void);
    void (*disconnected) (int retry);
    void (*text_wanted) (const char *title, const char *hint);
    void (*method_wanted) (int methods);
    void (*code_wanted) (const char *phone);
    void (*push_sent) (void);
    void (*registration_code) (const char *code);
    void (*log) (const char *text);
} KeyhanEvents;

/* Loads the library from path. Returns NULL, or what went wrong. */
const char *keyhan_load (const char *path, const KeyhanEvents *events);

/* Optional, before keyhan_start: what to tell the library about this client. Each one defaults to
 * the value the sample used before they existed. */
void keyhan_set_version (int major, int minor, int patch, int build);
void keyhan_set_client_info (const char *manufacturer, const char *model, const char *os_version);

int keyhan_start (const char *address, int port, int tun_fd); /* 0 if it worked */
int keyhan_open_licence (int module, const void *params, int length);
int keyhan_password (const char *password);
int keyhan_prepare (const char *address, int64_t machine);
int keyhan_sign_in (const char *ip, int64_t server, int64_t user);
void keyhan_apply_policies (int64_t user, KeyhanPolicies *out);
void keyhan_answer_text (const char *text); /* NULL if the user cancelled */
void keyhan_answer_code (const char *code);
void keyhan_answer_method (int method);
void keyhan_sign_out (void);

#endif
