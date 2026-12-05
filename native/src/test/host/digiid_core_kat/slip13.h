/*
 * slip13.h — SLIP-0013 / BitID per-site identity index derivation.
 *
 * FROZEN COPY, test only. Until COINOMI-DIGIID-APP task A3 this file and slip13.c were the Android
 * bridge's own per-site derivation (native/src/main/jni/bridge/). A3 moved the bridge onto the core's
 * BRDigiId.h and removed them from the app; they are kept here, byte for byte as the bridge of 4.1.5
 * compiled them, because digiid_core_kat_main.c's line-for-line model of that bridge links them.
 * Nothing shipped compiles them. Do not edit: a change here is no longer a change to any app.
 *
 * Scheme (SLIP-0013, the derivation BitID's BIP draft specifies and the
 * Digi-ID ecosystem inherits): for a site's canonical callback URI and an
 * account index i,
 *
 *     h        = SHA256( LE32(i) || uri )
 *     A,B,C,D  = first 16 bytes of h read as four little-endian uint32
 *     path     = m/13'/A'/B'/C'/D'      (every step hardened)
 *
 * This header yields A..D WITHOUT the hardened bit; the caller ORs
 * BIP32_HARD when walking the path.
 */
#ifndef SLIP13_H
#define SLIP13_H

#include <stdint.h>
#include <stddef.h>

/* Fills out[0..3] with the SLIP-0013 child indexes (hardened bit not set).
 * Returns 1 on success, 0 on failure (NULL args or allocation failure);
 * on failure out[] is zeroed. */
int slip13_indexes(uint32_t out[4], const char *uri, size_t uriLen, uint32_t index);

#endif /* SLIP13_H */
