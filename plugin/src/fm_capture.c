/*
 * Why this lives here: capture and simulation are mutually exclusive -- one IR exchange can
 * only have one owner. For a user set to false the plugin is a pure passthrough, so what we
 * record is a REAL meter's traffic and worth analysing; while intercepting we fabricate it
 * and recording ourselves is pointless. So "capture only applies to false users" is not a
 * compromise, it is the only self-consistent semantics.
 *
 * Three stability rules, all learned the hard way:
 *   1) hand-rolled formatting (mini_fmt). An early build black-screened because newlib TLS was not
 *      being initialised inside the game process: calling libc vsnprintf/stdio from the IR
 *      callback crashed. Everything here is hand-written.
 *   2) a failed SD write NEVER calls OSFatal. An OSFatal fallback froze on a red/black
 *      screen and needed a forced power-off -- that was the "crash" everyone saw. Here a
 *      failure just leaves one line in fakemeter.log.
 *   3) session state is rebuilt on every appstart, no "already initialised" static guard
 *      (WUPS reuses the data segment across processes).
 *
 * The log format matches the original capture tool byte for byte, so existing offline
 * parsers still work unchanged. */
#include <coreinit/debug.h>
#include <coreinit/time.h>
#include <nsysccr/irda.h>
#include <stdarg.h>
#include <stdint.h>
#include <string.h>

#include "fm_capture.h"
#include "fm_io.h"

#define CAP_LOG       FM_DIR "/meter_capture.log"

/* 64 KB: enough for one session; flushed when half full and when the session ends */
#define CAP_BUF_SIZE  (64 * 1024)

static char     s_buf[CAP_BUF_SIZE];
static uint32_t s_used;
static bool     s_ready;          /* title matched and init done */
static uint64_t s_last_flush;     /* ms */

/* ------------------------------------------------------------- tiny formatter */
/* covers every specifier used in this file: %s %-16s %u %d %llu %02X */

static void mi_pad(char *out, size_t cap, size_t *o, char c, int n) {
    while (n-- > 0 && *o + 1 < cap) out[(*o)++] = c;
}

static void mi_str(char *out, size_t cap, size_t *o, const char *s) {
    if (!s) s = "(null)";
    while (*s && *o + 1 < cap) out[(*o)++] = *s++;
}

static void mi_num(char *out, size_t cap, size_t *o, uint64_t v,
                   int base, int upper, int width, char padc, int left) {
    static const char HU[] = "0123456789ABCDEF";
    static const char HL[] = "0123456789abcdef";
    const char *D = upper ? HU : HL;
    char buf[32];
    int n = 0, pad;
    uint64_t b = (uint64_t) base;
    if (!v) buf[n++] = '0';
    while (v) { buf[n++] = D[v % b]; v /= b; }
    pad = width > n ? width - n : 0;
    if (!left) mi_pad(out, cap, o, padc, pad);
    while (n && *o + 1 < cap) out[(*o)++] = buf[--n];
    if (left) mi_pad(out, cap, o, ' ', pad);
}

