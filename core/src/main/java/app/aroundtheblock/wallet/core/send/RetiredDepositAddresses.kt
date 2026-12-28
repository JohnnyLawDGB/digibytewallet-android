package app.aroundtheblock.wallet.core.send

/**
 * The deposit addresses DigiScope used before its server was replaced in December 2026. Its old keys are
 * retired as compromised, so a payment to one of these may never reach DigiScope. A send to one of them is
 * not refused: the confirmation shows a warning, and Send stays disabled until the user confirms it
 * (`RetiredAddressConfirm` in the app). The list came from DigiScope; it holds only its own published
 * addresses, no member's.
 */
object RetiredDepositAddresses {

    val ALL: List<String> = listOf(
        "dgb1p35we2r4zyey9dqg4ehsjw8e7n00nspdfwf74dss8vfxeguyarq5qa7j8jk",
        "dgb1q5k2nr30p73trrmy9u4zj5m6q66hxndqua2xfs4",
        "D9DsDAyiLhkqgoXGk4dZrDbLVzrc8BrEQQ",
        "dgb1qwfm6pn9vx3wmshrgmhsl03fvxyt67ldr6p85fp",
        "dgb1qvkpf4f6cwj4mq75k38vj7zy6dmt52aamxlkunc",
        "DFc3pKuGLtzVeamr8nQt4wuwTATvH7a3bV",
        "dgb1qf83h6gjxz67025tfysh6w50e5lwum454dxgcgn",
        "dgb1qqdm3p3v7s4lj8np0clrdn8pf5cgaftclsptqse",
        "dgb1qvn9cn3vfky0zsdvnex294ks4vncfhyq0l6rfqg", // the main deposit address
        "dgb1qwpkdcx228w6l0dqsmeyl0mn7j0xh34q785hc63",
        "dgb1quy5ccnmh7q5ku0n26hn60r9ujj964adjl3xtlt",
        "dgb1qvgzn0ru2x40j36kd647h6rlmh5gtjrt84ffteg",
        "DD2cEw7wghU8DfBEWPv5WKYqnakEqFJ3EinvLYyJwcmPiz8xcVBh",
        "dgb1quay8akx27j8tc46hl0xxpzjc37s8gypuvx9jja",
        "dgb1qs0ujr2muckmhxmq2s53c6g5pnumth48cwyqmgg",
        "dgb1qm9yg0lnlxzc5s8eefssm7gvz3m9u75c3h0wll9",
        "dgb1qhlspg2ucpvh8540q9nmyanv7027lq2yd506qmu",
        "dgb1qy8y07vmj5xj0v2ehan7d28uj0g2c286h6sy5t7",
    )

    /**
     * The other spelling of the two listed Taproot keys: a DigiDollar address and a `dgb1p` address name the same key
     * (a 2-byte version 0x5285 and the 32-byte key, or bech32m with witness version 1). Derived from [ALL], not from
     * DigiScope's list; `RetiredDepositAddressesTest` derives them again.
     */
    val ALIASES: List<String> = listOf(
        "dgb1pks47zn3446hu65pulgnqud9kr2tgghm30xygd8zsfcs7quv2qnmqrq09d0", // = DD2cEw7w…VBh
        "DD2K3JczqGxKLiDT1aigMREvQUVRtYLPtkhaSRBFSM86tc4T1EKL",             // = dgb1p35we2…j8jk
    )

    // A bech32 address has one spelling in either case; a base58 one is case-sensitive, so it is matched as written.
    private val bech32 = (ALL + ALIASES).filter { it.startsWith("dgb1") }.toSet()
    private val base58 = (ALL + ALIASES).filterNot { it.startsWith("dgb1") }.toSet()

    /** Whether [address] is one of [ALL] or [ALIASES]. Surrounding whitespace is ignored. */
    fun isRetired(address: String): Boolean {
        val a = address.trim()
        if (a.isEmpty()) return false
        return a in base58 || a.lowercase() in bech32
    }
}
