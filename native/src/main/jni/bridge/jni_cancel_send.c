/*
 * jni_cancel_send.c -- TX-QUEUE "Cancel this send", the bridge's one cancelling native (design 6.4).
 *
 * In its own file, beside jni_transaction.c rather than in it: host KATs link jni_transaction.c alone
 * with stubs for each bridge symbol it calls, and the cancel's (the coin reservation's claim and clock,
 * and seed_cancel_send) are needed by nothing else there. cancel_send_kat holds its shape.
 */

#include "jni_bridge.h"
#include "coin_reservation.h"

/* ---------- TX-QUEUE (PR 4, carried for PR 8 by conflict C2 option (a)): Cancel this send ----------
 *
 * The one native that cancels (design 6.4): BRPeerManagerCancelSend, with PEER_GUARD held for the whole
 * call (no other bridge thread registers or removes a wallet transaction meanwhile: the core's platform
 * part), the bridge's coin reservation table and clock, and the seed read through seed_cancel_send
 * (jni_wallet.c: seed_snapshot into a local copy, zeroed before every return; PR #340). It is the one signing entry outside the spend
 * guard and the send gate (owner decision D6); it starts no new send, it replaces the one in flight.
 *
 * approvedFee, approvedAmount and approvedLater are what the dialog showed (cancelSendPlan,
 * cancelSendLater): any difference is refused (BR_CANCEL_NOT_APPROVED). resultOut[0] receives the
 * BRCancelSendResult. On BR_CANCEL_OK the signed cancel's bytes are returned (to be saved, then published
 * with publishTransaction: the wallet already holds it, so the publish sends the bytes and copies nothing)
 * and removedOut[0], when given, receives the txids that left the wallet, comma-separated, the later sends
 * first. Any other answer returns NULL and changes nothing.
 *
 * BR_CANCEL_OK WITH NULL BYTES MEANS "REPLACED" (PR 343 final review). One path answers BR_CANCEL_OK in
 * resultOut[0] and still returns NULL: the core replaced the send by its cancel, and the cancel's bytes could
 * not be handed back (no memory for the serialisation or for the Java array). The send is then GONE from the
 * wallet and its cancel is in it; removedOut[0] is filled as usual. A caller must read resultOut[0] before the
 * return value and treat OK as "replaced" whatever was returned: never as "nothing changed", and never by
 * asking for the cancel again (the send it names no longer exists). It has no bytes to save or publish itself;
 * the stranded-send sweep publishes the cancel from the wallet's own copy. No Kotlin caller exists until PR 8,
 * which must carry a test of this case.
 *
 * Refused with BR_CANCEL_NO_MANAGER when no peer manager is paired with this wallet: none at all, or a
 * wallet swapped in since the manager was built (g_walletSwapped), whose manager stands for another wallet. */
static int _cancelHexToU256(const char *hex, UInt256 *out)
{
    if (!hex || strlen(hex) != 64) return 0;
    UInt256 h = UINT256_ZERO;
    for (int i = 0; i < 32; i++) {
        unsigned byte = 0;
        if (sscanf(hex + i * 2, "%2x", &byte) != 1) return 0;
        h.u8[31 - i] = (uint8_t)byte;   /* display -> internal */
    }
    if (UInt256IsZero(h)) return 0;
    *out = h;
    return 1;
}

/* An exception the VM raised in a JNI call (an allocation that failed) is cleared here: no further JNI call may be
 * made with one pending, and the answer the caller reads (resultOut) must still be written. 1 when one was pending. */