static int mini_vsnprintf(char *out, size_t cap, const char *fmt, va_list ap) {
    size_t o = 0;
    const char *p = fmt;
    if (!cap) return 0;
    while (*p) {
        int left = 0, zero = 0, width = 0, islong = 0;
        char conv;
        if (*p != '%') { if (o + 1 < cap) out[o++] = *p++; continue; }
        p++;
        if (*p == '%') { if (o + 1 < cap) out[o++] = '%'; p++; continue; }
        if (*p == '-') { left = 1; p++; }
        if (*p == '0') { zero = 1; p++; }
        while (*p >= '0' && *p <= '9') { width = width * 10 + (*p - '0'); p++; }
        if (p[0] == 'l' && p[1] == 'l') { islong = 1; p += 2; }
        conv = *p++;
        switch (conv) {
            case 's': {
                const char *s = va_arg(ap, const char *);
                size_t l = 0;
                int pad;
                if (!s) s = "(null)";
                while (s[l]) l++;
                pad = width > (int) l ? width - (int) l : 0;
                if (!left) mi_pad(out, cap, &o, ' ', pad);
                mi_str(out, cap, &o, s);
                if (left) mi_pad(out, cap, &o, ' ', pad);
                break;
            }
            case 'd': {
                int32_t sv = islong ? (int32_t) va_arg(ap, long long)
                                    : va_arg(ap, int);
                if (sv < 0) {
                    if (o + 1 < cap) out[o++] = '-';
                    mi_num(out, cap, &o, (uint64_t) (-(int64_t) sv), 10, 0,
                           width, zero ? '0' : ' ', left);
                } else {
                    mi_num(out, cap, &o, (uint64_t) sv, 10, 0,
                           width, zero ? '0' : ' ', left);
                }
                break;
            }
            case 'u':
            case 'X':
            case 'x': {
                uint64_t uv = islong ? va_arg(ap, unsigned long long)
                                     : (uint64_t) va_arg(ap, unsigned int);
                mi_num(out, cap, &o, uv, conv == 'u' ? 10 : 16,
                       conv == 'X', width, zero ? '0' : ' ', left);
                break;
            }
            default:
                if (o + 1 < cap) out[o++] = conv;
                break;
        }
    }
    out[o] = 0;
    return (int) o;
}

/* ------------------------------------------------------------- buffer / flush */

static void cap_flush(void);

static void cap_raw(const char *s, uint32_t n) {
    while (s_used + n > CAP_BUF_SIZE) {
        cap_flush();
        if (s_used + n > CAP_BUF_SIZE) {
            /* cannot write at all: drop the oldest half instead of looping forever */
            uint32_t drop = s_used / 2;
            memmove(s_buf, s_buf + drop, s_used - drop);
            s_used -= drop;
            if (s_used + n > CAP_BUF_SIZE) s_used = 0;
        }
    }
    memcpy(s_buf + s_used, s, n);
    s_used += n;
}

static void cap_fmt(const char *fmt, ...) {
    char line[256];
    int n;
    va_list ap;
    va_start(ap, fmt);
    n = mini_vsnprintf(line, sizeof(line), fmt, ap);
    va_end(ap);
    if (n <= 0) return;
    if ((size_t) n > sizeof(line) - 1) n = sizeof(line) - 1;
    cap_raw(line, (uint32_t) n);
}

static void cap_hex(const char *tag, const void *data, uint32_t len) {
    const uint8_t *p = (const uint8_t *) data;
    cap_fmt("%s len=%u:", tag, len);
    for (uint32_t i = 0; i < len; i++) cap_fmt(" %02X", p[i]);
    cap_fmt("\n");
}

/* no OSFatal, no retry storm: leave one line and drop the buffer */
static void cap_flush(void) {
    if (!s_used) return;
    if (fm_io_write(CAP_LOG, s_buf, s_used, true)) {
        s_used = 0;
        return;
    }
    static bool warned;
    if (!warned) {
        warned = true;
        fm_log("capture: log write FAILED (SD full / write protected?)");
    }
    s_used = 0;
}

static void flush_throttled(void) {
    if (!s_used) return;
    uint64_t now = OSTicksToMilliseconds(OSGetSystemTime());
    if (s_last_flush && now - s_last_flush < 1000) return;
    s_last_flush = now;
    cap_flush();
}

/* ------------------------------------------------------------- name tables */

static const char *ircu_name(uint8_t p0) {
    switch (p0) {
        case 0xF0: return "WaitAck";
        case 0xF1: return "WaitAckFinal";
        case 0xF2: return "Ack";
        case 0xF3: return "AckFinal";
        case 0xF4: return "Send";
        case 0xF5: return "Retransmit";
        case 0x01: return "CreateConnection";
        case 0x02: return "AcceptConnection";
        case 0x0F: return "CloseConnection";
        case 0x70: return "Ctrl70";
        case 0x72: return "Ctrl72";
        default:   return NULL;
    }
}

