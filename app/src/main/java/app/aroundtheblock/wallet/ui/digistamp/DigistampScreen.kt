package app.aroundtheblock.wallet.ui.digistamp

import android.net.Uri
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.aroundtheblock.wallet.core.digistamp.DigistampUris
import app.aroundtheblock.wallet.ui.util.openExternalUrl

/**
 * The digistamp marketplace, housed in the wallet.
 *
 * ## The rule this screen exists to enforce
 *
 * **There is no JavaScript bridge, and there must never be one.** `addJavascriptInterface` is
 * not called here or anywhere else in the app. Page code therefore has no way to ask the wallet
 * for anything — not a signature, not an address, not a balance. The only channel from a page to
 * the wallet is *navigation*: the page links to a wallet URL and [onWalletAction] turns that into
 * a native screen the user can read before acting.
 *
 * That asymmetry is the whole security argument for putting a third-party site next to an
 * unlocked wallet. With a bridge, safety would rest on validating every argument page JS could
 * pass. With navigation only, a fully compromised page can ask to *open a screen* and nothing
 * more.
 *
 * ## Origin lock
 *
 * Only `https://assets.digistamp.co` and the sign-in pages of `https://id.digistamp.co` render
 * here ([DigistampUris.isInAppOrigin]), and [DigistampNavigationPolicy] decides every navigation: a frame inside the page decides nothing; an
 * HTTPS link elsewhere opens in the browser, through openExternalUrl, where the user gets a URL bar
 * and the browser's sandbox; anything else is dropped. A main-frame page outside the origin that
 * commits anyway — a form POST, which the platform never asks the client about — is stopped and
 * the view goes home ([DigistampWebViewClient]).
 *
 * JavaScript is enabled because the site is a Next.js app and will not render without it; every
 * other capability is off (DigistampWebViewHost.applyLeastSettings). That is safe precisely
 * because of the two rules above: script can run, but it cannot reach out.
 */
@Composable
fun DigistampScreen(
    onWalletAction: (Uri) -> Unit = {},
    startUrl: String = DigistampUris.BASE_URL,
    onCancel: () -> Unit = {},
) {
    // The WebView's network stack does not use the app's proxy, so with the user's Tor setting
    // on the site would see the device's own address. Say so BEFORE anything loads, and load only
    // if the user continues; the answer is remembered for the session (MarketTorNotice).
    val context = LocalContext.current
    val tor = remember {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext,
            DigistampEntryPoint::class.java,
        ).torManager()
    }
    // MARKET-WEBVIEW-TOR: read BEFORE the notice is asked. A settled change has already taken back
    // any earlier Continue, so the notice's answer read next is the one for the current setting. The
    // answer is read again whenever this state changes (a retry below that settles).
    var torChange by remember { mutableStateOf(MarketTorChange.stateNow(tor.settingChanges.value)) }
    val torEnabled = remember { tor.isEnabled }
    var asking by remember(torChange) { mutableStateOf(MarketTorNotice.mustAsk(torEnabled)) }
    // Fail closed: until the launch check proved the web data belongs to this wallet, no view starts.
    if (!app.aroundtheblock.wallet.WebSessionIsolation.verified) {
        androidx.compose.runtime.LaunchedEffect(Unit) {
            DigistampWebViewHost.pendingUrl = null
            onCancel()
        }
    } else if (torChange != MarketTorChange.State.SETTLED) {
        // MARKET-WEBVIEW-TOR, fail closed: the Tor setting changed and the Market has not been
        // started over for it yet (or that could not be confirmed). Nothing from the other mode may
        // be shown, and the notice's answer may be one the change has not yet taken back. A reset
        // that failed is tried once more now; only if that fails too is the user told.
        Box(modifier = Modifier.fillMaxSize()) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.primary)
        }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            DigistampWebViewHost.pendingUrl = null
            val after = if (torChange == MarketTorChange.State.FAILED) MarketTorChange.retryNow(tor.settingChanges.value) else torChange
            if (after == MarketTorChange.State.SETTLED) {
                torChange = after
                return@LaunchedEffect
            }
            if (after == MarketTorChange.State.FAILED) {
                android.widget.Toast.makeText(
                    context,
                    app.aroundtheblock.wallet.R.string.market_unavailable_try_later,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            onCancel()
        }
    } else if (asking) {
        MarketTorNoticeDialog(
            onContinue = {
                MarketTorNotice.accept()
                asking = false
            },
            onCancel = {
                // A destination asked for by another screen is not carried into a later visit.
                DigistampWebViewHost.pendingUrl = null
                onCancel()
            },
        )
    } else {
        DigistampWebContent(onWalletAction = onWalletAction, startUrl = startUrl)
    }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface DigistampEntryPoint {
    fun torManager(): app.aroundtheblock.wallet.core.tor.TorManager
}

