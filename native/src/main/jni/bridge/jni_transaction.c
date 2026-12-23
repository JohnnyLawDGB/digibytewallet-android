/*
 * jni_transaction.c
 *
 * JNI bridge for transaction operations: create, sign, publish, fee estimation.
 *
 * All JNI function names match app.aroundtheblock.wallet.core.bridge.NativeBridge.
 *
 * Note: The C core uses RFC 6979 deterministic nonces for ECDSA signing
 * (via secp256k1_nonce_function_rfc6979 in BRKey.c / BRKeySign).
 */

#include <errno.h>
#include "coin_reservation.h"
#include "jni_bridge.h"
#include "one_family_gate.h"
#include "asset_tx_checks.h"   /* tx_inputs_distinct: no outpoint listed twice (FOREIGN-ASSET-DISTINCT) */
#include "BRDigiDollar.h"
#include "BRNetwork.h"   /* BRNetworkIsTestnet() — runtime network for DD decode */
#include "prepared_send.h"   /* the quote and the checks of a prepared DGB send (fee_quote_kat) */
#include "digidollar_send.h"   /* the preview and the checks of a DigiDollar send (dd_send_preview_kat) */
#include "digidollar_event.h"  /* what a DigiDollar transaction did, for its activity row (digidollar_realtx_kat) */
#include "wallet_holds_own.h"  /* held as one of the wallet's own, not as a kept non-wallet record (in_flight_record_kat) */
#include "send_answers.h"     /* the numbers the send natives answer Kotlin with (BridgeAnswerParityTest) */
#include "BRStrandedSend.h"   /* the sweep's plan: a send goes out behind its unconfirmed ancestors (stranded_send_kat) */

/* ---------- publish result callback ----------
 *
 * BRPeerManagerPublishTx answers this callback EXACTLY ONCE per publish and reports every
 * verdict through it and nothing else: 0 when a peer relays or requests the transaction or a
 * block confirms it; EINVAL for an unsigned tx, for one the wallet judges invalid when a peer
 * asks for it, or for a peer's invalid/non-standard/dust rejection while no other peer had it;
 * ENOTCONN when the peer manager is not connected, from the disconnect path that cancels
 * pending publishes, and when the manager is torn down while the publish is pending;
 * ETIMEDOUT when no peer echoed it back; ECANCELED when the wallet itself removed the
 * transaction (removeTransaction) while it was pending; and EALREADY when this publish
 * duplicated one still pending -- the earlier publish's callback carries the verdict, so
 * EALREADY is consumed here as "no verdict" and never recorded.
 *
 * Passing NULL here — as this bridge did until 2026-08-20 — is not merely "don't tell me".
 * The cancellation loop in _peerDisconnected skips entries whose callback is NULL:
 *
 *     if (manager->publishedTx[i - 1].callback == NULL) continue;
 *
 * so a NULL-callback publish is never cancelled, never freed, and never removed from
 * publishedTx. It sits in the publish list for the life of the peer manager while the app
 * reports the send as successful. Combined with the wallet registration that happens just
 * before publishing, a send the network never accepted still marks its inputs spent — which
 * is how a wallet ends up spending outputs that exist nowhere else, and how the child of such
 * a send becomes an unconfirmable orphan (see OrphanSendPredicate).
 *
 * The context is heap-allocated and freed here: the callback fires asynchronously on a peer
 * thread long after the JNI frame returns, so a stack-local would be a use-after-free.
 */
typedef struct { char txid[65]; } PublishCtx;

/* ---------- publish result registry ----------
 *
 * The callback fires on a PEER thread, asynchronously, long after the Kotlin caller has
 * returned. Kotlin therefore cannot be handed the result directly; it has to be able to ASK
 * later. This is that record — the smallest thing that lets the UI stop saying "Pending" for
 * a transaction the network refused.
 *
 * A fixed ring, not a growing map: this is written from peer threads on every publish for the
 * life of the process, and an unbounded structure here would be a slow leak in the one place
 * that must never fail. Oldest entries are overwritten; a result nobody read within
 * PUBLISH_RESULT_MAX publishes was not being acted on anyway.
 *
 * `pending` (-1) distinguishes "asked before the answer arrived" from "delivered, error 0".
 * Without that the UI would read an in-flight publish as accepted — the exact false-success
 * this whole change exists to remove.
 */
#define PUBLISH_RESULT_MAX 32

typedef struct { char txid[65]; int error; } PublishResult;

static PublishResult g_publishResults[PUBLISH_RESULT_MAX];
static size_t        g_publishResultNext = 0;
static pthread_mutex_t g_publishResultLock = PTHREAD_MUTEX_INITIALIZER;

#define PUBLISH_RESULT_PENDING (-1)

static void _publishResultRecord(const char *txid, int error)
{
    pthread_mutex_lock(&g_publishResultLock);
    /* Overwrite an existing entry for the same txid rather than append: a republish must not
     * leave its older, staler verdict behind for a reader to find first. */
    for (size_t i = 0; i < PUBLISH_RESULT_MAX; i++) {
        if (strncmp(g_publishResults[i].txid, txid, 64) == 0) {
            g_publishResults[i].error = error;
            pthread_mutex_unlock(&g_publishResultLock);
            return;
        }
    }
    PublishResult *slot = &g_publishResults[g_publishResultNext];
    g_publishResultNext = (g_publishResultNext + 1) % PUBLISH_RESULT_MAX;
    memcpy(slot->txid, txid, 64);
    slot->txid[64] = '\0';
    slot->error = error;
    pthread_mutex_unlock(&g_publishResultLock);
}

/* A gate refusal (EPERM) recorded for txid is forgotten: the entry reads "no verdict yet" again. Called when the
 * same bytes pass the gate later (registered, or about to be published): the refusal was true of the earlier
 * try, and left standing it would be read as this one's answer until a peer's callback overwrote it. Any other
 * verdict is left as it is: a republish must not turn a delivered answer back into "pending". */
static void _publishResultForgetRefusal(const char *txid)
{
    pthread_mutex_lock(&g_publishResultLock);
    for (size_t i = 0; i < PUBLISH_RESULT_MAX; i++) {
        if (strncmp(g_publishResults[i].txid, txid, 64) == 0 && g_publishResults[i].error == EPERM) {
            g_publishResults[i].error = PUBLISH_RESULT_PENDING;
        }
    }
    pthread_mutex_unlock(&g_publishResultLock);
}

static void _publishResult(void *info, int error)
{
    PublishCtx *ctx = (PublishCtx *)info;
    if (!ctx) return;
    if (error == EALREADY) {
        /* This publish duplicated one still pending. The ring stays keyed by txid with the first
         * publish's slot, whose callback carries the verdict; recording here would overwrite a
         * pending or delivered verdict with a non-verdict. Consume the context and nothing else. */
        char tag[9];
        LOGD("publishTransaction: already pending tx %s (earlier publish carries the verdict)", BRLogTxTagHex(ctx->txid, tag));
        free(ctx);
        return;
    }
    _publishResultRecord(ctx->txid, error);
    if (error) {
        LOGE("publishTransaction: REJECTED tx %s error=%d (%s) — the network did not "
             "accept this transaction; the wallet still holds it locally",
             BRLogTxTagHex(ctx->txid, (char[9]){0}), error, strerror(error));
    } else {
        LOGI("publishTransaction: accepted tx %s (relayed back by a peer)", BRLogTxTagHex(ctx->txid, (char[9]){0}));
    }
    free(ctx);
}

/* Returns the recorded publish result for a txid, or PUBLISH_RESULT_PENDING (-1) when no
 * verdict has arrived (or the entry aged out of the ring). Kotlin maps this through
 * core/sync/PublishOutcome. */
jint JNICALL
NativeBridge_getPublishResult(JNIEnv *env, jobject thiz,
                                                            jstring txidHex)
{
    (void)thiz;
    if (!txidHex) return PUBLISH_RESULT_PENDING;
    const char *txid = (*env)->GetStringUTFChars(env, txidHex, NULL);
    if (!txid) return PUBLISH_RESULT_PENDING;

    int result = PUBLISH_RESULT_PENDING;
    pthread_mutex_lock(&g_publishResultLock);
    for (size_t i = 0; i < PUBLISH_RESULT_MAX; i++) {
        if (strncmp(g_publishResults[i].txid, txid, 64) == 0) { result = g_publishResults[i].error; break; }
    }
    pthread_mutex_unlock(&g_publishResultLock);

    (*env)->ReleaseStringUTFChars(env, txidHex, txid);
    return result;
}

/* ---------- the wallet's record of a send ----------
 *
 * One owner per object. The wallet keeps its own record of a send and the peer manager is
 * handed the ORIGINAL to broadcast (BRPeerManagerPublishTx / StemPublishTx take ownership and
 * may release it at any time), so the wallet's record must never be the same object -- it is
 * an independent COPY. And the copy is made only when the wallet holds no record of the hash
 * yet: on a re-publish of a send it already holds (the 90-second stranded-send sweep, a manual
 * retry) the wallet keeps the record it has and no copy is made. If the wallet did not take
 * the copy after all -- a peer thread registered the hash between the lookup and the
 * registration (peer threads do not hold PEER_GUARD), or the record is a confirmed
 * non-wallet transaction the wallet keeps no record of -- the copy has no owner and is
 * released here. The timestamp is set first because _BRWalletInsertTx orders by it.
 *
 * Every publish entry point calls this, and only this, before it publishes; the host KAT
 * tx_publish_ownership_kat reads this file and requires exactly that shape.
 *
 * TX-QUEUE (PR 4): the registration is the own-send mode (BR_WALLET_REGISTER_OWN_SEND), checked as
 * trusted and behind the send gate (G2, BRSendGate.h). A send the gate refuses is not taken: the copy is
 * released here like any copy the wallet did not take, and the entry point then stops on
 * _ownSendGateRefused (below) before anything is published.
 *
 * g_registerTookOwn (PR 343 final review): 1 when THIS call put the send into the wallet's own transactions
 * (the copy made here was kept as one of them), 0 on every other path -- a record of the hash was there
 * already, no copy could be made, or the wallet did not take the copy as its own. It is the registration's own
 * answer, so a record a peer thread put there a moment earlier is never read as "taken by this call".
 * registerSend reads it right after this returns, in the same hold of PEER_GUARD, to tell "taken now" from
 * "held already": only a send this call took may be taken back by its caller.
 * Caller holds PEER_GUARD. */
static int g_registerTookOwn = 0;

