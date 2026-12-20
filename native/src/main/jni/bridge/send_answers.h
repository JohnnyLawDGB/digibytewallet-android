#ifndef SEND_ANSWERS_H
#define SEND_ANSWERS_H

/*
 * TX-QUEUE (PR 4): the numbers the bridge's send natives answer Kotlin with. One definition, here. Each has a
 * Kotlin twin, and a unit test that runs in CI reads this file and the Kotlin constants and fails when they
 * differ (core/src/test/.../send/BridgeAnswerParityTest.kt); the host KAT send_order_bridge_kat drives the real
 * natives and names the answers by these macros. Keep one `#define NAME value` per line: the test parses them.
 *
 * NativeBridge_registerSend (Kotlin: SendOrder.HELD, GATE_REFUSED, NOT_OWN, HELD_ALREADY, NOT_DONE):
 */
#define REGISTER_SEND_TAKEN 0          /* the wallet took the send in THIS call: this order may take it back */
#define REGISTER_SEND_GATE_REFUSED 1   /* the send gate refused it: not held, nothing published */
#define REGISTER_SEND_NOT_OWN 2        /* it spends no coin of this wallet and is not the wallet's own */
#define REGISTER_SEND_HELD_ALREADY 3   /* the wallet held it as its own BEFORE this call: never taken back by it */
#define REGISTER_SEND_NOT_DONE (-1)    /* nothing was done, or a send of the wallet's coin it did not take */

/*
 * NativeBridge_heldTransactionHeight, below zero (Kotlin: HeldTx.NOT_HELD, INVALID, UNKNOWN). At or above
 * zero the answer is the height of a send the wallet holds as its own and valid (0: no height yet).
 */
#define HELD_HEIGHT_NOT_HELD (-1)      /* the wallet holds no record of the txid as one of its own transactions */
#define HELD_HEIGHT_INVALID (-2)       /* it holds it as its own, and as invalid now (it may still confirm) */
#define HELD_HEIGHT_UNKNOWN (-3)       /* it cannot be asked: no wallet loaded, or a txid that is not one */

/*
 * What a stem entry point (publishTransactionStem) writes to stemmedOut[0] when it returns NULL because the
 * send gate refused the send (design 5.2). Any other NULL leaves it as the caller set it (0). Kotlin
 * (StemResult.GATE_REFUSED_FLAG) reads it as "refused", never as "no stem peer": a refused stem is not flooded.
 */
#define STEM_GATE_REFUSED (-1)

/*
 * NativeBridge_strandedSendGroup, its first element (Kotlin: StrandedGroup.ADDED, ALREADY_THERE, DID_NOT_FIT,
 * EMPTY): the core's BRStrandedGroupResult. The bridge does not compile when one of them moves in the core.
 * UNLISTED is not the core's.
 */
#define STRANDED_GROUP_ADDED 0          /* at least one transaction to publish now; the rest of the answer names them */
#define STRANDED_GROUP_ALREADY_THERE 1  /* every transaction of it went out earlier in this pass */
#define STRANDED_GROUP_DID_NOT_FIT 2    /* no room in the plan: nothing to publish, and not an attempt */
#define STRANDED_GROUP_EMPTY 3          /* the wallet holds no such send as valid and unconfirmed */
#define STRANDED_GROUP_UNLISTED 4       /* the bridge's own: it holds it, and the core's walk could not list its parents */

#endif /* SEND_ANSWERS_H */
