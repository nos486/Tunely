/*
 * A small network host in user space: a SOCKS5 proxy on 127.0.0.1 whose connections leave as IP
 * packets on a tunnel's file descriptor. It is the reverse of hev-socks5-tunnel, for tunnels that
 * only speak IP packets (Keyhan). One can run at a time.
 */
#ifndef TUNELY_NETSTACK_H
#define TUNELY_NETSTACK_H

#include <stdint.h>

#define NETSTACK_MAX_DNS 4

typedef struct
{
    int tun_fd;        /* reads and writes one IPv4 packet at a time; stays the caller's */
    uint32_t address;  /* this host's address in the tunnel, network byte order */
    int mtu;
    int port;          /* of the SOCKS5 proxy on 127.0.0.1 */
    /* DNS servers asked through the tunnel, network byte order. */
    uint32_t dns[NETSTACK_MAX_DNS];
    int dns_count;
    /* Asked from the phone's own network instead, only when there are none above. */
    uint32_t direct_dns[NETSTACK_MAX_DNS];
    int direct_dns_count;
} NetstackConfig;

/* Starts the proxy on its own thread. Returns 0, or an errno value. */
int tunely_netstack_start (const NetstackConfig *config);

/* Closes every connection and waits for the thread. Does nothing if it isn't running. */
void tunely_netstack_stop (void);

/* Bytes sent into and received from the tunnel since the start. */
void tunely_netstack_stats (uint64_t *sent, uint64_t *received);

#endif