static void _registerWalletCopy(BRTransaction *tx)
{
    g_registerTookOwn = 0;
    if (!tx->timestamp) tx->timestamp = (uint32_t)time(NULL);
    if (BRWalletTransactionForHash(g_wallet, tx->txHash)) return;   /* already held: nothing to copy */
    BRTransaction *walletCopy = BRTransactionCopy(tx);
    if (!walletCopy) return;                                        /* the peer relay-back re-registers */
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
    /* this wallet signed it: no input check, and the send gate is asked in the same hold of the wallet
     * lock (G2). Whether the wallet took the copy is the registration's own answer (REGISTER-RESULT),
     * read under the wallet's lock, not a lookup made after it. */
    BRWalletRegisterTransactionOutcome(g_wallet, walletCopy, BR_WALLET_REGISTER_OWN_SEND, &held);
    if (!BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(walletCopy);
    g_registerTookOwn = (held == BR_WALLET_REGISTER_KEPT);
}

/* TX-QUEUE (PR 4): 1 when the send gate kept tx out of the wallet, so it must not be published: the wallet
 * does not hold it, and the gate does not let it start (another send of this wallet has fewer than 3
 * confirmations, or the wallet's history is not complete). Asked right after _registerWalletCopy and the
 * release of the coin reservation; on 1 the entry point releases tx and publishes nothing. The core's
 * publish would refuse it as well (G3, BR_SEND_GATE_EPUBLISH); stopping here keeps a refused send from
 * being reported to Kotlin as submitted. A send a peer thread registered meanwhile is held, and goes out.
 * Caller holds PEER_GUARD. */
static int _ownSendGateRefused(const BRTransaction *tx)
{
    BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, tx);
    return !a.held && a.verdict != BR_SEND_GATE_TX_MAY_START;
}

/* PR 343 final review: 1 when the core's publish would refuse tx (G3, BRWalletSendGatePublishAllows: it spends a
 * coin of this wallet and the wallet does not hold it as valid, or the history is not complete and the wallet
 * does not hold it). _ownSendGateRefused passes a send the wallet HOLDS, whatever its validity; the core's publish
 * then refuses one it holds as invalid, answers its callback with BR_SEND_GATE_EPUBLISH before it returns, and
 * lists nothing. Until this was asked here, the entry point returned the txid all the same, and the stem entry
 * reported "stemmed", so Kotlin armed an embargo for a transaction that was never listed. Asked by each publish
 * entry point after _ownSendGateRefused and before the publish; on 1 the entry reports the refusal exactly as it
 * reports the gate's (EPERM recorded, tx released, NULL, and STEM_GATE_REFUSED from the stem entry).
 * The same rule the core asks a moment later, under the same hold of PEER_GUARD; a wallet change by a peer
 * thread in between is still answered by the core's callback (getPublishResult).
 * MACRO CONVENTION: PUBLISH_CORE_REFUSAL_UNFIXED is tested by VALUE (#if); =1 is send_order_bridge_kat's
 * comparison arm (the entries before that review: the core's refusal returned as a txid).
 * Caller holds PEER_GUARD. */
#ifndef PUBLISH_CORE_REFUSAL_UNFIXED
#define PUBLISH_CORE_REFUSAL_UNFIXED 0
#endif
static int _corePublishRefuses(const BRTransaction *tx)
{
#if PUBLISH_CORE_REFUSAL_UNFIXED
    (void)tx;
    return 0;
#else
    return !BRWalletSendGatePublishAllows(g_wallet, tx, NULL);
#endif
}

/* STEM_GATE_REFUSED, what a stem entry point writes to stemmedOut[0] for a gate refusal, is defined in
 * send_answers.h with the other answers Kotlin reads. */

/* ---------- registerSend ----------
 * TX-QUEUE (PR 4, design 5.6 step 3): puts a signed send of this wallet into the wallet behind the send gate
 * (G2) WITHOUT publishing it, so the platform can save the wallet's set before the send goes on the network.
 * The publish that follows finds it held, and its own registration is a no-op (a republish). Answers
 * (send_answers.h; Kotlin SendOrder reads them, and reads any other number as "not sent"):
 *   REGISTER_SEND_TAKEN          the wallet took the send in THIS call. Only this answer lets the caller take
 *                                the send back out when its save does not land;
 *   REGISTER_SEND_HELD_ALREADY   the wallet held the send as one of its own BEFORE this call (the same bytes
 *                                were sent earlier, by this device or seen from the network). It may be saved
 *                                and published again; the caller must never remove it: it did not put it there,
 *                                and it may be on the network (PR 343 final review);
 *   REGISTER_SEND_GATE_REFUSED   the send gate refused it: the wallet does not hold it, nothing is published,
 *                                and the refusal is recorded for its txid (EPERM, getPublishResult);
 *   REGISTER_SEND_NOT_OWN        the gate let it pass, the wallet does not hold it as one of its own
 *                                transactions, and it spends no coin of this wallet (a sweep of a foreign key,
 *                                kept as a non-wallet transaction or not kept): there is nothing of it for the
 *                                wallet's saved set, and the caller publishes it as before;
 *   REGISTER_SEND_NOT_DONE       nothing was done: no wallet or no peer manager (nothing would publish it), or
 *                                bytes that are not one signed transaction; or the gate let it pass, it spends
 *                                a coin of this wallet, and the wallet did not take it (wallet_spend_not_taken,
 *                                wallet_holds_own.h): published, it would spend the wallet's coin with nothing
 *                                of it in the saved set, so it is refused and nothing is published.
 * The coin reservation of the signed bytes ends here on every answer that names a transaction: a held send's
 * coins are spent in the wallet; a refused one, and one nothing will publish (no wallet, no peer manager), leaves
 * nothing signed and unregistered on them. Only bytes that are not a transaction have no reservation to end.
 * Caller: SendOrder (Kotlin) only. */
jint JNICALL
NativeBridge_registerSend(JNIEnv *env, jobject thiz, jbyteArray signedTx)
{
    (void)thiz;
    PEER_GUARD();
    if (!signedTx) return REGISTER_SEND_NOT_DONE;
    jsize txLen = (*env)->GetArrayLength(env, signedTx);
    if (txLen <= 0) return REGISTER_SEND_NOT_DONE;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, signedTx, NULL);
    if (!txBytes) return REGISTER_SEND_NOT_DONE;
    BRTransaction *tx = BRTransactionParseSigned((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, signedTx, txBytes, JNI_ABORT);
    if (!tx) { LOGE("registerSend: failed to parse signed transaction"); return REGISTER_SEND_NOT_DONE; }
    if (!g_wallet || !g_peerManager) {
        /* nothing will publish these bytes: their coins are not left reserved for the 60 s (PR 343 final review) */
        coin_reservation_release(tx->txHash);
        BRTransactionFree(tx);
        return REGISTER_SEND_NOT_DONE;
    }

    char txidHex[65];
    for (int i = 0; i < 32; i++) sprintf(txidHex + i * 2, "%02x", tx->txHash.u8[31 - i]);
    txidHex[64] = '\0';

    _registerWalletCopy(tx);
    coin_reservation_release(tx->txHash);
    int tookOwn = g_registerTookOwn;   /* this call's own registration, read in the same hold of PEER_GUARD */
    jint answer;
    if (_ownSendGateRefused(tx)) {
        LOGW("registerSend: the send gate refused tx %s; not held", BRLogTxTagHex(txidHex, (char[9]){0}));
        _publishResultRecord(txidHex, EPERM);
        answer = REGISTER_SEND_GATE_REFUSED;
    } else if (wallet_holds_own(g_wallet, tx)) {   /* a kept non-wallet record is not held: NOT_OWN (review 9) */
        _publishResultForgetRefusal(txidHex);      /* an earlier try's refusal is not this one's answer */
        answer = tookOwn ? REGISTER_SEND_TAKEN : REGISTER_SEND_HELD_ALREADY;
    } else if (wallet_spend_not_taken(g_wallet, tx)) {   /* never "publish without saving" for the wallet's coin */
        LOGW("registerSend: tx %s spends a coin of this wallet and the wallet did not take it; refused, not published",
             BRLogTxTagHex(txidHex, (char[9]){0}));
        answer = REGISTER_SEND_NOT_DONE;
    } else {
        LOGI("registerSend: tx %s is not one of the wallet's own transactions", BRLogTxTagHex(txidHex, (char[9]){0}));
        answer = REGISTER_SEND_NOT_OWN;
    }
    BRTransactionFree(tx);   /* the wallet holds its own copy (_registerWalletCopy); this one is ours */
    return answer;
}

/* ---------- placeInFlightSend ----------
 * TX-QUEUE D7 (design 5.6, "How the in-flight record is loaded", rule 3): a wallet above the 100,000-record
 * checkpoint limit saves its one send in flight in a small record of its own (Kotlin InFlightSend). At the next
 * start that send is appended last to the records the wallet is built from; when there is no checkpoint record
 * to put before it, the wallet is built without it, and the send is offered here instead, each time the scan
 * moves forward and once more at the tip, until the wallet takes it as one of its own.
 *
 * A plain registration in the trusted mode: this is the load of a send this wallet signed and saved, not a new
 * send, so the send gate is not asked (G2 would refuse it: the history is never complete at this point). A send
 * whose coins the wallet does not know yet is kept as a non-wallet transaction, or not kept; the same call takes
 * it in once they are known (the promote branch of the registration). It publishes nothing. Answers:
 *    0  the wallet holds it as one of its own transactions (placed now, or already; wallet_holds_own.h);
 *    1  not placed yet: the wallet does not take it as its own (a kept non-wallet record of it is NOT placed);
 *   -1  nothing was done: no wallet, or bytes that are not one signed transaction.
 * Caller: InFlightSend (Kotlin) only. */
jint JNICALL
NativeBridge_placeInFlightSend(JNIEnv *env, jobject thiz, jbyteArray signedTx, jlong timestamp)
{
    (void)thiz;
    PEER_GUARD();   /* reads g_wallet, which a restore or startSync can free */
    if (!g_wallet || !signedTx) return -1;
    jsize txLen = (*env)->GetArrayLength(env, signedTx);
    if (txLen <= 0) return -1;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, signedTx, NULL);
    if (!txBytes) return -1;
    BRTransaction *tx = BRTransactionParseSigned((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, signedTx, txBytes, JNI_ABORT);
    if (!tx) { LOGE("placeInFlightSend: failed to parse the saved send"); return -1; }
    if (!BRTransactionIsSigned(tx)) { BRTransactionFree(tx); return -1; }

    /* "placed" is "held as one of the wallet's OWN transactions" (wallet_holds_own.h), never "some record of the
     * hash": a kept non-wallet record of it (an earlier offer made before its coin was known, or a peer's relay) is
     * not placed, and the registration below is what takes it in once the coin is known (review 9). */
    if (wallet_holds_own(g_wallet, tx)) { BRTransactionFree(tx); return 0; }   /* placed already */
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = (timestamp > 0 && timestamp <= (jlong)UINT32_MAX) ? (uint32_t)timestamp : (uint32_t)time(NULL);
    /* the answer is asked with a copy of our own: tx may be the wallet's after the registration, and a peer thread
     * may release a wallet record at any time. No copy: not placed (offered again), nothing registered. */
    BRTransaction *probe = BRTransactionCopy(tx);
    if (!probe) { BRTransactionFree(tx); return 1; }
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
    BRWalletRegisterTransactionOutcome(g_wallet, tx, BR_WALLET_REGISTER_TRUSTED, &held);
    if (!BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);   /* who owns tx is the registration's answer */
    tx = NULL;
    jint answer = wallet_holds_own(g_wallet, probe) ? 0 : 1;
    BRTransactionFree(probe);
    LOGI("placeInFlightSend: %s", answer == 0 ? "placed" : "not placed yet (its coins are not known)");
    return answer;
}

/* ---------- createTransaction ---------- */