static const char *cmd_name(uint32_t c) {
    switch (c) {
        case 0x00: return "Identity";
        case 0x01: return "Time";
        case 0x02: return "METs";
        case 0x03: return "Altitude";
        case 0x04: return "ActivityTag";
        case 0x05: return "Kcal";
        case 0x06: return "Steps";
        case 0x07: return "Cmd07";
        case 0x80: return "SetIdentData";
        case 0x81: return "SetTimeData";
        case 0x82: return "SetLocalizeData";
        case 0x83: return "SetMiiIconData";
        case 0x84: return "SetMiiInfoData";
        case 0x85: return "SetPersonalData";
        case 0x86: return "Cmd86";
        case 0x87: return "Cmd87";
        default:   return "?";
    }
}

/* ------------------------------------------------------------- statistics */

typedef struct {
    uint32_t req_arg;      /* read command: bytes the game requested */
    uint32_t f4;           /* how many F4 frames arrived for this command */
    uint32_t tx_pkts;      /* host -> meter: packet count */
    uint32_t tx_bytes;
    uint32_t rx_pkts;      /* meter -> host: packet count */
    uint32_t rx_bytes;
} cap_stat_t;

#define CMD_NONE 0xFFFFFFFFu

static cap_stat_t s_stat[256];
static uint32_t   s_last_cmd = CMD_NONE;
static uint32_t   s_sess;
static bool       s_sess_open;
static uint64_t   s_sess_start;

static void stat_reset(void) {
    memset(s_stat, 0, sizeof(s_stat));
    s_last_cmd = CMD_NONE;
}

static void stat_summary(void) {
    uint32_t txp = 0, txb = 0, rxp = 0, rxb = 0;

    cap_fmt("SUM begin session=%u\n", s_sess);
    for (uint32_t c = 0; c < 256; c++) {
        cap_stat_t *st = &s_stat[c];
        /* The emptiness test must include pkts -- packet-only, zero-byte rows do exist */
        if (!st->req_arg && !st->f4 && !st->tx_pkts && !st->tx_bytes &&
            !st->rx_pkts && !st->rx_bytes) continue;
        cap_fmt("SUM cmd=%02X %-16s req=%u f4=%u TX=%u/%u RX=%u/%u\n",
                c, cmd_name(c), st->req_arg, st->f4,
                st->tx_pkts, st->tx_bytes, st->rx_pkts, st->rx_bytes);
        txp += st->tx_pkts; txb += st->tx_bytes;
        rxp += st->rx_pkts; rxb += st->rx_bytes;
    }
    cap_fmt("SUM total TX=%u/%u RX=%u/%u\n", txp, txb, rxp, rxb);
    cap_fmt("SUM end\n");
}

/* ------------------------------------------------------------- packet parsing */

static const uint8_t *decode_packet(const uint8_t *d, uint32_t n,
                                    uint32_t *session, uint32_t *dataSize,
                                    uint32_t *receiveSize, uint32_t *isLarge,
                                    uint32_t *payloadLen) {
    if (n < 5 || d[0] != 0xA5) return NULL;

    uint32_t b2 = d[2];
    uint32_t large = (b2 >> 6) & 1;
    uint32_t dsize, hdr;

    if (large) {
        if (n < 6) return NULL;
        dsize = ((b2 & 0x3F) << 8) | d[3];
        hdr = 6;
        *receiveSize = (uint32_t) (d[4] << 8) | d[5];
    } else {
        dsize = b2 & 0x3F;
        hdr = 5;
        *receiveSize = (uint32_t) (d[3] << 8) | d[4];
    }
    /* dataSize includes the 2 receiveSize bytes, so payload = dataSize-2 and the whole
       packet = hdr + payload + 1(CRC) = hdr + dsize - 1 */
    if (dsize < 2 || hdr + dsize - 1 > n) return NULL;

    *session = d[1];
    *dataSize = dsize;
    *isLarge = large;
    *payloadLen = dsize - 2;
    return d + hdr;
}

