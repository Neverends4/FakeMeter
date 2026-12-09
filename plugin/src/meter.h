#pragma once
#include <stdint.h>
#include <stdbool.h>
#include "route.h"

#define METER_MAX_PACKET 0x208

/* Point the module at a profile dir once appstart routing succeeded */
void meter_set_profile(const char *dir, const fm_route_info *ri);
bool meter_route_ready(void);          /* whether appstart routing already succeeded */
void meter_init(void);                 /* (re)load ids and pairing state */
void meter_on_connect(void);           /* new session: re-read meter_data.txt */
void meter_on_disconnect(void);
/* Re-check the current account's registration on the way out.
 * Deleting the pedometer only rewrites the save; if the user quits right after and no
 * further sync happens, nothing else cleans up during this round. */
void meter_check_on_exit(void);
/* Heartbeat, called from the VPADRead hook in main.c. When the game stops asking
 * for the meter we erase the on-screen hint and reset the polling allowance. */
void meter_idle_tick(void);
bool meter_has_data(void);
bool meter_is_connected(void);
void meter_on_host_packet(const uint8_t *packet, uint16_t len);
uint16_t meter_pop_reply(uint8_t *out, uint16_t out_size);

/* ---- in-game user switch support ----
 * The routed account registers a real meter and the plugin holds no fake ids for it:
 * the IR link belongs to the physical meter, so the gate must stay off. */
bool meter_physical_active(void);
/* Passthrough sniff support: when identity-only sessions suggest the game moved to
 * another user, the gate intercepts once so the 0x80 write can reveal the target. */
bool meter_force_intercept(void);
void meter_set_force_intercept(bool on);
/* release-and-listen: after N silent sessions, one passthrough session lets a possibly
 * present real meter speak; its identity is then used to reroute. */
bool meter_take_release(void);
bool meter_reroute_to_saveid(uint32_t save_data_id);