static int _jniFailed(JNIEnv *env)
{
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

jbyteArray JNICALL
NativeBridge_cancelSend(JNIEnv *env, jobject thiz, jstring jtxid, jlong approvedFee, jlong approvedAmount,
                        jobjectArray approvedLater, jboolean assetDetectionComplete, jintArray resultOut,
                        jobjectArray removedOut)
{
    (void)thiz;
    PEER_GUARD();
    jint result = BR_CANCEL_ARGUMENTS;
    jbyteArray out = NULL;
    UInt256 txHash = UINT256_ZERO, *later = NULL, *removed = NULL;
    size_t laterCount = 0, removedCount = 0;
    BRTransaction *cancel = NULL;

    if (!resultOut || (*env)->GetArrayLength(env, resultOut) < 1) return NULL;
    if (!jtxid || approvedFee < 0 || approvedAmount <= 0) goto done;
    {
        const char *txid = (*env)->GetStringUTFChars(env, jtxid, NULL);
        if (!txid) goto done;
        int ok = _cancelHexToU256(txid, &txHash);
        (*env)->ReleaseStringUTFChars(env, jtxid, txid);
        if (!ok) goto done;
    }
    if (approvedLater) {
        jsize n = (*env)->GetArrayLength(env, approvedLater);
        if (n > 0) {
            later = calloc((size_t)n, sizeof(*later));
            if (!later) { result = BR_CANCEL_NO_MEMORY; goto done; }
        }
        for (jsize i = 0; i < n; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, approvedLater, i);
            const char *hex = js ? (*env)->GetStringUTFChars(env, js, NULL) : NULL;
            int ok = hex && _cancelHexToU256(hex, &later[laterCount]);
            if (hex) (*env)->ReleaseStringUTFChars(env, js, hex);
            if (js) (*env)->DeleteLocalRef(env, js);
            if (!ok) goto done;
            laterCount++;
        }
    }
    if (!g_wallet || !g_peerManager || g_walletSwapped) { result = BR_CANCEL_NO_MANAGER; goto done; }

    BRCancelSendPlatform platform = {
        .claim = coin_reservation_claim,
        .release = coin_reservation_release,
        .now = coin_reservation_now(),
        .assetDetectionComplete = assetDetectionComplete ? 1 : 0,
        .info = NULL,
        .cancelAdded = NULL,
    };
    result = seed_cancel_send(BRPeerManagerCancelSend, g_peerManager, txHash, (uint64_t)approvedFee,
                              (uint64_t)approvedAmount, later, laterCount, &platform, &cancel, &removed, &removedCount);
    if (result != BR_CANCEL_OK) goto done;
    /* From here the answer stays BR_CANCEL_OK whatever follows: the send is replaced. A cancel that cannot be handed
     * back is "replaced" with no bytes (above), never another answer: the caller would read that as "nothing changed". */

    if (cancel) {
        size_t len = BRTransactionSerialize(cancel, NULL, 0);
        uint8_t *buf = len ? malloc(len) : NULL;
        if (buf) len = BRTransactionSerialize(cancel, buf, len);
        if (buf && len) {
            out = (*env)->NewByteArray(env, (jsize)len); if (_jniFailed(env)) out = NULL;
            if (out) { (*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (jbyte *)buf); if (_jniFailed(env)) out = NULL; }
        }
        free(buf);
        if (!out) LOGE("cancelSend: the cancel replaced the send but could not be handed back; the sweep republishes it");
    }
    if (removedOut && removedCount > 0 && (*env)->GetArrayLength(env, removedOut) >= 1) {
        char *joined = malloc(removedCount * 65 + 1);
        if (joined) {
            size_t at = 0;
            for (size_t i = 0; i < removedCount; i++) {
                if (i) joined[at++] = ',';
                for (int b = 0; b < 32; b++) sprintf(joined + at + b * 2, "%02x", removed[i].u8[31 - b]);
                at += 64;
            }
            joined[at] = '\0';
            jstring js = (*env)->NewStringUTF(env, joined); if (_jniFailed(env)) js = NULL;
            if (js) { (*env)->SetObjectArrayElement(env, removedOut, 0, js); _jniFailed(env); (*env)->DeleteLocalRef(env, js); }
            free(joined);
        }
    }
    LOGI("cancelSend: the send was replaced by its cancel (%zu transaction(s) left the wallet)", removedCount);

done:
    if (cancel) BRTransactionFree(cancel);
    free(removed);
    free(later);
    _jniFailed(env);   /* a failed read of the arguments left one pending: the answer is still written */
    (*env)->SetIntArrayRegion(env, resultOut, 0, 1, &result);
    return out;
}