/* Data-block test: only F0..F5 are transport frames.
 * An early build used "p[0] >= 0xF0 means transport frame", which skipped data starting with 0xFE/0xFF
 * (typically the 0x00 identity reply, which is all 0xFF) -- that is why the SUM line was
 * always 0. */
static bool is_data_frame(const uint8_t *p, uint32_t plen) {
    if (plen == 0) return false;
    return !(p[0] >= 0xF0 && p[0] <= 0xF5);
}

/* dir: 0 = host -> meter (TX), 1 = meter -> host (RX) */
static void note_packet(const uint8_t *payload, uint32_t payloadLen, int dir) {
    if (payloadLen == 0) return;

    if (payload[0] == 0xF4 && payloadLen >= 4) {
        uint32_t c = payload[1];
        uint32_t arg = ((uint32_t) payload[2] << 8) | payload[3];
        s_last_cmd = c;
        if (c < 256) {
            s_stat[c].f4++;
            if (c < 0x08) s_stat[c].req_arg = arg;
        }
        cap_fmt("  F4 cmd=%02X %s arg=%u (%s)\n",
                c, cmd_name(c), arg, c < 0x80 ? "read" : "write");
        return;
    }

    if (is_data_frame(payload, payloadLen) && s_last_cmd != CMD_NONE) {
        cap_stat_t *st = &s_stat[s_last_cmd];
        if (dir == 0) { st->tx_pkts++; st->tx_bytes += payloadLen; }
        else          { st->rx_pkts++; st->rx_bytes += payloadLen; }
    }
}

/* ------------------------------------------------------------- public API */

void fm_capture_init(const char *where) {
    s_ready       = true;
    s_sess        = 0;
    s_sess_open   = false;
    s_sess_start  = 0;
    s_last_flush  = 0;
    stat_reset();

    cap_fmt("=== FakeMeter capture %s upid=%u ===\n",
            where ? where : "?", (unsigned) OSGetUPID());
    cap_flush();
}

void fm_capture_exit(void) {
    if (!s_ready) return;
    if (s_sess_open) {
        stat_summary();
        cap_fmt("  SESSION %u end(unclosed) dur=%llu ms\n", s_sess,
                (unsigned long long) (OSTicksToMilliseconds(OSGetSystemTime()) - s_sess_start));
        s_sess_open = false;
    }
    cap_fmt("=== capture end (buffered=%u) ===\n", s_used);
    s_last_flush = 0;
    cap_flush();
}

