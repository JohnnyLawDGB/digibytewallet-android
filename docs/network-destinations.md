# Network destinations

Every place the Android app connects to, and what happens when each one is unreachable. Track 4 of
the iOS port plan's §19.2 ("no trusted server, as a test"): only P2P to DigiByte nodes may be
required. Everything else must degrade gracefully when it cannot be reached. The iOS repo keeps the
same list for its app in its own `docs/network-destinations.md`. The divergence table at the end is
shared with it.

**The gate.** `app/src/test/java/app/aroundtheblock/wallet/network/NetworkDestinationsGateTest.kt`
(an app unit test, so CI's Unit Tests step runs it) reads the two tables between the `gate:` markers
below and checks them against the code. It fails when:

- a host name, URL host or IPv4 address appears in shipped code, a string resource (any locale),
  any other XML resource, a text file in `res/raw` or `assets`, or a manifest, and is not in the
  destinations table (a new destination), or a listed host is no longer found. **Stale entries
  are checked per host, not per row:** `api.digiscope.me` stands in five rows, and removing one of
  its uses (say the reconcile client) leaves that row stale with no failure. Remove such a row by
  hand;
- the destinations rows that name `BRMainNetDNSSeeds` and `BRTestNetDNSSeeds` differ from the core's
  arrays (an exact compare, so a seed under any top-level domain is caught), or the JNI bridge's
  hardcoded mainnet peers stop matching the core's canon (`BRPeerCanon.h`);
- a file starts using a network API and is not in the call-site table, or a listed file no longer
  does. The APIs: an OkHttp call or WebSocket, `Dns.SYSTEM`, a socket (`Socket`, `ServerSocket`,
  `createSocket`, `DatagramSocket`), a raw `java.nio` channel (`SocketChannel.open`,
  `ServerSocketChannel.open`, `DatagramChannel.open`, `AsynchronousSocketChannel.open`,
  `AsynchronousServerSocketChannel.open`, `AsynchronousDatagramChannel`, and the `SelectorProvider`
  forms `openSocketChannel`, `openDatagramChannel`, `openServerSocketChannel`),
  `URL`/`openConnection`/`openStream`, `HttpURLConnection` and
  `HttpsURLConnection`, a name lookup, a WebView `loadUrl`/`postUrl`, a Coil load (`AsyncImage`,
  `SubcomposeAsyncImage`, `rememberAsyncImagePainter`, `ImageLoader`, `imageLoader`), the Tor
  runtime, and in C `connect`, `socket`, `getaddrinfo`, `gethostbyname`;
- cleartext traffic is permitted in a manifest or `res/xml`;
- a module's source set holds a directory, or `res/`/`assets/` holds a file type, the gate does not
  know how to scan.

**What counts as a host.** A URL's host, under any top-level domain. A name with a common
top-level domain anywhere in a literal ("see api.x.me"). A literal that is a name under any
alphabetic top-level domain, with an optional `:port`, unless its last label is a file extension
(`peers.json`) or the whole name reads as a reverse-DNS identifier (`app.aroundtheblock.wallet`):
a package root first (`app`, `com`, `io`, `androidx`…), every label a package segment (no hyphen, no
leading digit), and a last label that is not a two-letter country code. So `app.mywallet.nl` and
`com.seed-node.wallet` are hosts. An
IPv4 address anywhere in a literal, port or not (`"1.2.3.4:12024"`). Comments are not scanned.
String templates (`$x`, `${x}`) are blanked first, so `"$txid.to"` is not read as a host. Reserved
example names (`example.com`), `localhost`, loopback and private (RFC 1918, link-local) addresses
are ignored: those can only be the user's own node.

**What is scanned.** The roots are derived, never listed. The gate reads every module that
`settings.gradle.kts` includes, and every source set under `<module>/src/` except Gradle's test
source sets (`test`, `androidTest`, `testFixtures` and their variants such as `testDebug`; a shipped
set named, say, `testnet` is scanned). In each source set it scans `java/` and `kotlin/` (Kotlin and
Java), `jni/` (the JNI bridge and the core submodule's top-level C, test files excluded),
`res/values*/*.xml` in every locale (`<string>`/`<item>` bodies), every other XML file under `res/`
(`xml/`, layouts, drawables…) and `AndroidManifest.xml` (every attribute value and text node, so a
new `<domain-config>` counts), and the text files under `res/` (`raw/`) and `assets/` (JSON string
values with their escapes decoded, or each line of any other text file). A string body, a JSON
string, a text line, an XML attribute value or text node is each a whole literal for the rule
above, so `<string>seed.node.nl</string>` counts. Hidden (`.*`) and backup (`*~`) files and
directories are skipped, as AAPT does not package them. Images, fonts and audio are binary data
and not read (a font's metadata names its foundry's site, not a destination). Any other directory
or file type fails the gate until it is taught about it.

**Adding a destination:** add a row with the host in backticks in the first column, say whether it
is required, and say what the user sees when it is unreachable. A destination that is required for
a core flow (open the wallet, sync status, receive address, balance, a DGB send) is not acceptable
unless it is a DigiByte P2P node.

## Destinations

"Required" means a core flow stops without it. **No row other than P2P is required.**

<!-- gate:destinations:begin -->
| Destination | Code | Purpose | Required | When unreachable |
|---|---|---|---|---|
| `129.212.182.152` `66.64.43.14` `172.104.191.6` `103.230.156.247` `216.250.127.199` `112.213.39.221` `95.111.238.51` `84.30.137.73` `162.141.142.246` `216.36.5.43` (port 12024) | `native/.../bridge/jni_peer.c` `MAINNET_PRIORITY_PEER_IPS`; the same list in core `BRPeerCanon.h` | The canon: hardcoded compact-filter P2P peers, dialled first | P2P: at least one P2P peer is required, not any particular one | The seeder's list, then the DNS seeds, supply other peers |
| `164.68.98.125` (and `95.111.238.51`, `129.212.182.152`, port 12033) | `jni_peer.c` `TESTNET_PRIORITY_PEER_IPS`, `SyncService.injectTestnetPeers`; core `BRPeerCanon.h` | Testnet26 canon (testnet builds only) | P2P | Testnet DNS seeds |
| `digiscope.me` `seed.diginode.tools` `seed.digibyte.link` `seed.quakeguy.com` `seed.aroundtheblock.app` `seed.digibyte.io` | core `BRChainParams.h` `BRMainNetDNSSeeds` (`BRPeerManager.c` resolves them) | DNS seeds: name lookups that return P2P node addresses | No | Used only while the pool is short of peers; the canon and the cached seeder list still work. `digiscope.me` is also a web page (rows below) |
| `testnetseed.digibyte.io` `testnetseed.digibyte.link` `testnetseed.digibyte.services` | core `BRChainParams.h` `BRTestNetDNSSeeds` | Testnet DNS seeds | No | As above |
| `api.digiscope.me` | `SyncService` / `SyncWorker` `SEEDER_URL` through `SeederClient`; `core/network/DigiScopePins.kt`; core `BRDigiScopePins.h` | **Seeder:** `/api/peers?capability=filter` (and `=dandelion` when Dandelion is on), hourly, certificate-pinned | No | The cached list is used; with no cache, the canon and the DNS seeds. The fetch runs in the background and the sync start never waits for it (gap G1, closed) |
| `api.digiscope.me` | `DigiScopeAssetClient`, `MultiEndpointAssetClient` | DigiAsset indexer. Sent: an asset ID (metadata), a transaction ID (raw transaction), a transaction ID and output number (the stack on an output). Runs by itself for the wallet's asset transactions. The client also has an address-history request; nothing calls it | No (assets only) | Metadata reads "offline". An asset **send** refuses (`Outcome.Unverified`) and a received asset stays unchecked (not credited) until the indexer answers. Fails closed; DGB is not affected. **Gap G2** |
| `assets.digistamp.co` | `DigistampAssetClient`, `DigistampUris`, `DigistampPins`, `network_security_config.xml` | The other asset indexer, asked first for metadata and raw transactions (sent: an asset ID or a transaction ID); the DigiStamp section (WebView, **not through Tor**) | No | The DigiScope indexer answers alone; the DigiStamp page does not load |
| `id.digistamp.co` | `DigistampUris.SIGN_IN_HOST`, `DigistampIdPins`, `network_security_config.xml`; `DigiIdManager` posts the approved answer | DigiStamp's Digi-ID sign-in host: its sign-in pages load in the DigiStamp section (WebView) when the user taps "Sign in" there, and the wallet posts the signed Digi-ID answer to it after the user approves. Certificate-pinned in both. Never contacted unless the user opens sign-in | No | Sign-in to the Market does not complete; browsing it signed out still works |
| `api.digiscope.me` | `core/ipfs/IpfsClient.kt` `DEFAULT_GATEWAYS[0]` | IPFS pin proxy for asset images and metadata | No | The next gateway |
| `api.digiscope.me` | `core/media/AssetMediaFetcher.kt` (4.1.7), from the asset detail screen | The video or song of a DigiAsset, after the user taps Play: one size request and one download, at most 32 MiB, certificate-pinned, no redirect followed. Sent: the file's CID. No other gateway is asked | No | The file is not played |
| `trustless-gateway.link` `dweb.link` `ipfs.io` | `IpfsClient.DEFAULT_GATEWAYS` | Public IPFS gateways (content checked against the CID) | No | The next gateway; after the last, a placeholder image |
| `api.digiscope.me` | `DigiScopeClient`, `HubWebSocket` (`wss://…/api/hub/ws`) | Community Hub: Digi-ID login, profile, chat, DigiRunner scores | No (Hub only) | The Hub tab shows its error state; the socket retries with backoff. Nothing in the wallet waits on it |
| `api.digiscope.me` | `core/reconcile/DgbNodeClient.kt` (endpoint can be changed in Settings) | Four uses. (1) "Scan for missing funds", "Recover funds" and the restore's optional check: ask what a list of addresses holds. Started by the user, who is told the addresses go to the server. (2) The optional quick start when a further wallet is added from its phrase: the same, for the wallet's own addresses; the user picks DigiScope or their own server. (3) By itself, without a tap: the confirmation of the wallet's own unconfirmed transactions, asked by transaction ID at most every 5 minutes and once after an update. No address is sent by (3). (4) Clearing a stuck send, on a tap: the send's transaction ID and the coins it spends | No | (1), (2): the screen reports the failure. (3): the transaction stays unconfirmed until a peer's block shows it. (4): a send that needs the server's answer is kept; one the wallet itself knows is dead is still cleared |
| `api.coingecko.com` `api.binance.com` | `core/PriceProvider.kt` | DGB price in 22 currencies (CoinGecko first, Binance for USD). Home screen every 5 minutes; the Send form at most once a minute. Never with Settings → Display → Show prices off ("Off: no price requests, no prices shown"; default on, "DGB prices, from CoinGecko or Binance"; off also drops the cached price) | No | The last price cached in Room, labelled cached, while it is under an hour old; then "unavailable": the fiat line is a dash, and the price card and the Send form's dollar field say "Price unavailable". A price held on screen goes the same way at the hour. The Send form's fiat line stays empty while a lookup runs; a DGB amount is never blocked |
| `api.github.com` | `core/UpdateChecker.kt` (sideload flavor only, `SelfUpdatePrompt`) | Update check: the sideload repository's latest release | No | No prompt. The Play flavor makes no update request |
| `github.com` | `UpdateChecker.isReleaseUrl`; `AboutScreen`; `NetworkInfoScreen` own-node guide | Release download link; About links (source, licence, issues); the own-node guide | No | Links open in the browser; the app does not fetch them |
| `chainz.cryptoid.info` | `ui/wallet/TransactionDetailScreen.kt` | "View on Explorer" | No | Opens in the browser on a tap only |
| `www.aroundtheblock.us` `aroundtheblock.us` `digibyte.org` | `ui/settings/AboutScreen.kt` | About links | No | Browser, on a tap |
| `digiscope.me` | `AboutScreen`, `BugReportLink` (`/report`), `AssetListScreen` (`/assets/create`), Hub `ProfileView` (privacy policy) | Web pages | No | Browser, on a tap |
| `redirect.digibyteprojects.com` `www.reddit.com` `twitter.com` | `res/values/no_trans_strings.xml` `digi_share`; `res/values/strings.xml` `About.reddit`, `About.twitter`, `About.blog`, `Alert.keystore.generic.android` | Legacy bread-wallet strings. No code reads them | Not a destination | — |
<!-- gate:destinations:end -->

Destinations with no literal in the code (the gate cannot list them; they are listed here):

| Destination | Code | Purpose | Required | When unreachable |
|---|---|---|---|---|
| Any P2P node | `BRPeerManager.c` (`addr` relay, DNS seeds), the seeder's list | Further P2P peers | P2P | Others |
| The user's own node (typed host or IPv4, port 12024; use an IPv4 address for exclusive mode and with Tor on) | `service/OwnNodeAddress.kt`, `CustomNode.kt`, `injectCustomNode` | Sync from the user's node, optionally exclusive | P2P, opt-in | Exclusive: Network Info shows the node dark and no other peer is dialled, also when the node's name cannot be looked up; otherwise the canon carries the sync |
| Any HTTPS Digi-ID callback | `core/digiid/DigiIdManager.kt` | The signed login POST to the site whose QR was scanned (the callback host must equal the URI's domain; HTTP refused) | No, user-initiated | The approval screen shows the error |
| The Tor network (directory authorities and relays built into tor) | `TorManager` (kmp-tor, `resource-noexec-tor`) | Opt-in Tor transport, default off | No, opt-in | **The app falls back to direct connections**, for P2P and HTTP both, and raises the "Tor unavailable" banner. See "What Tor covers" below |
| Dandelion stem peers | `SyncService.injectDandelionPeers` | Opt-in, default off; P2P peers the seeder tags | P2P, opt-in | Sends flood directly |
| Loopback `127.0.0.1` | `NetworkModule` (Tor SOCKS), `RootDetector` (a local port probe) | On the device only | — | — |

## What Tor covers

Tor is opt-in and off by default (Settings → Network Info).

| Traffic | With Tor on and connected |
|---|---|
| P2P peers, the user's own node included | Through Tor. The core makes no DNS-seed lookup |
| New connections of the app's shared OkHttp client: seeder, prices, update check, Hub (REST and WebSocket), Digi-ID callbacks, asset indexers, IPFS and asset images, reconcile, Recover funds, quick start | Through Tor, host names included |
| The Market (WebView: `assets.digistamp.co`, `id.digistamp.co`) | **Direct.** The app says so before it loads, and loads it only if the user continues |
| Links opened in the browser or a Custom Tab | **Direct.** They are the browser's traffic |

**If Tor fails, the app connects directly.** While Tor is on and still starting, nothing goes out: peers
are not dialled, and an HTTP request waits up to 30 s and then fails. The app gives up on Tor when its start
fails or takes longer than 90 s, when the wallet still has 0 peers 120 s after the sync service started, or when a
running Tor stops carrying peer connections. It then raises the "Tor unavailable" banner on the wallet screen (since
4.1.7 also a notification, once for each fallback, wherever that banner is not in view), and from that moment
peers **and** new HTTP connections go direct, showing the device's IP address. The banner's retry, or a restart of the app, brings Tor back. No setting keeps the app offline instead.
The background worker is the exception: with Tor on it dials peers only through a running Tor. Code:
`core/tor/TorRoute.kt`, `di/NetworkModule.kt`, `SyncService.raiseTorFallback`, `WorkerPeerRoute.kt`.

**Third-party SDKs.** No analytics, crash reporting or advertising SDK is linked (`gradle/libs.versions.toml`:
OkHttp, Coil, ZXing, CameraX, Room, SQLCipher, Argon2, kmp-tor, AndroidX). `androidx.browser` opens
links in a Custom Tab. The app makes no `mayLaunchUrl` or warm-up call, so it adds no traffic of its
own, and a link opens only when it is tapped. Coil loads only what
`AssetImageResolver` gives it: `ipfs://` URIs fetched through `IpfsClient`, never an arbitrary URL from
asset metadata. ZXing and CameraX decode on the device. kmp-tor contacts the Tor network only when the
user turns Tor on. The Play flavor makes no Play-services calls.

<!-- gate:call-sites:begin -->
| Call site | Network API | Destinations |
|---|---|---|
| `app/src/main/java/app/aroundtheblock/wallet/DigiByteApp.kt` | Coil image loader (IPFS fetcher) | IPFS gateways |
| `app/src/main/java/app/aroundtheblock/wallet/di/NetworkModule.kt` | `Dns.SYSTEM` (the shared client's name lookups, local only when Tor is off) | Every OkHttp destination |
| `app/src/main/java/app/aroundtheblock/wallet/service/OwnNodeAddress.kt` | `InetAddress` name lookup | The user's own node |
| `app/src/main/java/app/aroundtheblock/wallet/service/SeederClient.kt` | OkHttp | `api.digiscope.me` seeder |
| `app/src/main/java/app/aroundtheblock/wallet/ui/asset/AssetIcon.kt` | Coil `AsyncImage` | IPFS gateways |
| `app/src/main/java/app/aroundtheblock/wallet/ui/asset/AssetMediaViewer.kt` | Coil `AsyncImage` | IPFS gateways |
| `app/src/main/java/app/aroundtheblock/wallet/ui/asset/IpfsFetcher.kt` | Coil fetcher for `ipfs://` (through `IpfsClient`) | IPFS gateways |
| `app/src/main/java/app/aroundtheblock/wallet/ui/components/RootDetector.kt` | `Socket` to loopback | The device only |
| `app/src/main/java/app/aroundtheblock/wallet/ui/digistamp/DigistampScreen.kt` | WebView | `assets.digistamp.co`, `id.digistamp.co` (sign-in pages) |
| `app/src/main/java/app/aroundtheblock/wallet/ui/digistamp/DigistampWebViewClient.kt` | WebView | `assets.digistamp.co`, `id.digistamp.co` (sign-in pages) |
| `core/src/main/java/app/aroundtheblock/wallet/core/PriceProvider.kt` | OkHttp | CoinGecko, Binance |
| `core/src/main/java/app/aroundtheblock/wallet/core/UpdateChecker.kt` | OkHttp | `api.github.com` |
| `core/src/main/java/app/aroundtheblock/wallet/core/asset/network/DigiScopeAssetClient.kt` | OkHttp | `api.digiscope.me` |
| `core/src/main/java/app/aroundtheblock/wallet/core/asset/network/DigistampAssetClient.kt` | OkHttp | `assets.digistamp.co` |
| `core/src/main/java/app/aroundtheblock/wallet/core/digiid/DigiIdManager.kt` | OkHttp | Digi-ID callbacks |
| `core/src/main/java/app/aroundtheblock/wallet/core/digiscope/DigiScopeClient.kt` | OkHttp | `api.digiscope.me` Hub |
| `core/src/main/java/app/aroundtheblock/wallet/core/hub/HubWebSocket.kt` | OkHttp WebSocket | `api.digiscope.me` Hub |
| `core/src/main/java/app/aroundtheblock/wallet/core/ipfs/IpfsClient.kt` | OkHttp | IPFS gateways |
| `core/src/main/java/app/aroundtheblock/wallet/core/media/AssetMediaFetcher.kt` | OkHttp | `api.digiscope.me` asset media |
| `core/src/main/java/app/aroundtheblock/wallet/core/reconcile/DgbNodeClient.kt` | OkHttp | `api.digiscope.me` reconcile |
| `core/src/main/java/app/aroundtheblock/wallet/core/tor/TorManager.kt` | kmp-tor runtime | The Tor network |
| `native/src/main/jni/bridge/jni_peer.c` | `getaddrinfo` (own node, priority peers) | P2P |
| `native/src/main/jni/digibytewallet-core/BRPeer.c` | `socket`/`connect`, SOCKS5 | P2P |
| `native/src/main/jni/digibytewallet-core/BRPeerManager.c` | `getaddrinfo` (DNS seeds) | P2P |
<!-- gate:call-sites:end -->

## Degradation gaps

- **G1. Closed (#187). The sync start waited for a stale seeder.** Now every start path injects the cached
  list, starts the sync, and a stale list is refreshed once in the background
  (`SyncService.requestSeederRefresh`), as on iOS. What it was: `SyncService.injectPeers` ran
  before `NativeBridge.startSync()` on every start path: the cold start, network regained, the
  zero-peer watchdog, the Tor fallback and the recreate sequence. When the cached peer list was over
  an hour old (or empty), it fetched `api.digiscope.me/api/peers` first, up to three times, and the
  first P2P dial waited for a slow answer, the canon included, which needs no server.
- **G2. DigiAsset sends and asset receipt need the indexer.** An asset send verifies each input's
  stack with `api.digiscope.me` and refuses when it cannot (fails closed, correctly). A received asset
  is credited only once the indexer confirms it. With the server gone, asset balances freeze and
  asset sends are impossible; DGB is unaffected. Removing the dependency means checking the stack
  from the chain itself (the M8 push-downs), not a small fix.
- The Send form's price lookup runs on every keystroke in its amount field, but answers from a price
  fetched within the last minute (`PriceProvider.currentPrice`, `REUSE_MS`, as iOS) rather than sending
  a CoinGecko request per edit. With Show prices off it makes no price request and shows no price
  anywhere.

## Divergence between the apps

**Out of date in the shared table (2026-12-31):** its seeder row. #187 is merged on Android, so both apps now start
the sync from the cached list and fetch once in the background. The two copies are corrected together, not here alone.

<!-- divergence:begin -->
This section is byte-identical in `digibytewallet-android/docs/network-destinations.md` and `digibytewallet-ios/docs/network-destinations.md`; `diff` the two between the `divergence` markers to check.

| Destination | Android | iOS | Verdict |
|---|---|---|---|
| Mainnet canon peers, mainnet DNS seeds | `jni_peer.c` list (gated equal to core `BRPeerCanon.h`) + core `BRMainNetDNSSeeds` | Core `BRPeerCanon.h` + core `BRMainNetDNSSeeds` | Same |
| Testnet26 canon, testnet DNS seeds | Testnet builds dial them | Mainnet only (`BRSetNetwork(0)`): compiled in, never dialled | Absent |
| Seeder `api.digiscope.me/api/peers` | Fetched on the sync-start path when the cache is stale, before `startSync()` (Android G1) | Cached list at once, one background fetch | **Open severity-1 divergence**, tracked by digibytewallet-android#187 (Android moves the fetch to the background, as iOS) |
| Saved peers | Restored | Not restored (absent until the push-down, iOS plan §19.3) | Absent |
| Explorer, own-node guide, About links to DigiScope, Around The Block, digibyte.org | Same URLs | Same URLs | Same |
| GitHub About links (source, licence, issues) | Present | Absent | Absent |
| Bug-report page (`digiscope.me/report`, Settings → Report a bug) | Present, with the device's Android release and API level | Present, with the same parameters less those two | Same page; iOS sends two parameters fewer |
| Price (CoinGecko, Binance) | Same two requests, through Tor when it is on; 22 currencies on the price card and the balance, USD on Send; on Send a successful fetch is reused for a minute. A cached price over an hour old is not used ("Price unavailable"); Settings → Display → Show prices off: no price requests, no prices shown | Same two requests, after unlock: 22 currencies on the price card and the balance, USD on Send; on Send a successful fetch is reused for a minute. The same hour ("Price unavailable") and the same switch (Settings → Display → Show prices off: no price requests, no prices shown) | Same rules (owner decisions, 2026-11-09). Tor: absent in iOS release builds (M10) |
| DigiAsset indexers, IPFS gateways, DigiStamp | Present | Present (Stage 5): DigiScope's indexer and IPFS proxy, DigiStamp's indexer, the same three public gateways. The Market tab (Stage 7): a web view locked to `assets.digistamp.co`, and to `id.digistamp.co` on `/`, `/account`, `/id…` and `/auth/…` for sign-in, as Android v4.1.5 (MARKET-SIGNIN-ID-HOST). Both DigiStamp hosts are held to Android's pins | Same hosts. iOS is stricter in three places: it follows no gateway redirect (Android follows one); no iframe loads in the Market (Android's load); DOM storage is turned off by a page script, best effort (Android has a setting) |
| Digi-ID callbacks | Present | Present (Stage 4): the signed login is POSTed to the code's `https` callback after the user approves it; `http` is refused, as on Android | Same. iOS refuses some callback URLs Android accepts (a stricter parse). On a DigiScope login Android also signs a second challenge for the Hub session; iOS does not (no Hub) |
| Hub, chat, DigiRunner (`api.digiscope.me`) | Present | Absent | Absent |
| Reconcile / Recover funds | Present; Android also reconciles by itself after an upgrade (`PostUpgradeReconciler`) | Scan for missing funds and Recover funds, each on the user's step only | iOS asks only on a user action (owner's rule, 2026-11-10). iOS Recover funds moves nothing from a seed that may hold DigiAssets (Stage 5c) |
| Update check (GitHub) | Sideload flavor only | Absent (the App Store updates) | Absent |
| Dandelion | Opt-in: DGB and DigiDollar sends use the Dandelion++ broadcast path: a send stems to one Dandelion-capable peer the seeder tags, then floods if no peer relays it back within 10 to 30 s | Opt-in, the same rules (core `BRDandelionEmbargo.h`) | Same. A stem that finds no capable peer at the last instant is flooded on both, with no embargo (owner decision: follow the core) |
| Tor | Opt-in | Absent in release builds (M10; in development): a release build links no tor (`Scripts/check-release-has-no-tor.sh`). Debug builds only: an opt-in switch sends peers and HTTP through tor | Absent |
| Local Network permission probe | None (Android has no Local Network permission) | `LocalNetworkAccess` opens a connection to the own node's address to read the permission state; sends no byte | iOS-only platform need, no Android counterpart |
| Analytics, crash reporting | None | None | Same |
<!-- divergence:end -->