jbyteArray JNICALL
NativeBridge_createTransaction(JNIEnv *env, jobject thiz,
                                                             jstring toAddress,
                                                             jlong amountSatoshis,
                                                             jlong feePerKb) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet) {
        LOGW("createTransaction: wallet not initialized");
        return NULL;
    }
    if (!toAddress) {
        LOGW("createTransaction: toAddress is null");
        return NULL;
    }
    if (amountSatoshis <= 0) {
        LOGW("createTransaction: invalid amount=%lld", (long long)amountSatoshis);
        return NULL;
    }

    const char *addrChars = (*env)->GetStringUTFChars(env, toAddress, NULL);
    if (!addrChars) return NULL;

    if (!BRAddressIsValid(addrChars)) {
        LOGW("createTransaction: invalid address");
        (*env)->ReleaseStringUTFChars(env, toAddress, addrChars);
        return NULL;
    }

    /* Build at the caller's rate, if specified, for this one build only. The rate is handed to the
     * builder rather than set on the wallet: the wallet's rate is shared state that later builds
     * read (asset sends, sweeps, a later send at the default rate) and that peers' feefilter
     * messages and concurrent builds update, so a custom rate never touches it. */
    BRTransaction *tx = BRWalletCreateTransactionAtFeePerKb(g_wallet, (uint64_t)amountSatoshis, addrChars,
                                                            feePerKb > 0 ? (uint64_t)feePerKb : 0);
    (*env)->ReleaseStringUTFChars(env, toAddress, addrChars);

    if (!tx) {
        LOGW("createTransaction: BRWalletCreateTransaction returned NULL (insufficient funds?)");
        return NULL;
    }

    /* Serialize the unsigned transaction */
    size_t txLen = BRTransactionSerialize(tx, NULL, 0);
    if (txLen == 0) {
        LOGE("createTransaction: serialization returned 0 length");
        BRTransactionFree(tx);
        return NULL;
    }

    uint8_t buf[txLen];
    txLen = BRTransactionSerialize(tx, buf, sizeof(buf));

    jbyteArray result = (*env)->NewByteArray(env, (jsize)txLen);
    if (result) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)txLen, (jbyte *)buf);
    }

    BRTransactionFree(tx);
    LOGD("createTransaction: created tx, %zu bytes", txLen);
    return result;
}

/* ---------- signTransaction ---------- */

jbyteArray JNICALL
NativeBridge_signTransaction(JNIEnv *env, jobject thiz,
                                                           jbyteArray unsignedTx) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;

    if (!g_wallet) {
        LOGW("signTransaction: wallet not initialized");
        return NULL;
    }
    if (!seed_is_valid()) {
        LOGW("signTransaction: session not unlocked (no seed)");
        return NULL;
    }
    if (!unsignedTx) {
        LOGW("signTransaction: unsignedTx is null");
        return NULL;
    }

    jsize txLen = (*env)->GetArrayLength(env, unsignedTx);
    if (txLen <= 0) {
        LOGW("signTransaction: empty tx data");
        return NULL;
    }

    jbyte *txBytes = (*env)->GetByteArrayElements(env, unsignedTx, NULL);
    if (!txBytes) return NULL;

    /* Parse the serialized transaction */
    BRTransaction *tx = BRTransactionParse((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, unsignedTx, txBytes, JNI_ABORT);

    if (!tx) {
        LOGE("signTransaction: failed to parse transaction");
        return NULL;
    }

    /* FOREIGN-ASSET-DISTINCT: the bytes are the caller's, so their inputs are the caller's list. Every
     * input names a different outpoint, or nothing is signed and no coin is claimed. */
    if (!tx_inputs_distinct(tx)) {
        LOGW("signTransaction: an outpoint is listed twice among the inputs; not signed");
        BRTransactionFree(tx);
        return NULL;
    }

    /* ONE-FAMILY: this generic signer never signs a DigiDollar output, an output of a dual-family
     * transaction, or an input whose funding transaction the wallet does not hold. DigiDollar is
     * signed only through signApprovedDigiDollar. */
    if (!tx_inputs_one_family_ok(g_wallet, tx)) {
        LOGW("signTransaction: an input belongs to another token family or is not held (ONE-FAMILY)");
        BRTransactionFree(tx);
        return NULL;
    }

    /* Sign with wallet (uses RFC 6979 deterministic nonces internally) */
    /* forkId=0 for DigiByte (same as Bitcoin) */
    int signed_ok = seed_sign_transaction(g_wallet, tx, 0);
    if (!signed_ok) {
        LOGW("signTransaction: BRWalletSignTransaction failed");
        BRTransactionFree(tx);
        return NULL;
    }

    if (!BRTransactionIsSigned(tx)) {
        LOGW("signTransaction: transaction not fully signed");
        BRTransactionFree(tx);
        return NULL;
    }

    /* Serialize signed transaction */
    size_t signedLen = BRTransactionSerialize(tx, NULL, 0);
    if (signedLen == 0) {
        LOGE("signTransaction: signed tx serialization returned 0");
        BRTransactionFree(tx);
        return NULL;
    }

    uint8_t signedBuf[signedLen];
    signedLen = BRTransactionSerialize(tx, signedBuf, sizeof(signedBuf));

    jbyteArray result = (*env)->NewByteArray(env, (jsize)signedLen);
    if (result) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)signedLen, (jbyte *)signedBuf);
    }

    BRTransactionFree(tx);
    LOGD("signTransaction: signed tx, %zu bytes", signedLen);
    return result;
}

/* ---------- a prepared DGB send: quoteTransaction, signPreparedTransaction ----------
 *
 * The fee a DGB send's confirmation shows is the fee of the transaction that is signed. Review builds
 * the send (createTransaction) and quotes the bytes here; after the credential prompt the SAME bytes
 * come back to be signed. Kotlin holds them as bytes plus the quote, never a native object, so
 * nothing native outlives the prompt -- and the wallet may have changed while it was up, which is
 * why signing checks them first. Both decisions live in prepared_send.h, which fee_quote_kat runs
 * against the live core on the host; this file only parses, calls and serializes. */

/* [fee, vsize] of unsigned bytes the wallet built: the fee is the transaction's inputs minus its
 * outputs, the vsize the size it was built at. NULL when the bytes do not parse or the fee is
 * unknown (an input is not a transaction the wallet holds). Reads the wallet; changes nothing. */
jlongArray JNICALL
NativeBridge_quoteTransaction(JNIEnv *env, jobject thiz, jbyteArray unsignedTx)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !unsignedTx) return NULL;

    jsize txLen = (*env)->GetArrayLength(env, unsignedTx);
    if (txLen <= 0) return NULL;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, unsignedTx, NULL);
    if (!txBytes) return NULL;
    BRTransaction *tx = BRTransactionParse((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, unsignedTx, txBytes, JNI_ABORT);
    if (!tx) {
        LOGE("quoteTransaction: failed to parse transaction");
        return NULL;
    }

    uint64_t fee = 0, vsize = 0;
    int quoted = prepared_send_quote(g_wallet, tx, &fee, &vsize);
    BRTransactionFree(tx);
    if (!quoted) {
        LOGW("quoteTransaction: the fee is unknown -- an input is not a transaction the wallet holds");
        return NULL;
    }

    jlongArray result = (*env)->NewLongArray(env, 2);
    if (result) {
        jlong quote[2] = { (jlong)fee, (jlong)vsize };
        (*env)->SetLongArrayRegion(env, result, 0, 2, quote);
    }
    return result;
}

/* The "<vout>|<satoshis>|<scriptHex>" outputs of unsigned bytes the wallet built, for the review's
 * check of the payment and change it will ask the owner to approve. The draft carries each input's
 * scriptPubKey and amount where its signature will go, a form only BRTransactionParse reads: the
 * review once used getRawTransactionOutputs, which row 9 made network-format only, and every DGB send
 * stopped at "Transaction not sent" (4.1.2 Wave 10). Never outside bytes. Changes nothing. */
jobjectArray JNICALL
NativeBridge_getBuiltTransactionOutputs(JNIEnv *env, jobject thiz, jbyteArray unsignedTx)
{
    (void)thiz;
    if (!unsignedTx) return NULL;

    jsize txLen = (*env)->GetArrayLength(env, unsignedTx);
    if (txLen <= 0) return NULL;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, unsignedTx, NULL);
    if (!txBytes) return NULL;
    BRTransaction *tx = BRTransactionParse((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, unsignedTx, txBytes, JNI_ABORT);
    if (!tx) {
        LOGE("getBuiltTransactionOutputs: failed to parse transaction");
        return NULL;
    }

    jobjectArray result = bridge_transaction_outputs(env, tx, "getBuiltTransactionOutputs");
    BRTransactionFree(tx);
    return result;
}

/* Sign prepared unsigned bytes, or NULL: only the send that was approved -- amountSats to toAddress
 * at approvedFeeSats. Before signing, the bytes' outputs must be exactly that payment plus at most one
 * change output to an address of this wallet, they must pay exactly approvedFeeSats, and they must
 * spend only coins the wallet's selection would spend (BRWalletSelectableUTXOs, each asked alone via
 * BRWalletOutpointSelectable; SEND-GATE-SET); after signing, the signed
 * transaction must pass the same check, or nothing is handed back to be broadcast. It signs those
 * bytes and nothing else: no build, no publish (the publish entry points stay publishTransaction /
 * publishTransactionStem, which tx_publish_ownership_kat watches). */