void fm_capture_hook(bool enabled, const void *request, uint32_t requestSize,
                     void *response, uint32_t responseSize, int32_t ret) {
    if (!s_ready || !enabled || !request) return;

    const uint8_t *req = (const uint8_t *) request;
    uint8_t cmd = req[0];
    uint64_t now = OSTicksToMilliseconds(OSGetSystemTime());

    flush_throttled();

    cap_fmt("[%llu] cmd=%u reqSize=%u ret=%d\n",
            (unsigned long long) now, cmd, requestSize, (int) ret);

    if (cmd == CCR_IRDA_COMMAND_CONNECT) {
        const CCRCDCIrdaConnectRequest *r = (const CCRCDCIrdaConnectRequest *) request;
        cap_fmt("  CONNECT type=%u timeout=%u bitrate=%u recvSize=%u target=%u\n",
                r->type, r->timeout, r->bitrate, r->receiveSize, r->targetId);
        int32_t reply = -1;
        if (response && responseSize >= 1) {
            reply = (int32_t) ((CCRCDCIrdaConnectReply *) response)->result;
        }
        cap_fmt("  CONNECTREPLY result=%d\n", (int) reply);

        /* only a real connection counts as a session; a failure logs one line */
        if (ret == 0 && reply == 0) {
            if (s_sess_open) {
                cap_fmt("  SESSION %u closed-by-reconnect\n", s_sess);
                stat_summary();
            }
            s_sess++;
            stat_reset();
            s_sess_open  = true;
            s_sess_start = now;
            cap_fmt("  SESSION %u begin t=%llu\n", s_sess, (unsigned long long) now);
        } else {
            cap_fmt("  CONNECTFAIL ret=%d reply=%d (no session)\n", (int) ret, (int) reply);
        }
    } else if (cmd == CCR_IRDA_COMMAND_SEND) {
        const CCRCDCIrdaSendRequest *r = (const CCRCDCIrdaSendRequest *) request;
        cap_fmt("  SEND size=%u\n", r->size);
        cap_hex("  SENDDATA", r->data, r->size);

        uint32_t session, dataSize, receiveSize, isLarge, payloadLen;
        const uint8_t *payload = decode_packet(r->data, r->size, &session, &dataSize,
                                               &receiveSize, &isLarge, &payloadLen);
        if (payload) {
            const char *nm = ircu_name(payload[0]);
            cap_fmt("  PKT session=%u large=%u dataSize=%u recv=%u payloadLen=%u payload0=%02X%s%s\n",
                    session, isLarge, dataSize, receiveSize, payloadLen, payload[0],
                    nm ? " " : "", nm ? nm : "");
            note_packet(payload, payloadLen, 0);
        }
    } else if (cmd == CCR_IRDA_COMMAND_RECEIVE) {
        if (response && responseSize >= 3) {
            const CCRCDCIrdaReceiveReply *rep = (const CCRCDCIrdaReceiveReply *) response;
            cap_fmt("  RECV result=%u size=%u\n", rep->result, rep->size);
            if (rep->result == 0 && rep->size > 0) {
                cap_hex("  RECVDATA", rep->data, rep->size);
                uint32_t session, dataSize, receiveSize, isLarge, payloadLen;
                const uint8_t *payload = decode_packet(rep->data, rep->size, &session, &dataSize,
                                                       &receiveSize, &isLarge, &payloadLen);
                if (payload) {
                    const char *nm = ircu_name(payload[0]);
                    cap_fmt("  PKT session=%u large=%u dataSize=%u recv=%u payloadLen=%u payload0=%02X%s%s\n",
                            session, isLarge, dataSize, receiveSize, payloadLen, payload[0],
                            nm ? " " : "", nm ? nm : "");
                    note_packet(payload, payloadLen, 1);
                }
            }
        }
    } else if (cmd == CCR_IRDA_COMMAND_DISCONNECT) {
        cap_fmt("  DISCONNECT ret=%d\n", (int) ret);
        if (s_sess_open) {
            stat_summary();
            cap_fmt("  SESSION %u end dur=%llu ms\n", s_sess,
                    (unsigned long long) (now - s_sess_start));
            s_sess_open = false;
        }
        cap_flush();
    } else {
        cap_fmt("  UNKNOWN CCR cmd=%u\n", cmd);
    }

    if (s_used > CAP_BUF_SIZE / 2) cap_flush();
}

void fm_capture_status(bool enabled, uint32_t chan, uint32_t flags) {
    static uint32_t last = 0xFFFFFFFFu;
    if (!s_ready || !enabled) return;
    if (flags != last) {
        last = flags;
        cap_fmt("[status] chan=%u flags=0x%02X\n", chan, flags);
    }
}

/* ------------------------------------------------------------ passthrough sniffing */
/* Independent of the capture switch: this is the plugin's ear on the real IR link and
 * feeds the in-game user-switch detection (see fm_capture.h). */
static bool     s_pt_open;
static uint64_t s_pt_start;
static bool     s_pt_ident;      /* identity read seen in this session */
static bool     s_pt_engaged;    /* anything beyond identity (time/data reads, writes) */
static uint32_t s_pt_rejects;
static uint32_t s_pt_uid;        /* user field answered by the REAL meter (saveDataID) */
static bool     s_pt_uid_valid;

