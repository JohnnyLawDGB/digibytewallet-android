// Host KAT: serving our own transaction to a peer (TX-HEX-LOG, GETDATA-STACK).
//   [A] the peer gets exactly the transaction's bytes, as "tx";
//   [B] a stem transaction goes out as "dandeliontx", same bytes;
//   [C] the log of A and B is three known lines each and, for the transaction, its keyed tag alone: no
//       byte of it, no txid or prefix, no size, amount or address (RED under GETDATA_TX_LOG_UNFIXED,
//       where the whole transaction was printed);
//   [D] a transaction near TX_MAX_SIZE is served on a thread with a 128 KiB stack: neither its bytes
//       nor its hex may be on it, beside the 64 KiB the send itself keeps there (RED as above);
//   [E] a hash we do not hold is answered with "notfound";
//   [F] with no memory for the bytes the peer is told "notfound" too, and nothing leaks.
// BRPeer.c is #included; the peer's socket is one end of a socketpair and stdout goes to a file, so
// both what is sent and what is logged are read back. -DDEBUG makes peer_log print on the host.
#include <stdlib.h>
static size_t g_noMemoryFor;   // malloc of exactly this many bytes fails
static void *katMalloc(size_t n) { return (g_noMemoryFor && n == g_noMemoryFor) ? NULL : malloc(n); }
#define malloc(n) katMalloc(n)
#include "BRPeer.c"
#undef malloc
#include "BRChainParams.h"
#include <sys/socket.h>
#include <poll.h>
#include <pthread.h>
#include <unistd.h>

static int g_fail = 0;
static FILE *g_out;
static void ck(int c, const char *what) { fprintf(g_out, c ? "  ok   %s\n" : "  FAIL %s\n", what); if (!c) g_fail++; }

static BRTransaction *g_serve;   // what the wallet holds
static BRTransaction *requested(void *info, UInt256 h)
{
    (void)info;
    return (g_serve && UInt256Eq(g_serve->txHash, h)) ? BRTransactionCopy(g_serve) : NULL;
}

static BRTransaction *makeTx(size_t outputs)
{
    BRTransaction *tx = BRTransactionNew();
    uint8_t script[25] = { 0x76, 0xa9, 0x14 }, sig[107];
    UInt256 prev;
    memset(&prev, 0xc3, sizeof(prev));
    memset(sig, 0xb7, sizeof(sig));
    for (int i = 3; i < 23; i++) script[i] = (uint8_t)(0x91 + 7*i);
    script[23] = 0x88; script[24] = 0xac;
    BRTransactionAddInput(tx, prev, 1, 5000000000ULL, script, sizeof(script), sig, sizeof(sig), NULL, 0, TXIN_SEQUENCE);
    for (size_t i = 0; i < outputs; i++) BRTransactionAddOutput(tx, 100000 + i, script, sizeof(script));
    size_t len = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *b = malloc(len);
    len = BRTransactionSerialize(tx, b, len);
    BRSHA256_2(&tx->txHash, b, len);
    free(b);
    return tx;
}

struct reader { int fd; uint8_t *buf; size_t len, cap; };
static void *readAll(void *arg)   // reads one whole message: its header says how long it is
{
    struct reader *r = arg;
    struct pollfd pf = { r->fd, POLLIN, 0 };
    size_t want = HEADER_LENGTH;
    ssize_t n;
    while (r->len < want && poll(&pf, 1, 20000) > 0 && (n = read(r->fd, r->buf + r->len, r->cap - r->len)) > 0) {
        r->len += (size_t)n;
        if (r->len >= HEADER_LENGTH) want = HEADER_LENGTH + UInt32GetLE(&r->buf[16]);
        if (want > r->cap) break;
    }
    return NULL;
}

struct call { BRPeer *p; uint8_t msg[37]; int r; };
static void *callGetdata(void *arg) { struct call *c = arg; c->r = _BRPeerAcceptGetdataMessage(c->p, c->msg, sizeof(c->msg)); return NULL; }

static size_t g_stack = 1024*1024;
static struct reader ask(BRPeer *p, int far, UInt256 h)
{
    struct reader r = { far, malloc(1 << 20), 0, 1 << 20 };
    struct call c = { p, { 1 }, 0 };
    pthread_t rd, th;
    pthread_attr_t a;
    UInt32SetLE(&c.msg[1], inv_tx);
    UInt256Set(&c.msg[5], h);
    pthread_attr_init(&a);
    pthread_attr_setstacksize(&a, g_stack);
    pthread_create(&rd, NULL, readAll, &r);
    pthread_create(&th, &a, callGetdata, &c);
    pthread_join(th, NULL);
    pthread_join(rd, NULL);
    struct pollfd more = { far, POLLIN, 0 };
    if (c.r != 1 || poll(&more, 1, 0) != 0) r.len = 0;   // refused, or something follows the one answer
    return r;
}