jbyteArray JNICALL
NativeBridge_signPreparedTransaction(JNIEnv *env, jobject thiz, jbyteArray unsignedTx, jstring toAddress,
                                     jlong amountSats, jlong approvedFeeSats)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet) {
        LOGW("signPreparedTransaction: wallet not initialized");
        return NULL;
    }
    if (!seed_is_valid()) {
        LOGW("signPreparedTransaction: session not unlocked (no seed)");
        return NULL;
    }
    if (!unsignedTx || !toAddress || amountSats <= 0 || approvedFeeSats <= 0) {
        LOGW("signPreparedTransaction: no prepared bytes, or no approved payment or fee");
        return NULL;
    }

    /* The approved payment's script, from the approved destination. */
    uint8_t payScript[128];
    size_t payScriptLen = 0;
    const char *addr = (*env)->GetStringUTFChars(env, toAddress, NULL);
    if (!addr) return NULL;
    if (BRAddressIsValid(addr)) {
        size_t need = BRAddressScriptPubKey(NULL, 0, addr);
        if (need > 0 && need <= sizeof(payScript)) payScriptLen = BRAddressScriptPubKey(payScript, sizeof(payScript), addr);
    }
    (*env)->ReleaseStringUTFChars(env, toAddress, addr);
    if (payScriptLen == 0) {
        LOGW("signPreparedTransaction: the approved destination is not an address");
        return NULL;
    }

    jsize txLen = (*env)->GetArrayLength(env, unsignedTx);
    if (txLen <= 0) return NULL;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, unsignedTx, NULL);
    if (!txBytes) return NULL;
    BRTransaction *tx = BRTransactionParse((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, unsignedTx, txBytes, JNI_ABORT);
    if (!tx) {
        LOGE("signPreparedTransaction: failed to parse the prepared transaction");
        return NULL;
    }

    /* FOREIGN-ASSET-DISTINCT: the prepared bytes come back from the caller, so their inputs are the
     * caller's list. Every input names a different outpoint, or nothing is signed and no coin is
     * claimed. */
    if (!tx_inputs_distinct(tx)) {
        LOGW("signPreparedTransaction: an outpoint is listed twice among the inputs; not signed");
        BRTransactionFree(tx);
        return NULL;
    }

    /* Before signing: exactly the approved payment and fee, and only coins still the wallet's plain ones. */
    PreparedSendVerdict verdict;
    if ((verdict = prepared_send_check(g_wallet, tx, payScript, payScriptLen, (uint64_t)amountSats,
                                       (uint64_t)approvedFeeSats)) != PREPARED_SEND_OK) {
        LOGW("signPreparedTransaction: not signed -- the prepared send no longer matches its approval (verdict %d)",
             (int)verdict);
        BRTransactionFree(tx);
        return NULL;
    }

    /* Sign with wallet (RFC 6979 deterministic nonces); forkId=0 for DigiByte. */
    int signedOk = seed_sign_transaction(g_wallet, tx, 0);
    if (!signedOk || !BRTransactionIsSigned(tx)) {
        LOGW("signPreparedTransaction: signing failed");
        if (signedOk) coin_reservation_release(tx->txHash);   /* the claim seed_sign_transaction took */
        BRTransactionFree(tx);
        return NULL;
    }

    /* After signing: the transaction that would be broadcast is still exactly the approved send. */
    if ((verdict = prepared_send_check(g_wallet, tx, payScript, payScriptLen, (uint64_t)amountSats,
                                       (uint64_t)approvedFeeSats)) != PREPARED_SEND_OK) {
        LOGE("signPreparedTransaction: the signed transaction is not the approved send (verdict %d); not returned",
             (int)verdict);
        coin_reservation_release(tx->txHash);   /* never broadcast: its coins are free again */
        BRTransactionFree(tx);
        return NULL;
    }

    size_t signedLen = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *signedBuf = signedLen ? malloc(signedLen) : NULL;
    if (!signedBuf) {
        LOGE("signPreparedTransaction: could not serialize the signed transaction");
        coin_reservation_release(tx->txHash);   /* nothing signed is handed back: its coins are free again */
        BRTransactionFree(tx);
        return NULL;
    }
    signedLen = BRTransactionSerialize(tx, signedBuf, signedLen);
    UInt256 signedHash = tx->txHash;
    BRTransactionFree(tx);

    jbyteArray result = signedLen ? (*env)->NewByteArray(env, (jsize)signedLen) : NULL;
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)signedLen, (jbyte *)signedBuf);
    free(signedBuf);
    if (!result) {   /* nothing signed is handed back (review 9): its coins are free again, and a retry may sign */
        LOGE("signPreparedTransaction: could not hand the signed transaction back");
        coin_reservation_release(signedHash);
        return NULL;
    }
    LOGD("signPreparedTransaction: signed tx");   /* no size or fee: they identify it on chain (row 30, R7) */
    return result;
}

/* ---------- publishTransaction ---------- */

jstring JNICALL
NativeBridge_publishTransaction(JNIEnv *env, jobject thiz,
                                                              jbyteArray signedTx) {
    (void)thiz;
    PEER_GUARD();

    if (!g_wallet || !g_peerManager) {
        LOGW("publishTransaction: wallet or peer manager not initialized");
        return NULL;
    }
    if (!signedTx) {
        LOGW("publishTransaction: signedTx is null");
        return NULL;
    }

    jsize txLen = (*env)->GetArrayLength(env, signedTx);
    if (txLen <= 0) return NULL;

    jbyte *txBytes = (*env)->GetByteArrayElements(env, signedTx, NULL);
    if (!txBytes) return NULL;

    BRTransaction *tx = BRTransactionParseSigned((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, signedTx, txBytes, JNI_ABORT);

    if (!tx) {
        LOGE("publishTransaction: failed to parse signed transaction");
        return NULL;
    }

    /* Get txid before publishing (BRPeerManagerPublishTx takes ownership) */
    UInt256 txHash = tx->txHash;
    char txidHex[65];
    for (int i = 0; i < 32; i++) {
        sprintf(txidHex + i * 2, "%02x", txHash.u8[31 - i]); /* reverse byte order for display */
    }
    txidHex[64] = '\0';

    /* The wallet's record goes in *before* the publish so it is in BRWalletTransactions() the
     * moment publishTransaction returns — otherwise the Kotlin-side save-after-broadcast hook
     * can race the peer relay-back path and persist a stale snapshot. The wallet keeps an
     * independent copy, made only when it holds no record of the hash yet; the peer manager is
     * handed the ORIGINAL below and owns it from then on (see _registerWalletCopy). */
    _registerWalletCopy(tx);
    coin_reservation_release(tx->txHash);   /* the wallet now holds its coins as spent */
    if (_ownSendGateRefused(tx)) {
        LOGW("publishTransaction: the send gate refused tx %s; not published", BRLogTxTagHex(txidHex, (char[9]){0}));
        _publishResultRecord(txidHex, EPERM);   /* reported to Kotlin as the gate's refusal (getPublishResult) */
        BRTransactionFree(tx);
        return NULL;
    }
    if (_corePublishRefuses(tx)) {   /* held, but the core's publish would refuse it (G3): say so, do not return a txid */
        LOGW("publishTransaction: the core's publish would refuse tx %s (held as invalid); not published", BRLogTxTagHex(txidHex, (char[9]){0}));
        _publishResultRecord(txidHex, EPERM);
        BRTransactionFree(tx);
        return NULL;
    }
    _publishResultForgetRefusal(txidHex);   /* a refusal of an earlier try is not this publish's answer */

    /* Publish — BRPeerManagerPublishTx takes ownership of tx, do NOT free it. The context is
       heap-allocated: the callback fires asynchronously on a peer thread AFTER this JNI frame
       returns. Non-NULL callback is load-bearing — see _publishResult. On allocation failure
       fall back to the old NULL behaviour rather than dropping the send entirely: a publish
       that cannot be tracked is still better than no publish at all. */
    PublishCtx *ctx = calloc(1, sizeof(*ctx));
    if (ctx) memcpy(ctx->txid, txidHex, sizeof(ctx->txid));
    BRPeerManagerPublishTx(g_peerManager, tx, ctx, ctx ? _publishResult : NULL);

    LOGD("publishTransaction: submitted tx %s", BRLogTxTagHex(txidHex, (char[9]){0}));
    return (*env)->NewStringUTF(env, txidHex);
}

/* ---------- Dandelion stem / fluff / relay-count ---------- */

/* Parse a 64-char display txid (reversed byte order) into an internal UInt256. */
static UInt256 _u256FromTxidHex(const char *hex) {
    UInt256 h = UINT256_ZERO;
    for (int i = 0; i < 32; i++) {
        unsigned byte = 0;
        if (sscanf(hex + i * 2, "%2x", &byte) != 1) return UINT256_ZERO;
        h.u8[31 - i] = (uint8_t)byte; /* reverse: display -> internal */
    }
    return h;
}

/* Returns NULL when it handled nothing (the caller publishes). Otherwise the tx is registered and
 * broadcast, the txid is returned, and stemmedOut[0] is BRPeerManagerStemPublishTx's result: 1 when
 * it was stemmed (the caller arms the embargo, BRDandelionEmbargo.h), 0 when the capable peer
 * dropped at the stem and it was flooded here instead (no embargo, and no second publish). */
jstring JNICALL
NativeBridge_publishTransactionStem(JNIEnv *env, jobject thiz,
                                                                 jbyteArray signedTx,
                                                                 jintArray stemmedOut) {
    (void)thiz;
    PEER_GUARD();
    if (!g_wallet || !g_peerManager || !signedTx) return NULL;
    if (!stemmedOut || (*env)->GetArrayLength(env, stemmedOut) < 1) return NULL;
    /* Fast no-op when no capable peer is connected — caller floods via
       publishTransaction. Avoids parsing/registering a tx we won't stem. */
    if (!BRPeerManagerHasDandelionPeer(g_peerManager)) return NULL;

    jsize txLen = (*env)->GetArrayLength(env, signedTx);
    if (txLen <= 0) return NULL;
    jbyte *txBytes = (*env)->GetByteArrayElements(env, signedTx, NULL);
    if (!txBytes) return NULL;
    BRTransaction *tx = BRTransactionParseSigned((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, signedTx, txBytes, JNI_ABORT);
    if (!tx) { LOGE("publishTransactionStem: parse failed"); return NULL; }

    UInt256 txHash = tx->txHash;
    char txidHex[65];
    for (int i = 0; i < 32; i++) sprintf(txidHex + i * 2, "%02x", txHash.u8[31 - i]);
    txidHex[64] = '\0';

    /* The wallet's record before the broadcast (same coherence rule as publishTransaction);
     * the peer manager gets the ORIGINAL — see _registerWalletCopy. */
    _registerWalletCopy(tx);
    coin_reservation_release(tx->txHash);   /* the wallet now holds its coins as spent */
    if (_ownSendGateRefused(tx)) {
        LOGW("publishTransactionStem: the send gate refused tx %s; not published", BRLogTxTagHex(txidHex, (char[9]){0}));
        _publishResultRecord(txidHex, EPERM);
        /* A refusal, not "no stem peer": the caller must not fall through to a flood (design 5.2). */
        jint refusedFlag = STEM_GATE_REFUSED;
        (*env)->SetIntArrayRegion(env, stemmedOut, 0, 1, &refusedFlag);
        BRTransactionFree(tx);
        return NULL;
    }
    if (_corePublishRefuses(tx)) {   /* held, but the core's stem would refuse it (G3) and still answer 1 */
        LOGW("publishTransactionStem: the core's publish would refuse tx %s (held as invalid); not published", BRLogTxTagHex(txidHex, (char[9]){0}));
        _publishResultRecord(txidHex, EPERM);
        /* A refusal, never "stemmed": no embargo is armed for a transaction that is not listed, and no flood. */
        jint coreRefusedFlag = STEM_GATE_REFUSED;
        (*env)->SetIntArrayRegion(env, stemmedOut, 0, 1, &coreRefusedFlag);
        BRTransactionFree(tx);
        return NULL;
    }
    _publishResultForgetRefusal(txidHex);   /* a refusal of an earlier try is not this publish's answer */

    /* Heap ctx, not stack — the callback is async and fires long after this frame returns.
       A NULL callback would also make the publish invisible to the cancellation path that
       skips NULL-callback entries, leaving it stuck in publishedTx forever; see
       _publishResult. */
    PublishCtx *stemCtx = calloc(1, sizeof(*stemCtx));
    if (stemCtx) memcpy(stemCtx->txid, txidHex, sizeof(stemCtx->txid));
    int stemmed = BRPeerManagerStemPublishTx(g_peerManager, tx, stemCtx,
                                             stemCtx ? _publishResult : NULL);
    if (!stemmed) {
        /* Rare race: the capable peer dropped after the check above. The tx is
           registered but unbroadcast — flood it so it isn't stranded. */
        if (stemCtx) { free(stemCtx); stemCtx = NULL; }  /* stem never took ownership */
        PublishCtx *floodCtx = calloc(1, sizeof(*floodCtx));
        if (floodCtx) memcpy(floodCtx->txid, txidHex, sizeof(floodCtx->txid));
        BRPeerManagerPublishTx(g_peerManager, tx, floodCtx, floodCtx ? _publishResult : NULL);
        LOGW("publishTransactionStem: no stem peer at submit — flooded instead (tx %s)", BRLogTxTagHex(txidHex, (char[9]){0}));
    } else {
        LOGD("publishTransactionStem: stemmed tx %s", BRLogTxTagHex(txidHex, (char[9]){0}));
    }
    jint stemmedFlag = stemmed ? 1 : 0;
    (*env)->SetIntArrayRegion(env, stemmedOut, 0, 1, &stemmedFlag);
    return (*env)->NewStringUTF(env, txidHex);
}

void JNICALL
NativeBridge_fluffTransaction(JNIEnv *env, jobject thiz, jstring jtxid) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager || !jtxid) return;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return;
    if (strlen(txid) == 64) BRPeerManagerFluffTx(g_peerManager, _u256FromTxidHex(txid));
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
}

