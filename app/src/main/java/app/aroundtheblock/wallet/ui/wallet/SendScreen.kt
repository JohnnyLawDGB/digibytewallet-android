package app.aroundtheblock.wallet.ui.wallet

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.core.isTestnet
import app.aroundtheblock.wallet.ui.components.SensitiveDialog
import app.aroundtheblock.wallet.ui.components.RetiredAddressConfirm
import app.aroundtheblock.wallet.ui.components.retiredSendAllowed
import app.aroundtheblock.wallet.ui.components.rememberSpendAuth
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteGreen
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.components.keyboardPadding

@Composable
fun SendScreen(
    onNavigateBack: () -> Unit,
    prefillAddress: String = "",
    /** Satoshis as text, from a scanned payment request. Blank when the QR carried no amount. */
    prefillAmountSats: String = "",
    onScanQr: ((String) -> Unit) -> Unit = {},
    /** TX-QUEUE PR 6: opened from the waiting send's Review (design 5.4 (e)). */
    reviewWaiting: Boolean = false,
    /** TX-QUEUE PR 6 (G1): Review in the entry dialog's sheet opens the one review path, a Send screen of its own. */
    onReviewWaitingSend: (app.aroundtheblock.wallet.core.send.WaitingSend) -> Unit = {},
    viewModel: SendViewModel = hiltViewModel(),
    walletViewModel: WalletViewModel = hiltViewModel(),
    contactsViewModel: app.aroundtheblock.wallet.ui.contacts.ContactsViewModel = hiltViewModel(),
) {
    // The user's names for addresses: shown beside an address, and picked from into the address field. Nothing below
    // that reviews or sends reads them: a send has the address its review shows.
    val contacts by contactsViewModel.records.collectAsStateWithLifecycle()
    var choosingContact by remember { mutableStateOf(false) }
    val contactEditor = remember { app.aroundtheblock.wallet.ui.contacts.ContactEditorState() }
    app.aroundtheblock.wallet.ui.contacts.ContactEditor(contactEditor, contactsViewModel::save)
    // TX-QUEUE PR 6: the waiting send this screen reviews, if any, and the step for its own notices (design 5.7).
    LaunchedEffect(reviewWaiting) { viewModel.open(reviewWaiting) }
    val fromRequest by viewModel.fromRequest.collectAsStateWithLifecycle()
    val requestNoticeStep = remember { app.aroundtheblock.wallet.ui.components.RequestNoticeStep() }
    requestNoticeStep.pending?.let { app.aroundtheblock.wallet.ui.components.RequestNoticesDialog(it) }
    // Pre-fill address and amount from a QR scan, once: the effect runs again on every way back to this screen (a
    // cancelled scan, a rotation), and must not replace what the user typed or chose since. A new scan opens a screen of
    // its own. Pre-filled, NOT locked: the request is untrusted input, so the user must still see and be able to change
    // what leaves the wallet.
    var prefillUsed by rememberSaveable(prefillAddress, prefillAmountSats) { mutableStateOf(false) }
    LaunchedEffect(prefillAddress, prefillAmountSats) {
        if (prefillUsed) return@LaunchedEffect
        prefillUsed = true
        if (prefillAddress.isNotBlank()) viewModel.onAddressChanged(prefillAddress)
        prefillAmountSats.toLongOrNull()?.takeIf { it > 0 }?.let { viewModel.applyPrefillAmountSats(it) }
    }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val spendAuth = rememberSpendAuth()
    spendAuth.Dialogs()
    // DigiDollar address prefix follows the running network (TD… testnet / DD… mainnet).
    val onTestnet = remember { isTestnet(context) }

    val address by viewModel.address.collectAsStateWithLifecycle()
    val addressValid by viewModel.addressValid.collectAsStateWithLifecycle()
    val amountDgb by viewModel.amountDgb.collectAsStateWithLifecycle()
    val amountFiat by viewModel.amountFiat.collectAsStateWithLifecycle()
    val isCustomFee by viewModel.isCustomFee.collectAsStateWithLifecycle()
    val customFeeInput by viewModel.customFeeInput.collectAsStateWithLifecycle()
    val feeWarning by viewModel.feeWarning.collectAsStateWithLifecycle()
    val sendState by viewModel.sendState.collectAsStateWithLifecycle()
    val validationError by viewModel.validationError.collectAsStateWithLifecycle()
    // Review builds and quotes the send before the confirmation: one review at a time.
    val quoting by viewModel.quoting.collectAsStateWithLifecycle()
    // The dust line the amount fell below at the last review, if it did.
    val belowDustSats by viewModel.belowDustSats.collectAsStateWithLifecycle()
    val peerCount by walletViewModel.peerCount.collectAsStateWithLifecycle()
    val syncProgressInfo by walletViewModel.syncProgressInfo.collectAsStateWithLifecycle()
    // Hoisted: used inside coroutine/callback lambdas, which are not composable.
    val bioConfirmTitle = stringResource(R.string.send_confirm_title)
    val bioAuthSubtitle = stringResource(R.string.send_auth_subtitle)
    val bioConfirmDdTitle = stringResource(R.string.send_confirm_dd_title)
    val ddFailedMsg = stringResource(R.string.send_dd_failed)
    val hasPeers = peerCount > 0
    val isFullySynced = syncProgressInfo.stage == app.aroundtheblock.wallet.core.model.SyncStage.Synced
    val canSend = hasPeers && isFullySynced

    // ── DigiDollar send mode ──────────────────────────────────────────────
    val ddBalance by viewModel.ddBalance.collectAsStateWithLifecycle()
    val ddAddressValid by viewModel.ddAddressValid.collectAsStateWithLifecycle()
    // Mode is auto-detected from the destination: a valid DD… address puts the
    // whole screen into DigiDollar-send mode. No manual toggle — the address type
    // is unambiguous (DD…/TD… vs dgb1q…/D…), and this also lets a DD send be
    // composed at $0 balance so the amount field can say "insufficient" clearly
    // instead of the address reading as an invalid DigiByte address.
    val effectiveDdMode = ddAddressValid == true
    val effectiveAddressValid = if (effectiveDdMode) ddAddressValid else addressValid
    // A DigiDollar send is out: the view model's claim on the approval, held until the send ends.
    val ddSending by viewModel.ddSending.collectAsStateWithLifecycle()
    // Review is building the transfer to read its fee: one review at a time.
    val ddReviewing by viewModel.ddReviewing.collectAsStateWithLifecycle()
    // Non-null while the DigiDollar confirmation is up: the approval it shows, and the only
    // thing the send is then given.
    var ddApproved by remember { mutableStateOf<app.aroundtheblock.wallet.core.model.ApprovedSend.DigiDollar?>(null) }
    val reviewDigiDollar: () -> Unit = {
        coroutineScope.launch { ddApproved = viewModel.approveDigiDollar() }
    }
    // PR 9: a waiting DigiDollar send's review runs once the view model has filled the form with it.
    val ddReviewAsked by viewModel.ddReviewAsked.collectAsStateWithLifecycle()
    LaunchedEffect(ddReviewAsked) { if (viewModel.takeDigiDollarReview()) reviewDigiDollar() }
    val ddGateWaits by viewModel.ddGateWaits.collectAsStateWithLifecycle()

    var inputIsDgb by remember { mutableStateOf(true) }
    // Settings → Display → Show prices. Off: no "Switch to USD", no dollar amount, no lookup.
    val pricesShown by remember { app.aroundtheblock.wallet.core.settings.PricePrefs.enabled(context) }
        .collectAsStateWithLifecycle()
    val priceUnavailable by viewModel.priceUnavailable.collectAsStateWithLifecycle()
    LaunchedEffect(pricesShown) {
        if (!pricesShown) {
            inputIsDgb = true
            // Worked out again with prices off: the dollars line goes, and the confirmation has none.
            if (!effectiveDdMode && amountFiat.isNotBlank()) viewModel.onAmountDgbChanged(amountDgb)
        }
    }
    // A converted figure goes when its price passes the hour: checked against the wall clock on
    // resume (a device asleep stops timers) and every 5 s while the form is open, as iOS does.
    androidx.lifecycle.compose.LifecycleResumeEffect(viewModel) {
        viewModel.recheckPrice()
        onPauseOrDispose { }
    }
    LaunchedEffect(viewModel) {
        while (true) {
            kotlinx.coroutines.delay(5_000L)
            viewModel.recheckPrice()
        }
    }
    // The dollar field is up: say at once whether there is a price to convert at.
    LaunchedEffect(inputIsDgb, pricesShown) {
        if (!inputIsDgb && pricesShown) viewModel.checkPrice()
    }

    // ── The waiting send (TX-QUEUE PR 6, design 5.4) ──────────────────────
    // (b): a send is already waiting: refused before the form, for every kind.
    val savedHere by viewModel.savedHere.collectAsStateWithLifecycle()
    if (!reviewWaiting && fromRequest == null) {
        app.aroundtheblock.wallet.ui.components.WaitingSendEntryGate(savedHere, onOk = onNavigateBack, onReview = onReviewWaitingSend)
    }
    app.aroundtheblock.wallet.ui.components.SendHoldDialogs(
        hold = (sendState as? SendState.Held)?.hold,
        onStore = { viewModel.storeOffered(it) },
        // "Not now" and "Change amount": back to the form as it was.
        onClose = { viewModel.resetState() },
        onLeave = onNavigateBack,
        onRemove = { coroutineScope.launch { if (viewModel.removeRequest()) onNavigateBack() } },
    )

    // ── Failure overlay ───────────────────────────────────────────────────
    // Given the SAME weight as success, deliberately. This used to be one line of bodySmall red
    // text at the bottom of the form, below the button and below the fold if the form happened to
    // be scrolled, with nothing to dismiss. Success meanwhile blocked the whole app until
    // acknowledged. The quiet outcome was the one that mattered: reproduced on a Note 8, a failed
    // send was indistinguishable from nothing having happened, which is how three real sends came
    // to be described as having "not registered anywhere".
    if (sendState is SendState.Error) {
        SendFailureScreen(
            failure = app.aroundtheblock.wallet.core.send.SendFailure.of((sendState as SendState.Error).message),
            onDismiss = { viewModel.resetState() },
        )
        return
    }

    // ── Success overlay ───────────────────────────────────────────────────
    // "Sent" means a peer has taken the transaction (DGB and DigiDollar alike).
    if (sendState is SendState.Success) {
        SendSuccessScreen(
            txid = (sendState as SendState.Success).txid,
            relayed = true,
            onDone = {
                viewModel.resetState()
                onNavigateBack()
            }
        )
        return
    }

    // ── Sent, not yet relayed ─────────────────────────────────────────────
    // Broadcast, and no peer has taken it yet. Never shown as "Sent", and as hard to miss as either
    // outcome. The wallet holds it as pending; a recorded DGB send is republished by the stranded-send
    // sweep, which removes it if the network refuses it for good.
    if (sendState is SendState.NotYetRelayed) {
        SendSuccessScreen(
            txid = (sendState as SendState.NotYetRelayed).txid,
            relayed = false,
            onDone = {
                viewModel.resetState()
                onNavigateBack()
            }
        )
        return
    }

    // ── Confirmation dialog ───────────────────────────────────────────────
    // Address, amount, the dollars beside it and the fee all come from the approval made at
    // Review, and that same object is what the send receives: the fields are not read again once
    // the dialog is up. The fee is the fee of the transaction review built, which is the one signed.
    val askedLine = fromRequest?.let { stringResource(R.string.waiting_asked_on, app.aroundtheblock.wallet.ui.components.waitingTime(context, it.askedAtMs)) }
    (sendState as? SendState.Confirming)?.let { confirming ->
        val approved = confirming.approved
        SendConfirmationDialog(
            address = approved.address,
            contactName = app.aroundtheblock.wallet.ui.contacts.contactName(contacts, approved.address),
            amountDgb = approved.amountText,
            amountFiat = approved.approxUsdText,
            feeEstimate = approved.feeEstimateSats,
            raisedFromSats = confirming.prepared.quote.requestedSats?.takeIf { confirming.prepared.quote.raised },
            // Design 5.4 (e), (h): always shown on a waiting send's review.
            askedLine = askedLine,
            onConfirm = {
                coroutineScope.launch {
                    val activity = context as? androidx.fragment.app.FragmentActivity
                    // PR 6: the gate asked again, then a waiting send's own notices, before the PIN prompt (design 5.7, 8.4).
                    val before = viewModel.beforePrompt(approved, requestNoticeStep)
                    if (before == app.aroundtheblock.wallet.ui.components.BeforePrompt.REMOVED) onNavigateBack()
                    if (before != app.aroundtheblock.wallet.ui.components.BeforePrompt.GO_ON) return@launch
                    if (spendAuth.authorizeSpend(activity, bioConfirmTitle, bioAuthSubtitle, fromRequest = viewModel.requestIdOf(approved))) {
                        viewModel.send(approved)
                    } else {
                        viewModel.cancelConfirm()
                    }
                }
            },
            onCancel = { viewModel.cancelConfirm() }
        )
    }

    // ── DigiDollar confirmation dialog ────────────────────────────────────
    // DD sends get the same confirm + credential gate as DGB — a real-value
    // transfer must not broadcast straight from a button tap (finality parity).
    ddApproved?.let { approvedDd ->
        DigiDollarConfirmationDialog(
            address = approvedDd.address,
            contactName = app.aroundtheblock.wallet.ui.contacts.contactName(contacts, approvedDd.address),
            amountUsd = approvedDd.amountText,
            feeSats = approvedDd.feeSats,
            askedLine = askedLine,
            onConfirm = {
                // Synchronous re-entrancy guard: the first tap clears ddApproved
                // immediately, so a second tap already queued on this button
                // no-ops. (State set inside the coroutine below runs too late to
                // debounce an already-dispatched tap — hence the guard out here.)
                if (ddApproved != null) {
                    ddApproved = null
                    coroutineScope.launch {
                        val activity = context as? androidx.fragment.app.FragmentActivity
                        // PR 9: as for DGB above. The view model closes the confirmation for any other answer.
                        val before = viewModel.beforePrompt(approvedDd, requestNoticeStep)
                        if (before == app.aroundtheblock.wallet.ui.components.BeforePrompt.REMOVED) onNavigateBack()
                        if (before != app.aroundtheblock.wallet.ui.components.BeforePrompt.GO_ON) return@launch
                        val authed = spendAuth.authorizeSpend(activity, bioConfirmDdTitle, bioAuthSubtitle, fromRequest = viewModel.requestIdOf(approvedDd))
                        if (!authed) {
                            // Dialog already dismissed; back to the form, and the approval with it.
                            viewModel.cancelDigiDollar()
                            return@launch
                        }
                        // The view model claims the approval once; its outcome is the send state's
                        // (Sent, or sent and not yet relayed), and only a failure comes back here.
                        viewModel.sendDigiDollar(approvedDd) {
                            // Posted through the screen's scope, so the Toast lands on the main thread.
                            coroutineScope.launch {
                                android.widget.Toast.makeText(
                                    context,
                                    ddFailedMsg,
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            },
            onCancel = {
                ddApproved = null
                viewModel.cancelDigiDollar()
            }
        )
    }

    // ── Contacts, over the form ───────────────────────────────────────────
    if (choosingContact) {
        app.aroundtheblock.wallet.ui.contacts.ContactsScreen(
            onNavigateBack = { choosingContact = false },
            pickFor = if (effectiveDdMode) app.aroundtheblock.wallet.ui.contacts.PickFor.DIGIDOLLAR else app.aroundtheblock.wallet.ui.contacts.PickFor.DGB,
            onPick = { picked, switchesKind ->
                choosingContact = false
                viewModel.onAddressChanged(picked)
                // An amount typed for the other kind means something else here: both fields are emptied.
                if (switchesKind) viewModel.onAmountDgbChanged("")
            },
            viewModel = contactsViewModel,
        )
        return
    }

    // ── Send form ─────────────────────────────────────────────────────────
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .keyboardPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        // Top bar
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onNavigateBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
            }
            Text(
                text = if (effectiveDdMode) stringResource(R.string.send_title_dd) else stringResource(R.string.send_title_dgb),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // ── Address input ─────────────────────────────────────────────────
        Text(
            text = if (effectiveDdMode) {
                if (onTestnet) stringResource(R.string.send_recipient_dd_testnet) else stringResource(R.string.send_recipient_dd)
            } else stringResource(R.string.send_recipient_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))

        val addressBorderColor = when (effectiveAddressValid) {
            true  -> DigiByteGreen
            false -> DigiByteRed
            null  -> MaterialTheme.colorScheme.outline
        }

        OutlinedTextField(
            value = address,
            onValueChange = { viewModel.onAddressChanged(it) },
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, addressBorderColor, RoundedCornerShape(8.dp)),
            placeholder = {
                Text(
                    if (effectiveDdMode) (if (onTestnet) "TD…" else "DD…") else stringResource(R.string.send_hint_dgb),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            trailingIcon = {
                Row {
                    // Paste
                    IconButton(onClick = {
                        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val text = cb?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                        if (text.isNotBlank()) viewModel.onAddressChanged(text)
                    }) {
                        Icon(Icons.Default.ContentPaste, contentDescription = stringResource(R.string.send_paste),
                             tint = DigiByteAccent)
                    }
                    // Scan QR
                    IconButton(onClick = {
                        onScanQr { scanned -> viewModel.applyScannedUri(scanned) }
                    }) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = stringResource(R.string.send_scan_qr),
                             tint = DigiByteAccent)
                    }
                }
            },
            singleLine = true,
            isError = effectiveAddressValid == false,
            shape = RoundedCornerShape(8.dp)
        )

        if (effectiveAddressValid == false) {
            Text(
                text = if (effectiveDdMode) stringResource(R.string.send_invalid_dd) else stringResource(R.string.send_invalid_dgb),
                style = MaterialTheme.typography.labelSmall,
                color = DigiByteRed,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            )
        }
        app.aroundtheblock.wallet.ui.contacts.ContactActions(
            contacts, address, valid = effectiveAddressValid == true, canChoose = !quoting && !ddReviewing,
            onSave = { contactEditor.openFor(address, it) },
            onChoose = { choosingContact = true },
        )

        Spacer(modifier = Modifier.height(12.dp))

        // ── Amount input ──────────────────────────────────────────────────
        if (effectiveDdMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.send_amount),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { viewModel.setDdAmountToMax() },
                    enabled = ddBalance > 0
                ) {
                    Text(
                        text = stringResource(R.string.send_max),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (ddBalance > 0) DigiByteAccent else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = amountFiat,
                onValueChange = { viewModel.onAmountFiatChanged(it) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("0.00") },
                prefix = { Text("$", color = DigiByteAccent, fontWeight = FontWeight.Bold) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                shape = RoundedCornerShape(8.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            // Available DigiDollar ceiling + inline amount validation (mirrors the
            // send button's ddAmountReviewable gate so the error and the disabled state agree).
            Text(
                text = stringResource(R.string.send_available_dd, SendViewModel.formatDdUsd(ddBalance)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val ddCents = SendViewModel.parseUsdToCents(amountFiat)
            val ddAmountError: String? = when {
                amountFiat.isBlank()                 -> null
                ddCents == null                      -> stringResource(R.string.send_err_invalid_amount)
                ddBalance <= 0L && !ddGateWaits      -> stringResource(R.string.send_err_no_dd)
                ddCents < SendViewModel.DD_MIN_CENTS -> stringResource(R.string.send_err_min_usd)
                ddCents > ddBalance && !ddGateWaits  -> stringResource(R.string.send_err_exceeds_dd)
                ddCents > SendViewModel.DD_MAX_CENTS -> stringResource(R.string.send_err_exceeds_max)
                else                                 -> null
            }
            if (ddAmountError != null) {
                Text(
                    text = ddAmountError,
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteRed,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.send_fee_in_dgb),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.send_amount),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (pricesShown) {
                    TextButton(onClick = { inputIsDgb = !inputIsDgb }) {
                        Text(
                            text = stringResource(if (inputIsDgb) R.string.send_switch_to_usd else R.string.send_switch_to_dgb),
                            style = MaterialTheme.typography.labelMedium,
                            color = DigiByteAccent
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            if (inputIsDgb || !pricesShown) {
                OutlinedTextField(
                    value = amountDgb,
                    onValueChange = { viewModel.onAmountDgbChanged(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("0.00000000") },
                    suffix = { Text("DGB", color = DigiByteAccent, fontWeight = FontWeight.Bold) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp)
                )
                if (pricesShown && amountFiat.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.send_approx_usd, amountFiat),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                    )
                }
            } else {
                OutlinedTextField(
                    value = amountFiat,
                    onValueChange = { viewModel.onAmountFiatChanged(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("0.00") },
                    prefix = { Text("$", color = DigiByteAccent, fontWeight = FontWeight.Bold) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp)
                )
                // No price, or none younger than an hour: no DGB amount from these dollars, and
                // Review answers "Enter a valid amount". DGB entry is unaffected.
                if (priceUnavailable) {
                    Text(
                        text = stringResource(R.string.send_price_unavailable),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFFCC66),
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                    )
                } else if (amountDgb.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.send_approx_dgb, amountDgb),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // ── Network fee ──────────────────────────────────────────────────
        // DD sends still pay their fee in DGB, but there's no fee tier/custom
        // input to show — the helper line above already covers it.
        if (!effectiveDdMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.send_network_fee),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { viewModel.toggleCustomFee() }) {
                    Text(
                        text = if (isCustomFee) stringResource(R.string.send_fee_default) else stringResource(R.string.send_fee_custom),
                        style = MaterialTheme.typography.labelMedium,
                        color = DigiByteAccent
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            if (isCustomFee) {
                OutlinedTextField(
                    value = customFeeInput,
                    onValueChange = { viewModel.customFeeInput.value = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("0.00000000") },
                    suffix = { Text("DGB", color = DigiByteAccent, fontWeight = FontWeight.Bold) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    isError = feeWarning is FeeWarning.ZeroFee
                )
            } else {
                // No figure here: the fee is the fee of the transaction review builds for this
                // send, which depends on the coins it gathers. The confirmation shows it.
                Text(
                    text = stringResource(R.string.send_fee_exact_at_review),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            when (feeWarning) {
                is FeeWarning.ZeroFee -> {
                    Text(
                        text = stringResource(R.string.send_fee_required),
                        style = MaterialTheme.typography.labelSmall,
                        color = DigiByteRed
                    )
                }
                is FeeWarning.None -> {
                    Text(
                        text = stringResource(R.string.send_confirms_15s),
                        style = MaterialTheme.typography.labelSmall,
                        color = DigiByteGreen
                    )
                }
            }

            // ── Validation error ──────────────────────────────────────────
            if (validationError != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = validationError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = DigiByteRed
                )
            }
            // Below the smallest payment the network relays to this address: refused at review,
            // before anything is built or signed.
            belowDustSats?.let { line ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.send_err_below_dust, app.aroundtheblock.wallet.core.model.DgbAmount.format(line)),
                    style = MaterialTheme.typography.bodySmall,
                    color = DigiByteRed
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))

        // ── Peer connectivity banner ──────────────────────────────────────
        // If the SPV peer manager has zero peers, a broadcast would never
        // propagate — the tx would sit in the local wallet marked "sent"
        // with nothing to relay it. Gate the button and say so explicitly.
        if (!hasPeers) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Filled.CloudOff,
                    contentDescription = null,
                    tint = Color(0xFFFFAA00),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.send_no_peers),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFCC66)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        } else if (!isFullySynced) {
            // Wallet has peers but the bloom-filter rescan hasn't finished
            // yet. Sending now would build the tx against an incomplete
            // UTXO set — change calculation, fee estimate, and even basic
            // balance can be wrong until the scan reaches chain tip.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0x33FFAA00), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Filled.HourglassEmpty,
                    contentDescription = null,
                    tint = Color(0xFFFFAA00),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.send_wait_for_sync),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFCC66)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        app.aroundtheblock.wallet.ui.components.AccountScanWaitNotice()

        // ── Confirm button ────────────────────────────────────────────────
        if (effectiveDdMode) {
            val ddCents = SendViewModel.parseUsdToCents(amountFiat) ?: -1L
            val ddValid = ddAddressValid == true && SendViewModel.ddAmountReviewable(ddCents, ddBalance, ddGateWaits)
            Button(
                // Gate DD sends behind the same confirm + biometric flow as DGB
                // (finality parity) instead of broadcasting straight from the tap.
                // The amount is read here, once, and review builds the transfer to read its fee; the
                // dialog and the send use the approval, which carries that fee.
                onClick = reviewDigiDollar,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                enabled = !ddSending && !ddReviewing && ddApproved == null && canSend && ddValid,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) {
                if (ddSending || ddReviewing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    // Review builds the transfer to read its fee ("Preparing…"); then it goes out ("Broadcasting…").
                    Text(stringResource(if (ddSending) R.string.send_broadcasting else R.string.send_preparing))
                } else {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null,
                         modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.send_title_dd), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        } else {
            val isSending = sendState is SendState.Sending
            Button(
                onClick = { viewModel.requestConfirm() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                enabled = !isSending && !quoting && canSend,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) {
                if (isSending || quoting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(if (isSending) R.string.send_broadcasting else R.string.send_preparing))
                } else {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null,
                         modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.send_review), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }

            // The inline error line lived here. It is now a blocking overlay — see the failure
            // overlay at the top of SendScreen.
        }
    }
}

// ── Confirmation dialog ──────────────────────────────────────────────────────

@Composable
private fun SendConfirmationDialog(
    address: String,
    /** The name saved for [address], shown above it; null for none. */
    contactName: String?,
    amountDgb: String,
    amountFiat: String,
    /** The fee of the transaction review built: the fee signed. */
    feeEstimate: Long,
    /** The custom total typed, when the transaction pays more than it; null otherwise. */
    raisedFromSats: Long?,
    /** A waiting send's "You asked for this send on …" (TX-QUEUE PR 6); null otherwise. */
    askedLine: String? = null,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    // Its own window: obscured touches refused, no screenshots or snapshots, overlays hidden.
    SensitiveDialog(onDismissRequest = onCancel) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                // Scrolls, so the warning for a retired address can never push the box or Send out of reach.
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.send_dialog_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )

                Spacer(modifier = Modifier.height(20.dp))

                askedLine?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
                }
                contactName?.let { app.aroundtheblock.wallet.ui.contacts.ContactNameRow(it) }
                ConfirmRow(label = stringResource(R.string.send_to), value = address) // FULL address — never truncated
                ConfirmRow(label = stringResource(R.string.send_amount), value = "$amountDgb DGB")
                if (amountFiat.isNotBlank()) {
                    ConfirmRow(label = stringResource(R.string.send_approx_usd_label), value = "$$amountFiat")
                }
                // Whole satoshis to text with no binary fraction in between, and a dot in every
                // language — the spelling the amount row above uses.
                val feeDgb = java.math.BigDecimal.valueOf(feeEstimate, 8)
                ConfirmRow(
                    label = stringResource(R.string.send_network_fee_row),
                    value = String.format(java.util.Locale.US, "%.8f DGB", feeDgb)
                )
                // A custom fee the transaction pays more than: said beside the fee, never shown as the lower figure.
                raisedFromSats?.let { typed ->
                    Text(
                        text = stringResource(R.string.send_fee_raised, app.aroundtheblock.wallet.core.model.DgbAmount.format(typed)),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFA000),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                    )
                }

                var retiredConfirmed by remember(address) { mutableStateOf(false) }
                RetiredAddressConfirm(
                    address = address,
                    confirmed = retiredConfirmed,
                    onConfirmedChange = { retiredConfirmed = it },
                )

                Spacer(modifier = Modifier.height(8.dp))

                HorizontalDivider()

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.send_verify_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(20.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f),
                        enabled = retiredSendAllowed(address, retiredConfirmed),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(stringResource(R.string.send_send), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun DigiDollarConfirmationDialog(
    address: String,
    /** The name saved for [address], shown above it; null for none. */
    contactName: String?,
    amountUsd: String,
    /** The fee of the transfer review built: the fee signed. */
    feeSats: Long,
    /** A waiting send's "You asked for this send on …" (TX-QUEUE PR 9); null otherwise. */
    askedLine: String?,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    // Its own window: obscured touches refused, no screenshots or snapshots, overlays hidden.
    SensitiveDialog(onDismissRequest = onCancel) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                // Scrolls, so the warning for a retired address can never push the box or Send out of reach.
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.send_dd_dialog_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )

                Spacer(modifier = Modifier.height(20.dp))

                askedLine?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
                }
                contactName?.let { app.aroundtheblock.wallet.ui.contacts.ContactNameRow(it) }
                ConfirmRow(label = stringResource(R.string.send_to), value = address) // FULL address — never truncated
                ConfirmRow(label = stringResource(R.string.send_amount), value = stringResource(R.string.send_amount_dd, amountUsd))
                // The fee of the transfer review built — its inputs minus its outputs — which is the fee
                // signed: native code refuses to sign the transfer at any other. An exact number, spelled
                // like the DGB confirmation's fee row: a dot in every language.
                val ddFeeDgb = java.math.BigDecimal.valueOf(feeSats, 8)
                ConfirmRow(
                    label = stringResource(R.string.send_network_fee_row),
                    value = String.format(java.util.Locale.US, "%.8f DGB", ddFeeDgb)
                )

                var retiredConfirmed by remember(address) { mutableStateOf(false) }
                RetiredAddressConfirm(
                    address = address,
                    confirmed = retiredConfirmed,
                    onConfirmedChange = { retiredConfirmed = it },
                )

                Spacer(modifier = Modifier.height(8.dp))

                HorizontalDivider()

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.send_verify_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(20.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f),
                        enabled = retiredSendAllowed(address, retiredConfirmed),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(stringResource(R.string.send_send), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmRow(label: String, value: String) {
    Column(modifier = Modifier
        .fillMaxWidth()
        .padding(vertical = 6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

// ── Outcome screens ──────────────────────────────────────────────────────────
// Failure and success are both full-screen and both must be dismissed. That symmetry is the
// point: see SendFailureScreen.

/**
 * A send that did not go out, shown with the same prominence as one that did.
 *
 * Blocking and dismissible on purpose: an outcome the user can walk past without noticing is an
 * outcome they will assume went the other way. [app.aroundtheblock.wallet.core.send.SendFailure] decides what
 * happened and whether trying again could help; this only renders it.
 */
@Composable
private fun SendFailureScreen(
    failure: app.aroundtheblock.wallet.core.send.SendFailure,
    onDismiss: () -> Unit,
) {
    // Switched on the enum rather than the guidance key: string literals in UI code are what the
    // untranslated-literal gate is looking for, and matching on a key would have meant teaching
    // that gate to ignore exactly the kind of literal it exists to catch.
    val guidance = when (failure.kind) {
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.INSUFFICIENT -> stringResource(R.string.send_fail_insufficient_fee)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.BROADCAST -> stringResource(R.string.send_fail_broadcast)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.SIGNING -> stringResource(R.string.send_fail_signing)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.ADDRESS -> stringResource(R.string.send_fail_address)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.AMOUNT -> stringResource(R.string.send_fail_amount)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.SEND_GATE -> {
            val context = androidx.compose.ui.platform.LocalContext.current
            androidx.compose.runtime.remember(failure) {
                app.aroundtheblock.wallet.ui.components.sendGateRefusedMessage(context)
            }
        }
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.UNSURE -> stringResource(R.string.send_fail_unsure)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.HELD_ALREADY -> stringResource(R.string.send_fail_held_already)
        app.aroundtheblock.wallet.core.send.SendFailure.Kind.UNKNOWN -> stringResource(R.string.send_fail_unknown)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = null,
            tint = DigiByteRed,
            modifier = Modifier.size(72.dp)
        )

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = stringResource(if (failure.nothingSent) R.string.send_fail_title else R.string.send_fail_unsure_title),
            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(16.dp))

        // Said plainly, because the first thing anyone needs to know is that their coins did not
        // move and are still theirs. Never for a send that may still go out (TX-QUEUE design 5.6).
        if (failure.nothingSent) {
            Text(
                text = stringResource(R.string.send_fail_nothing_sent),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = guidance,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        // The raw reason, kept for the failures nobody anticipated — it is what a bug report has
        // to contain, and it is the only clue when the classification falls through to UNKNOWN.
        if (failure.kind == app.aroundtheblock.wallet.core.send.SendFailure.Kind.UNKNOWN) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = failure.rawReason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(32.dp))

        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text(
                text = stringResource(
                    if (failure.retryable) R.string.send_fail_try_again else R.string.common_done
                ),
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * A send that went out: "Sent" when a peer has taken it ([relayed]), otherwise "sent, not yet
 * relayed" — broadcast, with no peer's word yet, and never presented as sent.
 */
@Composable
private fun SendSuccessScreen(txid: String, relayed: Boolean, onDone: () -> Unit) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = if (relayed) Icons.Default.CheckCircle else Icons.Default.HourglassEmpty,
            contentDescription = stringResource(if (relayed) R.string.send_success else R.string.send_not_relayed_title),
            tint = if (relayed) DigiByteGreen else Color(0xFFFFA000),
            modifier = Modifier.size(72.dp)
        )

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = stringResource(if (relayed) R.string.send_sent_title else R.string.send_not_relayed_title),
            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )

        if (!relayed) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.send_not_relayed_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.send_txid_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(8.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Text(
                text = txid,
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = DigiByteAccent
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        TextButton(onClick = {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cb?.setPrimaryClip(android.content.ClipData.newPlainText("txid", txid))
        }) {
            Icon(Icons.Default.ContentCopy, contentDescription = null,
                 modifier = Modifier.size(16.dp), tint = DigiByteAccent)
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.send_copy_txid), color = DigiByteAccent)
        }

        Spacer(modifier = Modifier.height(32.dp))

        Button(
            onClick = onDone,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(stringResource(R.string.common_done), fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
    }
}