/** The notice shown before the Market loads while the user's Tor setting is on. */
@Composable
private fun MarketTorNoticeDialog(onContinue: () -> Unit, onCancel: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onCancel,
        title = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(app.aroundtheblock.wallet.R.string.market_tor_notice_title)) },
        text = { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(app.aroundtheblock.wallet.R.string.market_tor_notice_body)) },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onContinue) {
                androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(app.aroundtheblock.wallet.R.string.market_tor_notice_continue))
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onCancel) {
                androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(app.aroundtheblock.wallet.R.string.common_cancel))
            }
        },
    )
}

/** The Market itself: the retained WebView. Reached only past the Tor notice ([DigistampScreen]). */
@Composable
private fun DigistampWebContent(
    onWalletAction: (Uri) -> Unit,
    startUrl: String,
) {
    val context = LocalContext.current
    // A revisit re-attaches an already-loaded view, so onPageFinished will not fire again and a
    // spinner initialised to true would sit forever over a perfectly good page.
    var loading by remember { mutableStateOf(!DigistampWebViewHost.exists()) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    // Refreshed every composition; the retained client reads them rather than capturing them.
    DigistampWebViewHost.onWalletAction = { uri ->
        DigistampWebViewHost.reloadOnReturn = true
        onWalletAction(uri)
    }
    DigistampWebViewHost.openInBrowser = { url -> openExternalUrl(context, url) }

    // Returning from a wallet action on a marketplace page: ask the site what it thinks now, by a
    // reload. Returning to a sign-in page: leave it alone, it claims the approval itself.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        DigistampWebViewHost.logSessionCookieNames()

        // A specific destination was requested (e.g. an asset's Marketplace button). Checked
        // before the reload, because reloading and THEN navigating would show the previous page
        // first and cost a round trip. Re-validated here rather than trusted: whatever set this
        // is in-process, but the origin lock is the one rule this screen must never be talked
        // out of.
        val requested = DigistampWebViewHost.pendingUrl
        if (requested != null) {
            DigistampWebViewHost.pendingUrl = null
            if (DigistampUris.isInAppOrigin(requested)) {
                loading = true
                webView?.loadUrl(requested)
                return@LaunchedEffect
            }
            android.util.Log.w("Digistamp", "refusing off-origin pending url")
        }

        // The whole return step lives in the host, where a test can hold it
        // (DigistampWebViewHostReturnTest): this screen must not decide the reload itself.
        DigistampWebViewHost.onReturnFromWalletScreen(webView)
    }

    // In-site navigation should feel like the app's own, so Back walks the page history first
    // and only leaves the section when there is nowhere left to go back to.
    BackHandler(enabled = webView?.canGoBack() == true) { webView?.goBack() }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                // Retained, NOT created per visit. Digi-ID sign-in is a two-sided handshake and
                // the sign-in page is what collects the session — disposing this view while the
                // approval screen is open would discard the pending request. See DigistampWebViewHost.
                DigistampWebViewHost.obtain(ctx) { view ->
                    view.webViewClient = DigistampWebViewClient(
                        // A wallet action: the page asked for a native screen. It supplies a
                        // destination, never an instruction — whatever opens must build its own
                        // confirmation from data the wallet fetched and verified itself.
                        walletScreen = { uri -> DigistampWebViewHost.onWalletAction(uri) },
                        openInBrowser = { url -> DigistampWebViewHost.openInBrowser(url) },
                        onLoading = { loading = it },
                    )

                    view.loadUrl(startUrl)
                }.also { webView = it }
            },
        )

        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