jint JNICALL
NativeBridge_getRelayCount(JNIEnv *env, jobject thiz, jstring jtxid) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager || !jtxid) return 0;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return 0;
    jint count = (strlen(txid) == 64)
        ? (jint)BRPeerManagerRelayCount(g_peerManager, _u256FromTxidHex(txid)) : 0;
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return count;
}

/* ---------- isRefusedByNetwork ----------
 * True when the network has refused the transaction on evidence no single peer can supply: peers in
 * at least two network groups rejected it as invalid, non-standard or dust, and no peer has relayed or
 * announced it (BRPeerManagerTxRefusedByNetwork). One peer's rejection is never enough: the
 * stranded-send sweep removes a send, and so gives its coins back, only on this answer. */
jboolean JNICALL
NativeBridge_isRefusedByNetwork(JNIEnv *env, jobject thiz, jstring jtxid) {
    (void)thiz;
    PEER_GUARD();
    if (!g_peerManager || !jtxid) return JNI_FALSE;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return JNI_FALSE;
    jboolean refused = (strlen(txid) == 64 &&
                        BRPeerManagerTxRefusedByNetwork(g_peerManager, _u256FromTxidHex(txid))) ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return refused;
}

/* ---------- removeTransaction ----------
 * Drop a transaction (and any dependents) from the wallet, restoring the
 * balance view. Used to clear a phantom unconfirmed send that can never confirm
 * — a double-spend whose inputs were already spent by a confirmed tx. Guarded
 * by a transaction-exists check so an unknown hash is a harmless no-op.
 *
 * Routed through the one manager-locked removal so the publish list and the
 * wallet agree about every object: a record the wallet releases here leaves no
 * list entry naming it. PEER_GUARD serialises g_peerManager the same way the
 * other broadcast-path entry points do.
 *
 * That route removes from the wallet the manager was built with, so it is taken
 * only while that is this g_wallet: createWalletFromBytes / recoverWalletFromBytes
 * set g_walletSwapped BEFORE they begin swapping the wallet, and until the next
 * startSync rebuilds the manager the two names stand for different wallets — so
 * the marker is already set for the whole of any window in which they differ,
 * including while the new wallet is being built. A plain reconnect request
 * (g_peerManagerNeedsRecreate from forceReconnect, or a rescan deferring the
 * recreate) leaves the pair intact, so it does not switch this route off.
 * With the marker set — and when there is no manager at all, so no publish list
 * — the wallet removal stands alone on g_wallet, exactly as it did before.
 *
 * The return value says whether g_wallet has really let go of the record: the
 * caller deletes its own rows for this hash on a true return, and a row deleted
 * while the wallet still holds the record could never be cleared again. */
jboolean JNICALL
NativeBridge_removeTransaction(JNIEnv *env, jobject thiz, jstring jtxid) {
    (void)thiz;
    PEER_GUARD();
    if (!g_wallet || !jtxid) return JNI_FALSE;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return JNI_FALSE;
    jboolean removed = JNI_FALSE;
    if (strlen(txid) == 64) {
        UInt256 h = _u256FromTxidHex(txid);
        if (BRWalletTransactionForHash(g_wallet, h)) {
            if (g_peerManager && !g_walletSwapped) {
                BRPeerManagerRemoveTransaction(g_peerManager, h);
            } else {
                BRWalletRemoveTransaction(g_wallet, h);
            }
            /* Report on what g_wallet holds now, not on which path ran. */
            removed = BRWalletTransactionForHash(g_wallet, h) ? JNI_FALSE : JNI_TRUE;
            if (removed) LOGI("removeTransaction: dropped tx %s", BRLogTxTagHex(txid, (char[9]){0}));
            else LOGW("removeTransaction: tx %s is still held by the wallet — reporting not dropped", BRLogTxTagHex(txid, (char[9]){0}));
        }
    }
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return removed;
}

/* ---------- isTransactionValid ----------
 * Returns false when the tx's inputs are already spent by another (confirmed)
 * tx — i.e. a double-spend that can never confirm. Returns true for unknown
 * hashes (don't act on a tx the wallet doesn't hold). */
jboolean JNICALL
NativeBridge_isTransactionValid(JNIEnv *env, jobject thiz, jstring jtxid) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (!g_wallet || !jtxid) return JNI_TRUE;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return JNI_TRUE;
    jboolean valid = JNI_TRUE;
    if (strlen(txid) == 64) {
        /* a copy taken under the wallet lock: no wallet pointer is kept past it (tx_read_snapshot_kat) */
        BRTransaction *tx = BRWalletCopyTransactionForHash(g_wallet, _u256FromTxidHex(txid));
        if (tx) valid = BRWalletTransactionIsValid(g_wallet, tx) ? JNI_TRUE : JNI_FALSE;
        if (tx) BRTransactionFree(tx);
    }
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return valid;
}

/* The lowest server-reported height since the last takeUnprovableServerHeight that nothing the wallet holds could
 * check (BR_SERVER_HEIGHT_UNPROVABLE), 0 = none. The reconcile offers a scan from it: that scan is the proof. */
static uint32_t g_unprovableServerHeight = 0;

static void _noteUnprovableServerHeight(uint32_t height)
{
    uint32_t cur = __atomic_load_n(&g_unprovableServerHeight, __ATOMIC_RELAXED);
    while ((cur == 0 || height < cur) &&
           ! __atomic_compare_exchange_n(&g_unprovableServerHeight, &cur, height, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) {}
}

/* A confirmation height a server reported never confirms by itself (N1/K4): BRPeerManagerApplyServerHeight
 * refuses a height the wallet's chain does not vouch for, re-checks a block it holds over the peer-to-peer
 * path (the tx stays pending until a peer's block confirms it), and answers UNPROVABLE for a height nothing
 * it holds can check (4.1.3 row 1), which is noted for the reconcile. Caller holds PEER_GUARD. */
static BRServerHeightResult _applyServerHeight(UInt256 txHash, jlong blockHeight, jlong blockTimestamp, const char *who)
{
    if (!g_peerManager || blockHeight <= 0 || blockHeight >= (jlong)TX_UNCONFIRMED) return BR_SERVER_HEIGHT_REFUSED;
    BRServerHeightResult r = BRPeerManagerApplyServerHeight(g_peerManager, txHash, (uint32_t)blockHeight,
                                                            (uint32_t)blockTimestamp);
    LOGI("%s: server height %ld -> %s", who, (long)blockHeight,
         r == BR_SERVER_HEIGHT_TAKEN ? "taken" :
         r == BR_SERVER_HEIGHT_RECHECKING ? "re-checking the block over P2P; stays pending" :
         r == BR_SERVER_HEIGHT_UNPROVABLE ? "unprovable: nothing the wallet holds can check it; a scan from it can" :
         "refused: the wallet's chain does not vouch for it; stays pending");
    if (r == BR_SERVER_HEIGHT_UNPROVABLE) _noteUnprovableServerHeight((uint32_t)blockHeight);
    return r;
}

jlong JNICALL
NativeBridge_takeUnprovableServerHeight(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jlong)__atomic_exchange_n(&g_unprovableServerHeight, 0, __ATOMIC_RELAXED);
}

/* ---------- registerRawTransaction ----------
 *
 * Injects a node-verified transaction into the wallet. Used by
 * ChainReconciliationService when a UTXO appears on one of our addresses
 * on-chain but was missed by the SPV bloom scan (stale peers, merkleblock
 * drops, etc.).
 *
 * The caller is responsible for merkle-proof-verifying the tx against a
 * block header the wallet already trusts — this function only validates
 * that the tx is signed, parses correctly, and belongs to the wallet
 * (BRWalletRegisterTransaction does the ownership check).
 *
 * Returns JNI_TRUE if the tx was added, JNI_FALSE otherwise (duplicate,
 * unsigned, parse failure, or tx not associated with any wallet key). */

