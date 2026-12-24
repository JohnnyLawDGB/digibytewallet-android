package app.aroundtheblock.wallet.core.digiid

/**
 * The numbers the choice-driven Digi-ID natives take and give (`NativeBridge.digiIdSign`,
 * `digiIdAddress`, `digiIdIdentityKind`; COINOMI-DIGIID-APP task A2). They are the core's own
 * enums in `BRDigiId.h`, held equal to it by `IdentityWireValuesTest`. They exist at the bridge call
 * only: the seed record stores the properties by name, never by these numbers. 0 is no value in
 * every one of them, and the core refuses it.
 */
object DigiIdWire {
    /** `BR_DIGIID_ROOT_DIGIBYTE`: per-site keys under "DigiByte seed" (every HoldFast wallet so far). */
    const val ROOT_DIGIBYTE = 1

    /** `BR_DIGIID_ROOT_STANDARD`: per-site keys under "Bitcoin seed" (BIP32's own; Coinomi's). */
    const val ROOT_STANDARD = 2

    /** `BR_DIGIID_SCOPE_SHARED`: DigiScope is signed with the shared `m/0'/0/0` identity. */
    const val SCOPE_SHARED = 1

    /** `BR_DIGIID_SCOPE_SITE`: DigiScope is signed with the per-site identity of its login callback. */
    const val SCOPE_SITE = 2

    /** `BR_DIGIID_IDENTITY_NONE`: `digiIdIdentityKind` chose nothing (a refused request). */
    const val KIND_REFUSED = 0

    /** `BR_DIGIID_IDENTITY_SHARED`: the shared identity signs. */
    const val KIND_SHARED = 1

    /** `BR_DIGIID_IDENTITY_SITE`: a per-site identity signs. */
    const val KIND_SITE = 2
}
