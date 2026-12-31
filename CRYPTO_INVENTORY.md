# Cryptographic Inventory

## Signing
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| secp256k1 ECDSA | libsecp256k1 (bitcoin-core) | Transaction signing; Digi-ID (compact recoverable signatures) |
| RFC 6979 | libsecp256k1 | Deterministic nonce generation (ECDSA) |
| BIP340 Schnorr | libsecp256k1 (`schnorrsig`) | Taproot key-path signing (BIP341), DigiDollar |

## Key Derivation
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| BIP39 PBKDF2-HMAC-SHA512 | digibytewallet-core | Mnemonic → seed (2048 rounds) |
| BIP32 HMAC-SHA512 | digibytewallet-core | HD key derivation. Two master-key strings: `"Bitcoin seed"` (standard) and `"DigiByte seed"` (the legacy `m/0'` tree; see `docs/derivation/`) |
| BIP84 and BIP86 paths, legacy `m/0'` | digibytewallet-core | The wallet's own addresses (coin type 20) |
| BIP44 and BIP49 paths | digibytewallet-core | Older address trees of a restored wallet, when turned on, and Recover funds |
| SLIP-0013 | digibytewallet-core | Per-site Digi-ID keys |

## Encryption
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| AES-256-GCM | Android Keystore (TEE where the device has one) | Seed encryption at rest; wrapping the database password; the PIN store file |
| AES-256-GCM / AES-256-SIV | androidx.security-crypto (`EncryptedSharedPreferences`) | The Hub session token |
| SQLCipher (AES-256-CBC) | net.zetetic:sqlcipher-android | Database encryption |

## Hashing
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| Argon2id | org.signal:argon2 | PIN hashing (t=3, m=64MB, p=4) |
| PBKDF2-HMAC-SHA256 | javax.crypto | PIN hashing fallback (600k iterations) |
| SHA-256 | java.security | IPFS CID verification |

## Block Header Validation
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| SHA256d | digibytewallet-core | Block header hash (algo slot 1) |
| Scrypt | digibytewallet-core | Block header hash (algo slot 2) |
| Groestl | digibytewallet-core | Block header hash (algo slot 3) |
| Skein | digibytewallet-core | Block header hash (algo slot 4) |
| Qubit | digibytewallet-core | Block header hash (pre-fork algo 5) |
| OdoCrypt | digibytewallet-core | Block header hash (post-fork algo 5) |

## Encoding
| Algorithm | Library | Purpose |
|-----------|---------|---------|
| Base58Check | digibytewallet-core | Legacy (`D…`), P2SH (`S…`) and DigiDollar (`DD…`) address encoding |
| Bech32 | digibytewallet-core | SegWit v0 address encoding (`dgb1q…`) |
| Bech32m | digibytewallet-core | Taproot address encoding (`dgb1p…`) |