jboolean JNICALL
NativeBridge_registerRawTransaction(JNIEnv *env, jobject thiz,
                                                                  jbyteArray rawTx,
                                                                  jlong blockHeight,
                                                                  jlong blockTimestamp) {
    (void)thiz;
    PEER_GUARD();   /* reads g_wallet and g_peerManager, which a restore or startSync can free */
    if (!g_wallet || !rawTx) return JNI_FALSE;

    jsize txLen = (*env)->GetArrayLength(env, rawTx);
    jbyte *txBytes = (*env)->GetByteArrayElements(env, rawTx, NULL);
    if (!txBytes || txLen <= 0) return JNI_FALSE;

    BRTransaction *tx = BRTransactionParseSigned((const uint8_t *)txBytes, (size_t)txLen);
    (*env)->ReleaseByteArrayElements(env, rawTx, txBytes, JNI_ABORT);

    if (!tx) {
        LOGE("registerRawTransaction: failed to parse raw tx");
        return JNI_FALSE;
    }
    if (!BRTransactionIsSigned(tx)) {
        LOGE("registerRawTransaction: tx is not signed");
        BRTransactionFree(tx);
        return JNI_FALSE;
    }

    /* Fast-path duplicate check — avoids the memory leak in
     * BRWalletRegisterTransaction's duplicate branch. */
    /* The wallet's record is read from a copy taken under its lock (tx_read_snapshot_kat). */
    BRTransaction *existing = BRWalletCopyTransactionForHash(g_wallet, tx->txHash);
    if (existing) {
        /* Already registered. A tx first detected while pending can strand at TX_UNCONFIRMED in CF-only
         * mode, because the confirming block's cfilter is not re-requested once the scan has passed it;
         * this path is how it gets confirmed. The server's height is not the proof (N1/K4): a block the
         * wallet holds is re-checked over P2P and confirms through the normal solicited delivery (which
         * also releases a withheld DigiDollar/asset credit); see _applyServerHeight. */
        int promoted = JNI_FALSE;
        if (existing->blockHeight == TX_UNCONFIRMED) {
            promoted = _applyServerHeight(existing->txHash, blockHeight, blockTimestamp, "registerRawTransaction")
                       == BR_SERVER_HEIGHT_TAKEN ? JNI_TRUE : JNI_FALSE;
        } else {
            LOGD("registerRawTransaction: duplicate (already confirmed), skipping");
        }
        BRTransactionFree(existing);
        BRTransactionFree(tx);
        return promoted;
    }

    /* Registered unconfirmed; the server's height is applied after, through the same rule (N1/K4). */
    tx->blockHeight = TX_UNCONFIRMED;
    tx->timestamp = 0;

    UInt256 txHash = tx->txHash;
    /* The height is the server's, not proven by this wallet: the tx's signatures on wallet coins are
     * checked at any height (BRWalletRegisterTransactionUnproven), now and at every balance rebuild. */
    BRWalletRegisterOutcome held = BR_WALLET_REGISTER_REFUSED;
    int ok = BRWalletRegisterTransactionOutcome(g_wallet, tx, BR_WALLET_REGISTER_UNPROVEN, &held);
    /* Who owns tx now is the registration's own answer (REGISTER-RESULT): the wallet, when it kept tx as
     * one of its transactions or as an unconfirmed non-wallet tx (tx is forced unconfirmed above, so a
     * non-wallet tx registered here is kept as foreign while the kept set has room); otherwise this
     * function, which frees it -- a refused tx (a non-wallet tx past the kept set's bounds, out of range,
     * an unconfirmed tx that does not validly sign a wallet output), or a copy of a hash a peer thread
     * registered since the lookup above. tx is not named again below. */
    if (!BRWalletRegisterOutcomeHeld(held)) BRTransactionFree(tx);
    tx = NULL;
    if (!ok) {
        LOGW("registerRawTransaction: tx not associated with wallet");
        return JNI_FALSE;
    }
    LOGI("registerRawTransaction: registered tx (server height %ld)", (long)blockHeight);
    if (_applyServerHeight(txHash, blockHeight, blockTimestamp, "registerRawTransaction") == BR_SERVER_HEIGHT_UNPROVABLE) {
        /* Nothing the wallet holds can check where it was mined, so it is not kept on the server's word -- as a
         * pending receive it would be credited and later swept, and the next reconcile would add it again. The
         * height is noted; a scan from it finds a real transaction through the peer-to-peer path (4.1.3 row 1).
         * TX-QUEUE (PR 4, design 6.4): through the manager when one is paired with this wallet, as removeTransaction
         * does, so no publish-list entry is left naming a record the wallet released. */
        if (g_peerManager && !g_walletSwapped) {
            BRPeerManagerRemoveTransaction(g_peerManager, txHash);
        } else {
            BRWalletRemoveTransaction(g_wallet, txHash);
        }
        LOGI("registerRawTransaction: not kept (unprovable height %ld)", (long)blockHeight);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

/* ---------- confirmTransaction ---------- */
/* Promote an ALREADY-REGISTERED wallet tx from TX_UNCONFIRMED to a real
 * confirming height, driven by txid alone (no raw hex needed). The txid-based
 * confirmation-reconcile uses this: it enumerates the wallet's own pending txs
 * and asks the node for each one's height, so it recovers a stuck-pending tx
 * even when the node's UTXO enumeration (scantxoutset) never surfaces it — e.g.
 * a 0-value DigiDollar token output that a dust filter omits, which the
 * address/UTXO-based reconcile can't reach.
 * BRWalletUpdateTransactions sets the height and re-runs _BRWalletUpdateBalance,
 * which releases the withheld DigiDollar/asset credit. Returns true only if a
 * known, still-unconfirmed tx was promoted with a confirmed height. */
jboolean JNICALL
NativeBridge_confirmTransaction(JNIEnv *env, jobject thiz,
                                                             jstring txHashHex,
                                                             jlong blockHeight,
                                                             jlong blockTimestamp) {
    (void)thiz;
    PEER_GUARD();   /* reads g_wallet and g_peerManager, which a restore or startSync can free */
    if (!g_wallet || !txHashHex) return JNI_FALSE;
    if (blockHeight <= 0 || blockHeight >= (jlong)TX_UNCONFIRMED) return JNI_FALSE;

    const char *hashStr = (*env)->GetStringUTFChars(env, txHashHex, NULL);
    if (!hashStr) return JNI_FALSE;

    jboolean promoted = JNI_FALSE;
    if (strlen(hashStr) == 64) {
        UInt256 h = UInt256Reverse(uint256(hashStr)); /* display BE -> internal LE */
        /* the height is read from a copy taken under the wallet lock (tx_read_snapshot_kat) */
        BRTransaction *existing = BRWalletCopyTransactionForHash(g_wallet, h);
        int pending = existing && existing->blockHeight == TX_UNCONFIRMED;
        if (existing) BRTransactionFree(existing);
        if (pending) {
            promoted = _applyServerHeight(h, blockHeight, blockTimestamp, "confirmTransaction") == BR_SERVER_HEIGHT_TAKEN
                       ? JNI_TRUE : JNI_FALSE;
        }
    }
    (*env)->ReleaseStringUTFChars(env, txHashHex, hashStr);
    return promoted;
}

/* ---------- getEstimatedFee ---------- */

jlong JNICALL
NativeBridge_getEstimatedFee(JNIEnv *env, jobject thiz,
                                                           jint priority) {
    (void)env;
    (void)thiz;
    (void)priority;

    /* DigiByte has 15-second blocks and no fee market.
     * All transactions at the minimum relay fee confirm in the next block.
     * Return DEFAULT_FEE_PER_KB (100 sat/byte) for all priority levels. */
    return (jlong)DEFAULT_FEE_PER_KB;
}

/* ---------- isValidDigiDollarAddress ---------- */
jboolean JNICALL
NativeBridge_isValidDigiDollarAddress(JNIEnv *env, jobject thiz, jstring addr) {
    (void)thiz;
    if (! addr) return JNI_FALSE;
    const char *s = (*env)->GetStringUTFChars(env, addr, NULL);
    uint8_t key[32];
    /* Runtime network — MUST match the encode side (getDigiDollarReceiveAddress
     * uses BRNetworkIsTestnet()). NOT compile-time #ifdef BITCOIN_TESTNET: the
     * mainnet flavor builds with -DBITCOIN_TESTNET=0, which still DEFINES the
     * macro, so #ifdef was ALWAYS true and forced testnet decode on mainnet —
     * rejecting every valid DD… address (accepted TD… only). */
    int isTestnet = BRNetworkIsTestnet();
    int ok = s && BRDigiDollarAddressDecode(key, s, isTestnet);
    if (s) (*env)->ReleaseStringUTFChars(env, addr, s);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/* ---------- digiDollarTxType: classify a registered tx for the activity list ---------- */
/* Returns the DigiDollar tx type for the wallet-known tx with this display (BE)
 * txid: 1=MINT, 2=TRANSFER, 3=REDEEM, or 0 if the tx isn't a DigiDollar tx (or
 * isn't known to the wallet). Read-only, display-only — lets the UI label a row
 * DigiDollar vs DGB. Uses the same BE->LE reversal + BRWalletTransactionForHash
 * lookup as outpointSpentState; BRDigiDollarTxType is the sovereign native
 * classifier (DD version-marker + OP_RETURN type push). */
jint JNICALL
NativeBridge_digiDollarTxType(JNIEnv *env, jobject thiz, jstring txHashHex) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (! g_wallet || ! txHashHex) return 0;
    const char *hashStr = (*env)->GetStringUTFChars(env, txHashHex, NULL);
    if (! hashStr) return 0;

    jint type = 0;
    if (strlen(hashStr) == 64) {
        UInt256 hash = UInt256Reverse(uint256(hashStr)); /* display BE -> internal LE */
        /* a copy taken under the wallet lock (tx_read_snapshot_kat) */
        BRTransaction *tx = BRWalletCopyTransactionForHash(g_wallet, hash);
        if (tx) type = BRDigiDollarTxType(tx);
        if (tx) BRTransactionFree(tx);
    }
    (*env)->ReleaseStringUTFChars(env, txHashHex, hashStr);
    return type;
}

/* ---------- digiDollarEvent: what a DigiDollar transaction did, for its activity row ----------
 *
 * The row says what the transaction IS -- minted, sent, received, moved to the wallet itself, redeemed
 * -- computed in digidollar_event.h (digidollar_realtx_kat runs it on the host) from the wallet's own
 * view of the transaction: whose outputs it pays, and whose outputs its inputs spend and how many
 * cents of DigiDollar those held. The DGB the transaction moves is not an input: a mint sends DGB
 * away as collateral while dollars arrive, and a redemption brings DGB back while dollars are burned.
 * Display-only; reads the wallet, changes nothing. */
static int _ddEventPaysWallet(void *ctx, const BRTxOutput *output)
{
    return output->address[0] != '\0' && BRWalletContainsAddress((BRWallet *)ctx, output->address);
}

static int _ddEventSpendsWallet(void *ctx, const BRTxInput *input, int64_t *ddCents)
{
    BRWallet *wallet = (BRWallet *)ctx;
    /* a copy taken under the wallet lock (tx_read_snapshot_kat); freed on every path */
    BRTransaction *spent = BRWalletCopyTransactionForHash(wallet, input->txHash);
    int pays = 0;
    *ddCents = -1;
    if (spent && input->index < spent->outCount) {
        const BRTxOutput *output = &spent->outputs[input->index];
        if (output->address[0] != '\0' && BRWalletContainsAddress(wallet, output->address)) {
            *ddCents = BRDigiDollarOutputAmount(spent, input->index);   /* -1: a DGB coin, not DigiDollar */
            pays = 1;
        }
    }
    if (spent) BRTransactionFree(spent);
    return pays;
}

/* `[kind, cents, changeCents]` for the wallet-known tx with this display (BE) txid -- kind 0 (none),
 * 1 minted, 2 sent, 3 received, 4 to the wallet itself, 5 redeemed -- or NULL when the wallet does
 * not hold the transaction. */
jlongArray JNICALL
NativeBridge_digiDollarEvent(JNIEnv *env, jobject thiz, jstring txHashHex) {
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (! g_wallet || ! txHashHex) return NULL;
    const char *hashStr = (*env)->GetStringUTFChars(env, txHashHex, NULL);
    if (! hashStr) return NULL;

    int known = 0;
    DdEvent ev = { DD_EVENT_NONE, 0, 0 };
    if (strlen(hashStr) == 64) {
        UInt256 hash = UInt256Reverse(uint256(hashStr)); /* display BE -> internal LE */
        /* a copy taken under the wallet lock (tx_read_snapshot_kat) */
        BRTransaction *tx = BRWalletCopyTransactionForHash(g_wallet, hash);
        if (tx) {
            DdEventWallet wallet = { g_wallet, _ddEventPaysWallet, _ddEventSpendsWallet, NULL };
            ev = dd_event_of(tx, &wallet);
            known = 1;
            BRTransactionFree(tx);
        }
    }
    (*env)->ReleaseStringUTFChars(env, txHashHex, hashStr);
    if (! known) return NULL;

    jlongArray result = (*env)->NewLongArray(env, 3);
    if (result) {
        jlong out[3] = { (jlong)ev.kind, (jlong)ev.cents, (jlong)ev.changeCents };
        (*env)->SetLongArrayRegion(env, result, 0, 3, out);
    }
    return result;
}

/* ---------- a DigiDollar send: previewDigiDollar, signApprovedDigiDollar ----------
 *
 * The fee a DigiDollar send's confirmation shows is the fee of the transfer that is signed. A transfer
 * cannot be carried across the credential prompt as unsigned bytes (the serializer leaves out a zero
 * input amount and DigiDollar inputs are zero-value, so the bytes do not parse back), so review builds
 * it, reads what it pays and frees it (previewDigiDollar), and after the prompt it is built again and
 * signed only when it is the approved send at the approved fee (signApprovedDigiDollar). No native
 * object outlives the prompt. Both decisions live in digidollar_send.h, which dd_send_preview_kat runs
 * against the live core on the host; this file only decodes, builds, calls and serializes. */

/* The taproot output key a DigiDollar address (TD... testnet / DD... mainnet) pays: 1, or 0 when it is
 * not one. Runtime network -- see isValidDigiDollarAddress (a compile-time #ifdef BITCOIN_TESTNET was
 * always true on the -DBITCOIN_TESTNET=0 mainnet build, so no mainnet DD... recipient ever decoded). */
static int _ddRecipientKey(JNIEnv *env, jstring tdAddress, uint8_t key[32])
{
    const char *td = (*env)->GetStringUTFChars(env, tdAddress, NULL);
    int decoded = td && BRDigiDollarAddressDecode(key, td, BRNetworkIsTestnet());
    if (td) (*env)->ReleaseStringUTFChars(env, tdAddress, td);
    return decoded;
}

/* `[fee, ddChangeCents, dgbChangeSats, inputCount]` of the transfer of `cents` to tdAddress the wallet
 * would build now: the fee is the transfer's inputs minus its outputs. The transfer is freed before
 * this returns; nothing is signed, kept or published. NULL when it cannot be built (not enough
 * DigiDollar, not enough DGB for the fee, an amount outside the per-output bounds, not an address). */
jlongArray JNICALL
NativeBridge_previewDigiDollar(JNIEnv *env, jobject thiz, jstring tdAddress, jlong cents)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (! g_wallet) { LOGW("previewDigiDollar: wallet not initialized"); return NULL; }
    if (! tdAddress || cents <= 0) return NULL;

    uint8_t key[32];
    if (! _ddRecipientKey(env, tdAddress, key)) { LOGW("previewDigiDollar: not a DigiDollar address"); return NULL; }

    BRTransaction *tx = BRWalletCreateDigiDollarTransfer(g_wallet, key, (uint64_t)cents);
    if (! tx) { LOGW("previewDigiDollar: the transfer cannot be built (DigiDollar, DGB for the fee, or bounds)"); return NULL; }
    DdSendPreview preview;
    int ok = dd_send_preview(g_wallet, tx, &preview);
    BRTransactionFree(tx);   /* nothing native outlives the prompt */
    if (! ok) { LOGW("previewDigiDollar: the transfer's fee cannot be told"); return NULL; }

    jlongArray result = (*env)->NewLongArray(env, 4);
    if (result) {
        jlong out[4] = { (jlong)preview.feeSats, (jlong)preview.ddChangeCents,
                         (jlong)preview.dgbChangeSats, (jlong)preview.inputCount };
        (*env)->SetLongArrayRegion(env, result, 0, 4, out);
    }
    return result;
}

/* Build the transfer of `cents` to tdAddress again, and sign it only when it is the approved send: output 0
 * pays exactly those cents to that address, everything else is the OP_RETURN or change to this wallet, and it
 * pays exactly approvedFeeSats -- checked before signing and again after. Returns the signed transfer in the
 * network's format, or NULL when nothing was signed (the wallet changed while the prompt was up, the session
 * is locked, the send gate holds it back (G1, in seed_sign_transaction), or the transfer cannot be built).
 *
 * TX-QUEUE (PR 4, design 5.5 and 5.6): it signs and nothing else -- no registration, no publish. The signed
 * bytes take the order of every send (SendOrder, Kotlin): registered behind the send gate (registerSend), the
 * wallet's set saved, recorded, and only then published through publishTransaction / publishTransactionStem,
 * which find it held. Until this split the DigiDollar send registered and published in this one call, so it
 * went on the network before the wallet's set was saved. Signed bytes parse back (BRTransactionParseSigned):
 * only the internal UNSIGNED form carries input amounts, and a DigiDollar input's zero amount is what that
 * form cannot carry. The seed is read only through seed_sign_transaction (seed_snapshot, #340). */
jbyteArray JNICALL
NativeBridge_signApprovedDigiDollar(JNIEnv *env, jobject thiz, jstring tdAddress, jlong cents, jlong approvedFeeSats)
{
    WALLET_READ_GUARD();   /* reads g_wallet: never while a create/restore frees it */
    (void)thiz;
    if (! g_wallet) { LOGW("signApprovedDigiDollar: wallet not initialized"); return NULL; }
    if (! seed_is_valid()) { LOGW("signApprovedDigiDollar: session locked (no seed)"); return NULL; }
    if (! tdAddress || cents <= 0 || approvedFeeSats <= 0) {
        LOGW("signApprovedDigiDollar: no approved amount or fee");
        return NULL;
    }

    uint8_t key[32];
    if (! _ddRecipientKey(env, tdAddress, key)) { LOGW("signApprovedDigiDollar: not a DigiDollar address"); return NULL; }

    BRTransaction *tx = BRWalletCreateDigiDollarTransfer(g_wallet, key, (uint64_t)cents);
    if (! tx) { LOGW("signApprovedDigiDollar: the transfer cannot be built"); return NULL; }

    /* Before signing: the approved payment, at exactly the approved fee. */
    DdSendVerdict verdict;
    if ((verdict = dd_send_check(g_wallet, tx, key, (uint64_t)cents, (uint64_t)approvedFeeSats)) != DD_SEND_OK) {
        LOGW("signApprovedDigiDollar: not signed -- the transfer is no longer the approved send (verdict %d)", (int)verdict);
        BRTransactionFree(tx);
        return NULL;
    }

    int signedOk = seed_sign_transaction(g_wallet, tx, 0);
    if (! signedOk || ! BRTransactionIsSigned(tx)) {
        LOGW("signApprovedDigiDollar: signing failed");
        if (signedOk) coin_reservation_release(tx->txHash);   /* the claim seed_sign_transaction took */
        BRTransactionFree(tx);
        return NULL;
    }

    /* After signing: what would be published is still exactly the approved send. */
    if ((verdict = dd_send_check(g_wallet, tx, key, (uint64_t)cents, (uint64_t)approvedFeeSats)) != DD_SEND_OK) {
        LOGE("signApprovedDigiDollar: the signed transfer is not the approved send (verdict %d); not returned", (int)verdict);
        coin_reservation_release(tx->txHash);   /* never published: its coins are free again */
        BRTransactionFree(tx);
        return NULL;
    }

    size_t signedLen = BRTransactionSerialize(tx, NULL, 0);
    uint8_t *signedBuf = signedLen ? malloc(signedLen) : NULL;
    if (! signedBuf) {
        LOGE("signApprovedDigiDollar: could not serialize the signed transfer");
        coin_reservation_release(tx->txHash);
        BRTransactionFree(tx);
        return NULL;
    }
    signedLen = BRTransactionSerialize(tx, signedBuf, signedLen);
    UInt256 signedHash = tx->txHash;
    BRTransactionFree(tx);

    jbyteArray result = signedLen ? (*env)->NewByteArray(env, (jsize)signedLen) : NULL;
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)signedLen, (jbyte *)signedBuf);
    free(signedBuf);
    if (!result) {   /* nothing signed is handed back (review 9): its coins are free again, and a retry may sign */
        LOGE("signApprovedDigiDollar: could not hand the signed transfer back");
        coin_reservation_release(signedHash);
        return NULL;
    }
    LOGD("signApprovedDigiDollar: signed");   /* no txid or fee (row 30, R7) */
    return result;
}