static int servedAs(const struct reader *r, const char *type, const BRTransaction *tx)
{
    size_t len = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *b = malloc(len);
    len = BRTransactionSerialize(tx, b, len);
    int ok = r->len == HEADER_LENGTH + len && strncmp((const char *)r->buf + 4, type, 12) == 0 &&
             memcmp(r->buf + HEADER_LENGTH, b, len) == 0;
    free(b);
    return ok;
}

static char *slurp(const char *path)
{
    FILE *f = fopen(path, "r");
    fseek(f, 0, SEEK_END); long n = ftell(f); rewind(f);
    char *s = calloc(1, (size_t)n + 1);
    if (fread(s, 1, (size_t)n, f) != (size_t)n) s[0] = 0;
    fclose(f);
    return s;
}

int main(int argc, char **argv)
{
    int big = argc > 2 && strcmp(argv[2], "big") == 0, sv[2];
    const char *logPath = argv[1];
    g_out = fdopen(dup(1), "w");
    setvbuf(g_out, NULL, _IONBF, 0);
    if (! freopen(logPath, "w", stdout)) return 2;
    setvbuf(stdout, NULL, _IONBF, 0);

    BRPeer *p = BRPeerNew(BRMainNetParams.magicNumber);
    BRPeerContext *ctx = (BRPeerContext *)p;
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) return 2;
    ctx->socket = sv[0];
    ctx->status = BRPeerStatusConnected;
    ctx->requestedTx = requested;

    uint8_t key[32]; memset(key, 0x42, sizeof(key));
    BRLogTagSetKey(key);
    g_serve = makeTx(big ? 2900 : 2);
    size_t size = BRTransactionSerialize(g_serve, NULL, 0);
    struct reader r;

    if (big) {
        g_stack = 128*1024;
        fprintf(g_out, "[D] a %zu byte transaction, 128 KiB of stack\n", size);
        ck(size > 95000 && BRTransactionSize(g_serve) < TX_MAX_SIZE, "the case is near the limit and is served");
        r = ask(p, sv[1], g_serve->txHash);
        ck(servedAs(&r, MSG_TX, g_serve), "the peer got exactly its bytes");
        free(r.buf);
    }
    else {
        fprintf(g_out, "[A] a %zu byte transaction\n", size);
        r = ask(p, sv[1], g_serve->txHash);
        ck(servedAs(&r, MSG_TX, g_serve), "the peer got exactly its bytes, as tx");
        free(r.buf);
        fprintf(g_out, "[B] a stem transaction\n");
        g_serve->is_dandelion = 1;
        r = ask(p, sv[1], g_serve->txHash);
        ck(servedAs(&r, MSG_DANDELION_TX, g_serve), "same bytes, as dandeliontx");
        free(r.buf);

        fprintf(g_out, "[C] the log\n");
        char *log = slurp(logPath), *save = NULL, want[3][64];
        int lines = 0, bad = 0;
        for (char *l = strtok_r(log, "\n", &save); l; l = strtok_r(NULL, "\n", &save), lines++) {
            snprintf(want[0], 64, "got getdata with 1 item(s)");
            snprintf(want[1], 64, "publishing tx: %s", BR_LOG_TX(g_serve->txHash));
            snprintf(want[2], 64, "sending %s", lines < 3 ? MSG_TX : MSG_DANDELION_TX);
            char *t = strchr(l, ' ');   // after "host:port "
            if (! t || strcmp(t + 1, want[lines % 3]) != 0) bad++;
        }
        ck(strcmp(BR_LOG_TX(g_serve->txHash), "--------") != 0, "the tag is a keyed one");
        ck(lines == 6 && bad == 0, "three known lines for each, the transaction by its tag alone");
        free(log);

        fprintf(g_out, "[E] a hash we do not hold\n");
        UInt256 other; memset(&other, 0x11, sizeof(other));
        r = ask(p, sv[1], other);
        ck(r.len == HEADER_LENGTH + 37 && strncmp((const char *)r.buf + 4, MSG_NOTFOUND, 12) == 0, "answered with notfound");
        free(r.buf);

        fprintf(g_out, "[F] no memory for the bytes\n");
        g_noMemoryFor = size;
        r = ask(p, sv[1], g_serve->txHash);
        g_noMemoryFor = 0;
        ck(r.len == HEADER_LENGTH + 37 && strncmp((const char *)r.buf + 4, MSG_NOTFOUND, 12) == 0, "answered with notfound");
        free(r.buf);
    }

    ctx->socket = -1;
    close(sv[0]); close(sv[1]);
    BRTransactionFree(g_serve);
    BRPeerFree(p);
    fprintf(g_out, g_fail ? "%d FAIL\n" : "PASS\n", g_fail);
    return g_fail ? 1 : 0;
}
