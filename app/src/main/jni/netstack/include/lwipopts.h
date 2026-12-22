/*
 * lwIP options for tunely-netstack.c. The lwIP sources come from the hev-socks5-tunnel submodule,
 * but are compiled a second time with these options, because that engine's own build answers for
 * every address and leaves checksums to the kernel, and this one is an ordinary host on a network.
 */
#ifndef TUNELY_LWIPOPTS_H
#define TUNELY_LWIPOPTS_H

#define NO_SYS 1
#define SYS_LIGHTWEIGHT_PROT 0
#define LWIP_TIMERS 0 /* the event loop drives tcp_tmr and ip_reass_tmr */
#define LWIP_DONT_PROVIDE_BYTEORDER_FUNCTIONS

#define MEM_ALIGNMENT 8U
#define MEM_LIBC_MALLOC 1
#define MEMP_MEM_MALLOC 1
#define PBUF_LINK_HLEN 0

#define LWIP_IPV4 1
#define LWIP_IPV6 1 /* the tunnel carries IPv4 only, but the submodule's udp.c needs both */
#define LWIP_ARP 0
#define LWIP_ICMP 1
#define LWIP_RAW 0
#define LWIP_UDP 1
#define LWIP_TCP 1
#define LWIP_NETCONN 0
#define LWIP_SOCKET 0
#define LWIP_STATS 0
#define LWIP_HAVE_LOOPIF 0
#define IP_REASSEMBLY 1
#define IP_FRAG 1
#define IP_REASS_MAX_PBUFS 64
#define MEMP_NUM_REASSDATA 16

#undef TCP_MSS /* netinet/tcp.h has one too */
#define TCP_MSS 1260 /* MTU 1300 less the IP and TCP headers */
#define LWIP_WND_SCALE 1
#define TCP_RCV_SCALE 3
#define TCP_WND (200 * TCP_MSS)
#define TCP_SND_BUF (100 * TCP_MSS)
#define TCP_SNDLOWAT (2 * TCP_MSS + 1)
#define TCP_SND_QUEUELEN 800
#define MEMP_NUM_TCP_SEG 8192
#define LWIP_TCP_SACK_OUT 1
#define LWIP_TCP_KEEPALIVE 1

#endif
