package app.aroundtheblock.wallet.ui.asset

import android.content.ClipboardManager
import android.content.Context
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
import app.aroundtheblock.wallet.core.model.AssetQuantity
import app.aroundtheblock.wallet.core.model.OwnedAsset
import app.aroundtheblock.wallet.ui.components.CONFIRM_NAME_MAX
import app.aroundtheblock.wallet.ui.components.SensitiveDialog
import app.aroundtheblock.wallet.ui.components.quotedAssetName
import app.aroundtheblock.wallet.ui.components.RetiredAddressConfirm
import app.aroundtheblock.wallet.ui.components.retiredSendAllowed
import app.aroundtheblock.wallet.ui.components.rememberSpendAuth
import kotlinx.coroutines.launch
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteGreen
import app.aroundtheblock.wallet.ui.theme.DigiByteNavy
import app.aroundtheblock.wallet.ui.theme.DigiByteRed
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.ui.components.keyboardPadding

@Composable
fun AssetSendScreen(
    assetId: String,
    onNavigateBack: () -> Unit,
    prefillAddress: String = "",
    /**
     * Whole units of the asset named by a `digibyte:…?assetId=&assetAmount=` transfer request — the
     * integer the request carried, never text. The view model writes the quantity field from it.
     */
    requestedUnits: Long? = null,
    onScanQr: () -> Unit = {},
    /** TX-QUEUE PR 6: "Review" in the waiting send's sheet. */
    onReviewWaitingSend: (app.aroundtheblock.wallet.core.send.WaitingSend) -> Unit = {},
    /** TX-QUEUE PR 9: opened from the waiting send's Review (design 5.4 (e)). */
    reviewWaiting: Boolean = false,
    viewModel: AssetViewModel = hiltViewModel(),
    contactsViewModel: app.aroundtheblock.wallet.ui.contacts.ContactsViewModel = hiltViewModel(),
) {
    // The user's names for addresses, as on the Send screen: nothing that reviews or sends reads them.
    val contacts by contactsViewModel.records.collectAsStateWithLifecycle()
    var choosingContact by remember { mutableStateOf(false) }
    val contactEditor = remember { app.aroundtheblock.wallet.ui.contacts.ContactEditorState() }
    app.aroundtheblock.wallet.ui.contacts.ContactEditor(contactEditor, contactsViewModel::save)
    // TX-QUEUE PR 6 (design 5.4 (b), 5.5): while a send is waiting, an asset send is refused before its form.
    val fromRequest by viewModel.fromRequest.collectAsStateWithLifecycle()
    val savedHere by viewModel.savedHere.collectAsStateWithLifecycle()
    if (!reviewWaiting && fromRequest == null) {
        app.aroundtheblock.wallet.ui.components.WaitingSendEntryGate(savedHere, onOk = onNavigateBack, onReview = onReviewWaitingSend)
    }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    // TX-QUEUE PR 9: the waiting send this screen reviews, what holds a send back, and the request's own notices.
    LaunchedEffect(assetId, reviewWaiting) { viewModel.open(assetId, reviewWaiting) }
    val requestNoticeStep = remember { app.aroundtheblock.wallet.ui.components.RequestNoticeStep() }
    requestNoticeStep.pending?.let { app.aroundtheblock.wallet.ui.components.RequestNoticesDialog(it) }
    val hold by viewModel.hold.collectAsStateWithLifecycle()
    app.aroundtheblock.wallet.ui.components.SendHoldDialogs(
        hold = hold,
        onStore = { viewModel.storeOffered(it) },
        onClose = { viewModel.closeHold() },
        onLeave = onNavigateBack,
        onRemove = { coroutineScope.launch { if (viewModel.removeRequest()) onNavigateBack() } },
    )
    val spendAuth = rememberSpendAuth()
    spendAuth.Dialogs()
    // Hoisted: used inside the confirm lambda, which is not composable.
    val authTitle = stringResource(R.string.send_confirm_title)
    val authSubtitle = stringResource(R.string.send_auth_subtitle)

    LaunchedEffect(assetId) {
        viewModel.selectAsset(assetId)
    }

    val asset by viewModel.selectedAsset.collectAsStateWithLifecycle()
    val sendState by viewModel.sendState.collectAsStateWithLifecycle()
    val approval by viewModel.approval.collectAsStateWithLifecycle()
    val ruleCheck by viewModel.ruleCheck.collectAsStateWithLifecycle()
    val refusedRuleBound = stringResource(R.string.as_refused_rule_bound)
    val refusedUnknown = stringResource(R.string.as_refused_rules_unknown)
    val refusedUnverified = stringResource(R.string.as_refused_holding_unverified)
    val refusedUnconfirmed = stringResource(R.string.as_refused_holding_unconfirmed)
    // Hoisted: used inside onClick lambdas and non-composable string fallbacks.
    val errRecipient = stringResource(R.string.as_err_recipient)
    val errQuantity = stringResource(R.string.as_err_quantity)
    val errRescaled = stringResource(R.string.as_quantity_rescaled)
    val isCustomFee by viewModel.isCustomFee.collectAsStateWithLifecycle()
    val customFeeInput by viewModel.customFeeInput.collectAsStateWithLifecycle()
    val estimatedFeeSat by viewModel.estimatedFeeSat.collectAsStateWithLifecycle()
    // Review plans the transfer so the confirmation can show its real fee; one tap at a time.
    val planning by viewModel.planning.collectAsStateWithLifecycle()
    val feeWarning by viewModel.feeWarning.collectAsStateWithLifecycle()

    // Kept on the way to the scanner and back, as the Send screen's view model keeps its own.
    var recipientAddress by rememberSaveable { mutableStateOf("") }
    var quantityInput by remember { mutableStateOf("") }
    var addressError by remember { mutableStateOf<String?>(null) }
    var quantityError by remember { mutableStateOf<String?>(null) }

    // Pre-fill the recipient from a scanned QR (routed back via the shared
    // qr_scanner → asset_send?address=…), once: see the Send screen. The amount is the view model's, delivered once too
    // ([RequestedAssetQuantity]).
    var prefillUsed by rememberSaveable(prefillAddress) { mutableStateOf(false) }
    LaunchedEffect(prefillAddress) {
        if (prefillUsed) return@LaunchedEffect
        prefillUsed = true
        if (prefillAddress.isNotBlank()) {
            recipientAddress = prefillAddress
            addressError = null
        }
    }

    // What the screen should actually be showing. Extracted to core/asset so the rule
    // is unit-tested rather than only observable by sending a real asset on a device —
    // which is how the "still spinning after a successful send" report was found.
    val screenState = assetSendScreenStateOf(sendState, assetLoaded = asset != null)
    // Nothing to do but wait while the send is out ([mayLeave]); the card says what for. Any result gives Back its use again.
    androidx.activity.compose.BackHandler(enabled = !screenState.mayLeave) {}

    // ── Confirmation dialog ───────────────────────────────────────────────
    // Quantity, recipient and fee all come from the approval made at Review, and that same object
    // is what the send receives: the fields are not read again once the dialog is up. The view
    // model closes it when the send ends, so the result banner below the form is what remains.
    val shownAsset = asset
    val approved = approval
    // The markers and total of the plan this approval was opened with; never another's.
    val planned by viewModel.plannedCost.collectAsStateWithLifecycle()
    // Gone once the send is out: from then on there is nothing to cancel, and the screen itself says that it is sending.
    if (approved != null && shownAsset != null && sendState !is AssetViewModel.SendState.Sending) {
        AssetSendConfirmDialog(
            asset = shownAsset,
            recipientAddress = approved.address,
            contactName = app.aroundtheblock.wallet.ui.contacts.contactName(contacts, approved.address),
            quantityText = approved.amountText,
            quantityUnits = approved.units,
            quantityDivisibility = approved.divisibility,
            feeSats = approved.feeEstimateSats,
            plannedCost = planned?.takeIf { it.approval === approved }?.cost,
            raisedFromSats = planned?.takeIf { it.approval === approved }?.raisedFromSats,
            askedLine = fromRequest?.let { stringResource(R.string.waiting_asked_on, app.aroundtheblock.wallet.ui.components.waitingTime(context, it.askedAtMs)) },
            onConfirm = {
                coroutineScope.launch {
                    val activity = context as? androidx.fragment.app.FragmentActivity
                    // PR 9: the gate asked again, then a waiting send's own notices, before the PIN prompt (design 5.7, 8.4).
                    val before = viewModel.beforePrompt(approved, requestNoticeStep)
                    if (before == app.aroundtheblock.wallet.ui.components.BeforePrompt.REMOVED) onNavigateBack()
                    if (before != app.aroundtheblock.wallet.ui.components.BeforePrompt.GO_ON) return@launch
                    if (spendAuth.authorizeSpend(activity, authTitle, authSubtitle, fromRequest = viewModel.requestIdOf(approved))) {
                        viewModel.sendAssetTransfer(approved)
                    } else {
                        viewModel.cancelConfirm()
                    }
                }
            },
            onCancel = { viewModel.cancelConfirm() }
        )
    }

    // ── Contacts, over the form ───────────────────────────────────────────
    if (choosingContact) {
        app.aroundtheblock.wallet.ui.contacts.ContactsScreen(
            onNavigateBack = { choosingContact = false },
            pickFor = app.aroundtheblock.wallet.ui.contacts.PickFor.ASSET,
            onPick = { picked, _ ->
                choosingContact = false
                recipientAddress = picked
                addressError = null
            },
            viewModel = contactsViewModel,
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .keyboardPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        // ── Top bar ──────────────────────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onNavigateBack, enabled = screenState.mayLeave) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
            }
            Text(
                text = stringResource(R.string.as_send_title),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // ── Terminal result banner (success / failure) ───────────────────
        when (val s = sendState) {
            is AssetViewModel.SendState.Success -> SendResultBanner(
                success = true,
                title = stringResource(R.string.as_broadcast),
                detail = "txid ${s.txid.take(12)}…${s.txid.takeLast(8)}",
                onDismiss = { viewModel.resetSendState() }
            )
            is AssetViewModel.SendState.NotYetRelayed -> SendResultBanner(
                success = false,
                title = stringResource(R.string.send_not_relayed_title),
                detail = stringResource(R.string.send_not_relayed_body),
                onDismiss = { viewModel.resetSendState() }
            )
            is AssetViewModel.SendState.Failure -> SendResultBanner(
                success = false,
                title = stringResource(R.string.as_send_failed),
                detail = s.message,
                onDismiss = { viewModel.resetSendState() }
            )
            // Taken back but it may still go out, or held already by an earlier try (design 5.6): not "Send failed", and no retry.
            is AssetViewModel.SendState.Unsure -> SendResultBanner(
                success = false,
                title = stringResource(R.string.send_fail_unsure_title),
                detail = stringResource(if (s.heldAlready) R.string.send_fail_held_already else R.string.send_fail_unsure),
                onDismiss = { viewModel.resetSendState() }
            )
            is AssetViewModel.SendState.Refused -> SendResultBanner(
                success = false,
                title = stringResource(R.string.as_send_failed),
                detail = when (s.reason) {
                    app.aroundtheblock.wallet.core.SendRefusal.RULE_BOUND_ASSET -> refusedRuleBound
                    app.aroundtheblock.wallet.core.SendRefusal.RULES_UNKNOWN -> refusedUnknown
                    app.aroundtheblock.wallet.core.SendRefusal.ASSET_HOLDING_UNVERIFIED -> refusedUnverified
                    app.aroundtheblock.wallet.core.SendRefusal.ASSET_HOLDING_UNCONFIRMED -> refusedUnconfirmed
                    app.aroundtheblock.wallet.core.SendRefusal.ASSET_SCALE_CHANGED -> stringResource(R.string.waiting_asset_not_read)
                    app.aroundtheblock.wallet.core.SendRefusal.SEND_GATE -> {
                        val context = androidx.compose.ui.platform.LocalContext.current
                        androidx.compose.runtime.remember(s) {
                            app.aroundtheblock.wallet.ui.components.sendGateRefusedMessage(context)
                        }
                    }
                    app.aroundtheblock.wallet.core.SendRefusal.ASSET_SPANS_ADDRESSES -> stringResource(
                        R.string.as_refused_spans_addresses,
                        java.math.BigDecimal.valueOf(s.limit ?: 0L)
                            .movePointLeft(asset?.metadata?.decimals ?: 0)
                            .stripTrailingZeros().toPlainString(),
                    )
                },
                onDismiss = { viewModel.resetSendState() }
            )
            else -> {}
        }
        if (sendState !is AssetViewModel.SendState.Idle) {
            Spacer(modifier = Modifier.height(16.dp))
        }

        // A completed send is TERMINAL. Previously the form stayed populated and re-armed
        // underneath the success banner, so the screen read as an invitation to send the
        // same transaction again — and the section below showed a permanent spinner,
        // because the asset it was "loading" had just been sent away and would never come
        // back. Show the way out instead, and stop rendering the form entirely.
        if (screenState == app.aroundtheblock.wallet.core.asset.AssetSendScreenState.DONE) {
            Button(
                onClick = {
                    viewModel.resetSendState()
                    onNavigateBack()
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteAccent),
            ) {
                Text(stringResource(R.string.common_done), fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            return@Column
        }

        if (screenState == app.aroundtheblock.wallet.core.asset.AssetSendScreenState.SENDING) {
            AssetSendingCard(approved, contactName = approved?.let { app.aroundtheblock.wallet.ui.contacts.contactName(contacts, it.address) })
            return@Column
        }

        // ── Asset info header ────────────────────────────────────────────
        asset?.let { ownedAsset ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Stars,
                        contentDescription = null,
                        tint = DigiByteAccent,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = ownedAsset.metadata?.name
                                ?: ownedAsset.assetId.take(12) + "…",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.as_balance, formatAssetQuantity(ownedAsset.quantity, ownedAsset.metadata?.decimals ?: 0)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── Recipient address ─────────────────────────────────────────
            Text(
                text = stringResource(R.string.send_recipient_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))

            val addressBorderColor = when {
                addressError != null -> DigiByteRed
                recipientAddress.isNotBlank() && addressError == null -> DigiByteGreen
                else -> MaterialTheme.colorScheme.outline
            }

            OutlinedTextField(
                value = recipientAddress,
                onValueChange = {
                    recipientAddress = it
                    addressError = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, addressBorderColor, RoundedCornerShape(8.dp)),
                placeholder = {
                    Text(stringResource(R.string.send_hint_dgb), color = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                trailingIcon = {
                    Row {
                        IconButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val text = cb?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                            if (text.isNotBlank()) {
                                recipientAddress = text
                                addressError = null
                            }
                        }) {
                            Icon(
                                Icons.Default.ContentPaste,
                                contentDescription = stringResource(R.string.send_paste),
                                tint = DigiByteAccent
                            )
                        }
                        IconButton(onClick = onScanQr) {
                            Icon(
                                Icons.Default.QrCodeScanner,
                                contentDescription = stringResource(R.string.send_scan_qr),
                                tint = DigiByteAccent
                            )
                        }
                    }
                },
                isError = addressError != null,
                singleLine = true,
                shape = RoundedCornerShape(8.dp)
            )

            if (addressError != null) {
                Text(
                    text = addressError!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteRed,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                )
            }

            // The kind an asset can be sent to: a DigiDollar address is not offered for saving here.
            val recipientIsDgb = remember(recipientAddress) {
                app.aroundtheblock.wallet.core.records.ContactAddress.kindOf(recipientAddress) == app.aroundtheblock.wallet.core.records.Contact.Kind.DGB
            }
            app.aroundtheblock.wallet.ui.contacts.ContactActions(
                contacts, recipientAddress, valid = recipientIsDgb, canChoose = !planning,
                onSave = { contactEditor.openFor(recipientAddress, it) },
                onChoose = { choosingContact = true },
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── Quantity input ────────────────────────────────────────────
            val decimals = ownedAsset.metadata?.decimals ?: 0

            // Pre-fill the quantity from an asset transfer request. Pre-filled, NOT locked: the
            // request is untrusted input, so the user must still be able to see and change what
            // leaves their wallet before signing. The request names whole units; the text is
            // written from them at the divisibility this form reads the field with, and written
            // again if that divisibility changes while the field is still the request's. From
            // the first edit the field is the user's text: if the divisibility it was typed at is
            // then corrected, the field is emptied and says why, never read at the new one.
            LaunchedEffect(requestedUnits, decimals) {
                viewModel.requestedQuantity.deliver(requestedUnits)
                viewModel.requestedQuantity.fieldText(decimals)?.let {
                    quantityError = if (it.isEmpty() && quantityInput.isNotEmpty()) errRescaled else null
                    quantityInput = it
                }
            }
            Text(
                text = stringResource(R.string.as_quantity),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))

            // What the quantity field names as it is typed, in whole units: worded by the
            // field's suffix and costed by the preview below. Review reads the field itself.
            val typedUnits = AssetQuantity.parse(quantityInput, decimals)

            OutlinedTextField(
                value = quantityInput,
                onValueChange = {
                    quantityInput = it
                    quantityError = null
                    viewModel.requestedQuantity.edited(decimals)
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = {
                    Text(
                        if (decimals > 0) "0.${"0".repeat(decimals)}" else "0",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                trailingIcon = {
                    // Max — convenience for sending the entire balance.
                    // Written by the formatter whose text the quantity
                    // parser reads back as the same whole units, so
                    // MAX → Review is exact.
                    TextButton(
                        onClick = {
                            quantityInput = AssetQuantity.format(ownedAsset.quantity, decimals)
                            quantityError = null
                            viewModel.requestedQuantity.edited(decimals)
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    ) {
                        Text(
                            stringResource(R.string.send_max),
                            color = DigiByteAccent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                },
                suffix = {
                    Text(
                        // Never the issuer's text: it stands right after the number.
                        text = tokensNoun(typedUnits ?: 0L, decimals),
                        color = DigiByteAccent,
                        fontWeight = FontWeight.Bold
                    )
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (decimals > 0) KeyboardType.Decimal else KeyboardType.Number
                ),
                isError = quantityError != null,
                singleLine = true,
                shape = RoundedCornerShape(8.dp)
            )

            if (quantityError != null) {
                Text(
                    text = quantityError!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteRed,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── DGB network fee ───────────────────────────────────────────
            // An asset send is a regular DGB transaction (pins an asset UTXO
            // + carries an OP_RETURN marker), so the fee is a regular DGB
            // fee: default 100 sat/byte (min relay, ~15s confirm) with an
            // optional custom TOTAL-DGB override — identical UX to Send DGB.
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
            Text(
                text = stringResource(R.string.as_fee_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
            )

            if (isCustomFee) {
                OutlinedTextField(
                    value = customFeeInput,
                    onValueChange = { viewModel.customFeeInput.value = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("0.00040000") },
                    suffix = { Text("DGB", color = DigiByteAccent, fontWeight = FontWeight.Bold) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    shape = RoundedCornerShape(8.dp),
                    isError = feeWarning is AssetFeeWarning.ZeroFee
                )
            } else {
                // No figure here: the fee is the planned transfer's, which the confirmation shows.
                Text(
                    text = stringResource(R.string.send_fee_exact_at_review),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            when (feeWarning) {
                is AssetFeeWarning.ZeroFee -> Text(
                    text = stringResource(R.string.send_fee_required),
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteRed
                )
                is AssetFeeWarning.None -> Text(
                    text = stringResource(R.string.send_confirms_15s),
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteGreen
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── Transfer rules ────────────────────────────────────────────
            TransferRuleCard(state = ruleCheck, onRetry = { viewModel.retryRuleCheck() })
            if (ruleCheck != app.aroundtheblock.wallet.core.asset.rules.RuleCheckState.NONE) {
                Spacer(modifier = Modifier.height(16.dp))
            }

            // ── DGB cost preview ─────────────────────────────────────────
            // Updates as the user types quantity / edits the fee so the DGB
            // outflow is visible before the confirm dialog ever opens. Nothing is
            // planned yet, so no asset-change marker is claimed here; the
            // confirmation shows the planned one.
            CostPreviewCard(
                units = typedUnits,
                ownedAsset = ownedAsset,
                decimals = decimals,
                feeSats = estimatedFeeSat,
                cost = null,
            )

            Spacer(modifier = Modifier.height(28.dp))

            // ── Review button ─────────────────────────────────────────────
            app.aroundtheblock.wallet.ui.components.AccountScanWaitNotice()
            Button(
                onClick = {
                    if (recipientAddress.isBlank()) addressError = errRecipient
                    // The one place the quantity text is read for a send. What it names becomes
                    // the approval the confirmation is drawn from and the send receives — or,
                    // when it names no quantity of this asset, the field's error.
                    if (!viewModel.requestConfirm(recipientAddress, quantityInput)) {
                        quantityError = errQuantity
                    }
                },
                enabled = ruleCheck.allowsSend && !planning,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.send_review), fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
        } ?: run {
            // Only reachable in LOADING now — the DONE case returns above, so this can no
            // longer spin forever over an asset that was successfully sent away.
            Box(
                modifier = Modifier.fillMaxWidth().padding(48.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = DigiByteAccent)
            }
        }
    }
}

// ── Confirmation dialog ──────────────────────────────────────────────────────

@Composable
private fun AssetSendConfirmDialog(
    asset: OwnedAsset,
    recipientAddress: String,
    /** The name saved for [recipientAddress], shown above it; null for none. */
    contactName: String?,
    /** The approved quantity, written out from [quantityUnits] — never the text that was typed. */
    quantityText: String,
    /** The approved quantity in whole asset units: what the send receives. */
    quantityUnits: Long,
    /** The divisibility the approval was read at: what [quantityText] is written at. */
    quantityDivisibility: Int,
    feeSats: Long,
    /** The markers and fee of the transfer as planned for this approval. */
    plannedCost: AssetSendCost?,
    /** The custom total typed, when the planned transfer pays more than it; null otherwise. */
    raisedFromSats: Long?,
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
                    text = stringResource(R.string.as_confirm_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )

                Spacer(modifier = Modifier.height(20.dp))

                askedLine?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
                }
                // The issuer's text is quoted, bounded and in a row of its own: never beside the quantity, which its
                // digits could be read into.
                AssetConfirmRow(
                    label = stringResource(R.string.as_asset),
                    value = quotedAssetName(
                        asset.metadata?.name?.takeIf { it.isNotBlank() } ?: asset.metadata?.symbol.orEmpty(), asset.assetId,
                        max = CONFIRM_NAME_MAX,
                    ),
                )
                // In full: a name is the issuer's to choose, and two assets can have the same one.
                AssetConfirmRow(label = stringResource(R.string.ad_asset_id), value = asset.assetId)
                AssetConfirmRow(
                    label = stringResource(R.string.as_quantity),
                    value = quantityText + " " + tokensNoun(quantityUnits, quantityDivisibility),
                )
                contactName?.let { app.aroundtheblock.wallet.ui.contacts.ContactNameRow(it) }
                // Full address — never truncated per security requirement
                AssetConfirmRow(label = stringResource(R.string.send_to), value = recipientAddress)
                AssetConfirmRow(
                    label = stringResource(R.string.send_network_fee_row),
                    value = String.format("%.8f DGB", feeSats / 100_000_000.0)
                )
                // A custom fee the transfer pays more than: said beside the fee, never shown as the lower figure.
                raisedFromSats?.let { typed ->
                    Text(
                        text = stringResource(R.string.send_fee_raised, app.aroundtheblock.wallet.core.model.DgbAmount.format(typed)),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFA000),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                CostPreviewCard(
                    units = quantityUnits,
                    ownedAsset = asset,
                    decimals = quantityDivisibility,
                    feeSats = feeSats,
                    cost = plannedCost,
                )

                var retiredConfirmed by remember(recipientAddress) { mutableStateOf(false) }
                RetiredAddressConfirm(
                    address = recipientAddress,
                    confirmed = retiredConfirmed,
                    onConfirmedChange = { retiredConfirmed = it },
                )

                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.as_verify_warning),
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
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f),
                        enabled = retiredSendAllowed(recipientAddress, retiredConfirmed),
                        colors = ButtonDefaults.buttonColors(containerColor = DigiByteBlue)
                    ) {
                        Text(stringResource(R.string.as_confirm), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

// ── Terminal result banner (success/failure) ────────────────────────────────

@Composable
private fun SendResultBanner(
    success: Boolean,
    title: String,
    detail: String,
    onDismiss: () -> Unit,
) {
    val bg = if (success) DigiByteGreen.copy(alpha = 0.15f) else DigiByteRed.copy(alpha = 0.15f)
    val accent = if (success) DigiByteGreen else DigiByteRed
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = bg),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (success) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = accent,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 16.sp,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.common_dismiss), tint = accent)
            }
        }
    }
}

/** What the screen shows for [sendState]: the core's rule, asked in one place. */
internal fun assetSendScreenStateOf(
    sendState: AssetViewModel.SendState,
    assetLoaded: Boolean,
): app.aroundtheblock.wallet.core.asset.AssetSendScreenState = app.aroundtheblock.wallet.core.asset.AssetSendScreenState.of(
    sendSucceeded = sendState is AssetViewModel.SendState.Success || sendState is AssetViewModel.SendState.NotYetRelayed,
    assetLoaded = assetLoaded,
    sendMayHaveGone = sendState is AssetViewModel.SendState.Unsure,
    sending = sendState is AssetViewModel.SendState.Sending,
)

// ── An approved send that is out ─────────────────────────────────────────────

/** Drawn from the approval alone: the wallet may already have marked the asset's coins spent, and hold none of it. */
@Composable
private fun AssetSendingCard(approved: app.aroundtheblock.wallet.core.model.ApprovedSend.Asset?, contactName: String?) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = DigiByteAccent)
        Spacer(modifier = Modifier.height(16.dp))
        Text(stringResource(R.string.as_sending), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.as_sending_wait),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        approved?.let {
            Spacer(modifier = Modifier.height(16.dp))
            AssetConfirmRow(label = stringResource(R.string.ad_asset_id), value = it.assetId)
            AssetConfirmRow(label = stringResource(R.string.as_quantity), value = it.amountText + " " + tokensNoun(it.units, it.divisibility))
            contactName?.let { name -> app.aroundtheblock.wallet.ui.contacts.ContactNameRow(name) }
            AssetConfirmRow(label = stringResource(R.string.send_to), value = it.address)
        }
    }
}

/** A row of the confirmation. It wraps and is never cut: this is the last look before a send that cannot be undone. */
@Composable
private fun AssetConfirmRow(label: String, value: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ── Helpers ──────────────────────────────────────────────────────────────────

// The cost preview's marker value comes from AssetSendCost (the planner's own DA_MARKER_SATS), so
// the preview cannot drift from the on-chain marker.

/**
 * Card showing the DGB outflow breakdown for the in-progress send.
 *
 * With [cost] — the transfer as planned, in the confirmation — every line is the plan's: the
 * recipient's marker, the asset-change marker the plan emits, the fee it pays, and their total.
 * Without one — on the form, before anything is planned — the card shows the two markers every
 * send emits (the planner always ends with the asset-change marker to the source address) and the
 * estimated fee ([AssetSendCost.beforePlan]).
 *
 * Doesn't account for DGB-fee-input contribution (the marker sats already in
 * the asset UTXO partly fund the new markers); that's a wash from the user's
 * perspective and complicates the display, so we surface gross outflow.
 *
 * [units] is the quantity in whole asset units, or null when there is none: on the form, what the
 * quantity field names as it is typed; in the confirmation, the approved units. It words the
 * "stays in your wallet" line, which is about the balance, not the markers.
 */
@Composable
private fun CostPreviewCard(
    units: Long?,
    ownedAsset: app.aroundtheblock.wallet.core.model.OwnedAsset,
    /** The scale quantities are written at: the approval's in the confirmation, the form's on the form. */
    decimals: Int,
    feeSats: Long,
    cost: AssetSendCost?,
) {
    val shown = cost ?: AssetSendCost.beforePlan(feeSats)
    val recipientMarkerSats = shown.recipientMarkerSats
    val changeMarkerSats = shown.changeMarkerSats
    val shownFeeSats = shown.feeSats
    val totalSats = shown.totalSats
    // What the balance keeps after the send: the displayed balance less the amount.
    val keptUnits = if (units != null && units > 0L) ownedAsset.quantity - units else 0L

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text = stringResource(R.string.as_cost_preview),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            CostRow(stringResource(R.string.as_recipient_marker), "${formatSats(recipientMarkerSats)} sats")
            if (changeMarkerSats > 0L) {
                CostRow(stringResource(R.string.as_change_marker), "${formatSats(changeMarkerSats)} sats")
            }
            CostRow(stringResource(R.string.as_network_fee_est), "≈ ${formatSats(shownFeeSats)} sats")
            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(6.dp))
            CostRow(
                label = stringResource(R.string.as_total_dgb),
                value = "≈ ${formatSats(totalSats)} sats (${formatDgb(totalSats)} DGB)",
                emphasize = true,
            )
            // Partial-transfer hint — shows the user what their balance keeps after
            // the send, worded for that quantity.
            if (keptUnits > 0L) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = pluralStringResource(
                        R.plurals.as_stays,
                        assetPluralCount(keptUnits, decimals),
                        AssetQuantity.format(keptUnits, decimals),
                        unitsNoun(keptUnits, decimals),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = DigiByteAccent,
                )
            }
        }
    }
}

@Composable
private fun CostRow(label: String, value: String, emphasize: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (emphasize) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (emphasize) FontWeight.SemiBold else FontWeight.Normal,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = if (emphasize) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (emphasize) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

private fun formatSats(sats: Long): String = "%,d".format(sats)
private fun formatDgb(sats: Long): String =
    java.text.DecimalFormat("0.########").format(sats / 100_000_000.0)