/* ---------- TX-QUEUE (PR 4): the send gate, for the screens and the send order ----------
 *
 * Read-only answers from the wallet's own gate (BRSendGate.h, BRWallet.h). None of them reads the seed. */

/* "state:confirmations:txid" -- state 0 OPEN, 1 WAITING, 2 HISTORY_INCOMPLETE (BRSendGateState); the txid
 * (display order) and the count only when WAITING, otherwise "-" and 0. NULL with no wallet. */
jstring JNICALL
NativeBridge_sendGateState(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    WALLET_READ_GUARD();
    if (!g_wallet) return NULL;
    BRSendGateAnswer a = BRWalletSendGate(g_wallet);
    char txidHex[65] = "-";
    if (a.state == BR_SEND_GATE_WAITING) {
        for (int i = 0; i < 32; i++) sprintf(txidHex + i * 2, "%02x", a.txHash.u8[31 - i]);
        txidHex[64] = '\0';
    }
    char out[96];
    snprintf(out, sizeof(out), "%d:%u:%s", (int)a.state,
             a.state == BR_SEND_GATE_WAITING ? (unsigned)a.confirmations : 0u, txidHex);
    return (*env)->NewStringUTF(env, out);
}

/* Turns "history complete" off on the wallet in memory: a clear of the saved transactions while a wallet
 * object is loaded (design 5.2). */
void JNICALL
NativeBridge_clearSendHistoryComplete(JNIEnv *env, jobject thiz)
{
    (void)env; (void)thiz;
    WALLET_READ_GUARD();
    if (g_wallet) BRWalletClearHistoryComplete(g_wallet);
}

jboolean JNICALL
NativeBridge_isSendHistoryComplete(JNIEnv *env, jobject thiz)
{
    (void)env; (void)thiz;
    WALLET_READ_GUARD();
    return (g_wallet && BRWalletHistoryComplete(g_wallet)) ? JNI_TRUE : JNI_FALSE;
}

/* The verified mark confirmations are counted against (BRWalletVerifiedMark); 0 with no wallet. */
jlong JNICALL
NativeBridge_getSendGateVerifiedMark(JNIEnv *env, jobject thiz)
{
    (void)env; (void)thiz;
    WALLET_READ_GUARD();
    return g_wallet ? (jlong)BRWalletVerifiedMark(g_wallet) : 0;
}

/* Seeds the mark from this wallet's own earlier sync (BRWalletSeedVerifiedMark). A value outside
 * 1..UINT32_MAX-1 is ignored. */
void JNICALL
NativeBridge_seedSendGateVerifiedMark(JNIEnv *env, jobject thiz, jlong mark)
{
    (void)env; (void)thiz;
    WALLET_READ_GUARD();
    if (!g_wallet || mark <= 0 || mark >= (jlong)UINT32_MAX) return;
    BRWalletSeedVerifiedMark(g_wallet, (uint32_t)mark);
}

