/*
 * A small network host in user space: a SOCKS5 proxy on 127.0.0.1 whose connections leave as IP
 * packets on a tunnel's file descriptor. It is the reverse of hev-socks5-tunnel, for tunnels that
 * only speak IP packets (Keyhan, OpenVPN and others). Several can run at a time.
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

/* Starts a proxy. Returns 0 and its id, always above 0, or an errno value. */
int tunely_netstack_start (const NetstackConfig *config, int *id);

/* Closes the proxy with its connections. When it returns, tun_fd isn't used any more. */
void tunely_netstack_stop (int id);

/* Bytes sent into and received from the tunnel since the start. Returns 0 if it isn't running. */
int tunely_netstack_stats (int id, uint64_t *sent, uint64_t *received);

#endif
