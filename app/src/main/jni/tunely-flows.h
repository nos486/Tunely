#ifndef __TUNELY_FLOWS_H__
#define __TUNELY_FLOWS_H__

#include <stdint.h>

#include "hev-socks5.h"

/* protocol, address length, app port, target port (big-endian), app address, target address */
#define FLOW_LEN 38

/* Writes the app's side of a TCP or UDP session. Returns 0 if it has gone already. */
int tunely_flow_of (HevSocks5 *self, uint8_t out[FLOW_LEN]);

#endif /* __TUNELY_FLOWS_H__ */