/* Whether the wallet holds txid as one of its own transactions, and at what height (design 5.6, 6.7). Four
 * answers, and a reader must tell them apart (PR 343 final review; send_answers.h, Kotlin HeldTx):
 *    >= 0                  held as one of the wallet's own and VALID: its height (0 for no height yet);
 *    HELD_HEIGHT_NOT_HELD  the wallet has no record of it as one of its own (an unknown txid, or a non-wallet
 *                          record it keeps for its checks). The only answer that says "the wallet does not have
 *                          this send": the only one on which a saved record of it may be dropped, a "rolled
 *                          back" mark settled, or the user told nothing of it is left;
 *    HELD_HEIGHT_INVALID   held as one of the wallet's own, and as INVALID now (a conflict stands before it).
 *                          Still in the wallet and in whatever the wallet saves; it can still confirm if the
 *                          conflict loses, so nothing is given up on this answer and nothing publishes it;
 *    HELD_HEIGHT_UNKNOWN   it cannot be asked: no wallet loaded, or a txid that is not 64 hex characters.
 * Before that review the last three all answered -1, and every reader took -1 as "not held". */
jlong JNICALL
NativeBridge_heldTransactionHeight(JNIEnv *env, jobject thiz, jstring jtxid)
{
    (void)thiz;
    WALLET_READ_GUARD();
    if (!g_wallet || !jtxid) return HELD_HEIGHT_UNKNOWN;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return HELD_HEIGHT_UNKNOWN;
    jlong r = HELD_HEIGHT_UNKNOWN;
    if (strlen(txid) == 64 && !UInt256IsZero(_u256FromTxidHex(txid))) {   /* zero: not hex, so no txid */
        r = HELD_HEIGHT_NOT_HELD;
        /* a copy taken under the wallet lock: no wallet pointer is kept past it (tx_read_snapshot_kat) */
        BRTransaction *t = BRWalletCopyTransactionForHash(g_wallet, _u256FromTxidHex(txid));
        if (t) {
            BRSendGateTxAnswer a = BRWalletSendGateForTx(g_wallet, t);
            if (a.held && a.heldValid) r = (t->blockHeight == TX_UNCONFIRMED) ? 0 : (jlong)t->blockHeight;
            else if (a.held) r = HELD_HEIGHT_INVALID;
            BRTransactionFree(t);
        }
    }
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return r;
}

/* ---------- TX-QUEUE (PR 4, carried for PR 8 by conflict C2 option (a)): the cancel plan ----------
 * What a cancel of the wallet's unconfirmed send txid would be (BRWalletCancelPlan), for the dialog:
 * [result, inputCount, inputTotal, vsize, fee, amount, laterCount]. Read-only. NULL on a bad argument. */
jlongArray JNICALL
NativeBridge_cancelSendPlan(JNIEnv *env, jobject thiz, jstring jtxid, jboolean assetDetectionComplete)
{
    (void)thiz;
    WALLET_READ_GUARD();
    if (!g_wallet || !jtxid) return NULL;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return NULL;
    int ok = strlen(txid) == 64;
    UInt256 h = ok ? _u256FromTxidHex(txid) : UINT256_ZERO;
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    if (!ok || UInt256IsZero(h)) return NULL;
    BRCancelPlan p = BRWalletCancelPlan(g_wallet, h, assetDetectionComplete ? 1 : 0, NULL, 0);
    jlong out[7] = { (jlong)p.result, (jlong)p.inputCount, (jlong)p.inputTotal, (jlong)p.vsize,
                     (jlong)p.fee, (jlong)p.amount, (jlong)p.laterCount };
    jlongArray result = (*env)->NewLongArray(env, 7);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 7, out);
    return result;
}

/* The txids (display order) of the sends built on txid, which a cancel takes with it. NULL on a bad
 * argument or when the plan refuses; an empty array when there are none. */
jobjectArray JNICALL
NativeBridge_cancelSendLater(JNIEnv *env, jobject thiz, jstring jtxid, jboolean assetDetectionComplete)
{
    (void)thiz;
    WALLET_READ_GUARD();
    if (!g_wallet || !jtxid) return NULL;
    const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
    if (!txid) return NULL;
    int ok = strlen(txid) == 64;
    UInt256 h = ok ? _u256FromTxidHex(txid) : UINT256_ZERO;
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    if (!ok || UInt256IsZero(h)) return NULL;

    size_t cap = 16;
    UInt256 *later = NULL;
    BRCancelPlan p;
    for (;;) {
        UInt256 *grown = realloc(later, cap * sizeof(*later));
        if (!grown) { free(later); return NULL; }
        later = grown;
        p = BRWalletCancelPlan(g_wallet, h, assetDetectionComplete ? 1 : 0, later, cap);
        if (p.laterCount <= cap || cap >= 4096) break;
        cap = p.laterCount;
    }
    if (p.result != BR_CANCEL_OK || p.laterCount > cap) { free(later); return NULL; }

    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = strClass ? (*env)->NewObjectArray(env, (jsize)p.laterCount, strClass, NULL) : NULL;
    for (size_t i = 0; arr && i < p.laterCount; i++) {
        char hex[65];
        for (int b = 0; b < 32; b++) sprintf(hex + b * 2, "%02x", later[i].u8[31 - b]);
        hex[64] = '\0';
        jstring js = (*env)->NewStringUTF(env, hex);
        if (!js) { arr = NULL; break; }
        (*env)->SetObjectArrayElement(env, arr, (jsize)i, js);
        (*env)->DeleteLocalRef(env, js);
    }
    free(later);
    return arr;
}

/* ---------- TX-QUEUE (PR 7, design 6.1): what a republish of one send publishes, parents first ----------
 * The core's plan for the group of txid (BRWalletUnconfirmedAncestry, BRStrandedPlanAddGroup): its unconfirmed wallet
 * ancestors, each after its own parents, then the send. `planned`: the txids (display order) this pass has published
 * already; none of them is named again. Read-only: the caller decides for every member whether it may go out, and
 * publishes each from the wallet's own copy.
 *
 * Answer: [result, step, step, ...]. result is one of STRANDED_GROUP_* as a decimal; a step is "txid|w", w 1 on the
 * step after which the group's one wait is taken. The send is not among the steps when its chain is longer than
 * BR_STRANDED_GROUP_MAX: they are then the chain's oldest members. NULL on a bad argument, with no wallet, or when
 * memory ran out. */
_Static_assert(STRANDED_GROUP_ADDED == BRStrandedGroupAdded && STRANDED_GROUP_ALREADY_THERE == BRStrandedGroupAlreadyThere &&
               STRANDED_GROUP_DID_NOT_FIT == BRStrandedGroupDidNotFit && STRANDED_GROUP_EMPTY == BRStrandedGroupEmpty,
               "send_answers.h and BRStrandedSend.h name the group's answers differently");

#define STRANDED_PLANNED_MAX 4096   /* more than any pass publishes; a bound on what is read from Kotlin */

static UInt256 _txidArg(JNIEnv *env, jstring jtxid)   /* zero: not a txid */
{
    const char *txid = jtxid ? (*env)->GetStringUTFChars(env, jtxid, NULL) : NULL;
    UInt256 h = UINT256_ZERO;

    if (!txid) return h;
    if (strlen(txid) == 64) h = _u256FromTxidHex(txid);
    (*env)->ReleaseStringUTFChars(env, jtxid, txid);
    return h;
}

jobjectArray JNICALL
NativeBridge_strandedSendGroup(JNIEnv *env, jobject thiz, jstring jtxid, jobjectArray planned)
{
    (void)thiz;
    WALLET_READ_GUARD();
    UInt256 h = _txidArg(env, jtxid), chain[BR_STRANDED_GROUP_MAX];
    jsize before = planned ? (*env)->GetArrayLength(env, planned) : -1;
    if (!g_wallet || UInt256IsZero(h) || before < 0 || before > STRANDED_PLANNED_MAX) return NULL;

    size_t cap = (size_t)before + BR_STRANDED_GROUP_MAX, planCount = 0;
    BRStrandedPublishStep *plan = calloc(cap, sizeof(*plan));
    if (!plan) return NULL;
    for (jsize i = 0; i < before; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, planned, i);
        plan[planCount].txHash = _txidArg(env, js);
        if (js) (*env)->DeleteLocalRef(env, js);
        if (UInt256IsZero(plan[planCount].txHash)) { free(plan); return NULL; }
        planCount++;
    }

    size_t chainCount = BRWalletUnconfirmedAncestry(g_wallet, h, chain, BR_STRANDED_GROUP_MAX, NULL);
    int unlisted = 0;
    if (chainCount == 0) {   /* the walk ran out of its bounds, or there is no such send: BRWallet.h tells them apart so */
        BRTransaction *t = BRWalletCopyTransactionForHash(g_wallet, h);
        unlisted = t && t->blockHeight == TX_UNCONFIRMED && BRWalletSendGateForTx(g_wallet, t).heldValid;
        if (t) BRTransactionFree(t);
    }

    size_t first = planCount;
    /* Parents nobody could list cannot be checked or sent first, so nothing goes out: not the send alone, which the
     * core's header allows a platform to do. */
    int r = unlisted ? STRANDED_GROUP_UNLISTED : (int)BRStrandedPlanAddGroup(plan, &planCount, cap, chain, chainCount);

    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = strClass ? (*env)->NewObjectArray(env, (jsize)(1 + planCount - first), strClass, NULL) : NULL;
    for (size_t i = first; arr && i <= planCount; i++) {   /* i == first: the result; then step i - 1 */
        char line[80];
        if (i == first) snprintf(line, sizeof(line), "%d", r);
        else {
            for (int b = 0; b < 32; b++) sprintf(line + b * 2, "%02x", plan[i - 1].txHash.u8[31 - b]);
            snprintf(line + 64, sizeof(line) - 64, "|%d", plan[i - 1].waitAfter ? 1 : 0);
        }
        jstring js = (*env)->NewStringUTF(env, line);
        if (!js) { arr = NULL; break; }
        (*env)->SetObjectArrayElement(env, arr, (jsize)(i - first), js);
        (*env)->DeleteLocalRef(env, js);
    }
    free(plan);
    return arr;
}

/* ---------- TX-QUEUE PR 7 (design 6.2): the user's "Check again" ----------
 * A height a server gave a send of the wallet, handed to the core once more (BRPeerManagerApplyServerHeight), with the
 * core's answer: SERVER_HEIGHT_* of send_answers.h. The core never takes the height; at most it asks peers for that
 * block. Unlike confirmTransaction, which answers only "promoted", the screen can then say what happened. */
_Static_assert(SERVER_HEIGHT_REFUSED == BR_SERVER_HEIGHT_REFUSED && SERVER_HEIGHT_RECHECKING == BR_SERVER_HEIGHT_RECHECKING &&
               SERVER_HEIGHT_TAKEN == BR_SERVER_HEIGHT_TAKEN && SERVER_HEIGHT_UNPROVABLE == BR_SERVER_HEIGHT_UNPROVABLE,
               "send_answers.h and BRPeerManager.h name the server-height answers differently");

jint JNICALL
NativeBridge_recheckServerHeight(JNIEnv *env, jobject thiz, jstring jtxid, jlong blockHeight)
{
    (void)thiz;
    PEER_GUARD();   /* reads g_wallet and g_peerManager, which a restore or startSync can free */
    UInt256 h = _txidArg(env, jtxid);
    if (!g_wallet || !g_peerManager || UInt256IsZero(h)) return SERVER_HEIGHT_NOT_ASKED;
    return (jint)_applyServerHeight(h, blockHeight, 0, "recheckServerHeight");
}