static uint32_t pt_be32(const uint8_t *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) |
           ((uint32_t) p[2] << 8) | (uint32_t) p[3];
}

static void pt_evaluate(uint64_t now) {
    if (!s_pt_open) return;
    s_pt_open = false;
    if (s_pt_ident && !s_pt_engaged && now - s_pt_start < 3000) {
        s_pt_rejects++;
        if (s_ready)
            cap_fmt("  PT sniff: identity-only session (rejects=%u)\n", s_pt_rejects);
    } else if (s_pt_engaged) {
        s_pt_rejects = 0;    /* a real sync happened: the game accepted this meter */
    }
    /* neither: too long to be a rejection, and not a sync either -- keep the counter */
}

void fm_capture_pt_observe(const void *request, uint32_t requestSize,
                           void *response, uint32_t responseSize) {
    const uint8_t *req = (const uint8_t *) request;
    if (!req) return;
    uint8_t cmd = req[0];
    uint64_t now = OSTicksToMilliseconds(OSGetSystemTime());

    if (cmd == CCR_IRDA_COMMAND_CONNECT) {
        int32_t reply = -1;
        if (response && responseSize >= 1)
            reply = (int32_t) ((const CCRCDCIrdaConnectReply *) response)->result;
        pt_evaluate(now);                       /* closed-by-reconnect */
        if (reply == 0) {
            s_pt_open  = true;
            s_pt_start = now;
            s_pt_ident = s_pt_engaged = false;
        }
    } else if (cmd == CCR_IRDA_COMMAND_SEND && s_pt_open) {
        const CCRCDCIrdaSendRequest *r = (const CCRCDCIrdaSendRequest *) request;
        uint32_t session, dataSize, receiveSize, isLarge, payloadLen;
        const uint8_t *payload = decode_packet(r->data, r->size, &session, &dataSize,
                                               &receiveSize, &isLarge, &payloadLen);
        if (payload && payloadLen >= 2 && payload[0] == 0xF4) {
            uint8_t c = payload[1];
            if (c == 0x00) s_pt_ident = true;    /* identity read */
            else if (c >= 0x01 && c < 0x80) s_pt_engaged = true; /* time/data reads */
            else if (c >= 0x80)            s_pt_engaged = true;  /* pairing writes */
        }
    } else if (cmd == CCR_IRDA_COMMAND_RECEIVE && s_pt_open) {
        /* the real meter's identity reply: F0/F1 frame whose data starts with
         * user(4) + samu(4) + flag(1) -- grab the user field once per session */
        if (response && responseSize >= 3 && s_pt_ident && !s_pt_uid_valid) {
            const CCRCDCIrdaReceiveReply *rep = (const CCRCDCIrdaReceiveReply *) response;
            if (rep->result == 0 && rep->size > 0) {
                uint32_t session, dataSize, receiveSize, isLarge, payloadLen;
                const uint8_t *payload = decode_packet(rep->data, rep->size, &session,
                                                       &dataSize, &receiveSize,
                                                       &isLarge, &payloadLen);
                if (payload && payloadLen >= 10 &&
                    (payload[0] == 0xF0 || payload[0] == 0xF1)) {
                    s_pt_uid = pt_be32(payload + 1);
                    s_pt_uid_valid = true;
                    if (s_ready)
                        cap_fmt("  PT sniff: real meter identity=%08X\n", s_pt_uid);
                }
            }
        }
    } else if (cmd == CCR_IRDA_COMMAND_DISCONNECT) {
        pt_evaluate(now);
    }
}

void fm_capture_pt_reset_session(void) { s_pt_open = false; }
bool fm_capture_pt_rejected(void)      { return s_pt_rejects >= 2; }
void fm_capture_pt_reset_rejects(void) { s_pt_rejects = 0; }

bool fm_capture_pt_take_uid(uint32_t *out_save_id) {
    if (!s_pt_uid_valid) return false;
    s_pt_uid_valid = false;
    if (out_save_id) *out_save_id = s_pt_uid;
    return true;
}
