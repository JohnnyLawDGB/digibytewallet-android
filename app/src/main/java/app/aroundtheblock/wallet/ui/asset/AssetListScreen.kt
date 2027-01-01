package app.aroundtheblock.wallet.ui.asset

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Stars
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.core.model.OwnedAsset
import app.aroundtheblock.wallet.ui.theme.DigiByteAccent
import app.aroundtheblock.wallet.ui.theme.DigiByteBlue
import app.aroundtheblock.wallet.ui.theme.DigiByteNavy
import androidx.compose.ui.res.stringResource
import app.aroundtheblock.wallet.R

@Composable
fun AssetListScreen(
    onNavigateBack: () -> Unit,
    onNavigateToAsset: (String) -> Unit,
    viewModel: AssetViewModel = hiltViewModel()
) {
    val assets by viewModel.ownedAssets.collectAsStateWithLifecycle()
    val indexStatus by viewModel.assetIndexStatus.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // ── Top bar ──────────────────────────────────────────────────────
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    brush = Brush.verticalGradient(
                        colors = listOf(DigiByteNavy, DigiByteBlue.copy(alpha = 0.85f))
                    )
                )
                .padding(top = 8.dp, bottom = 16.dp, start = 4.dp, end = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.common_back),
                        tint = MaterialTheme.colorScheme.onPrimary
                    )
                }
                Text(
                    text = stringResource(R.string.al_title),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // A state line, not an error: the index said it is behind, or could not be reached, so
        // what is listed below is the last known and stays; an output it has not reached appears
        // when it has. Unreachable (DS-FAIL-NOT-EMPTY) is "could not check", never "none".
        val indexNote = assetIndexNote(indexStatus)
        if (indexNote != null) {
            Text(
                text = stringResource(indexNote),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
            )
        }

        if (assets.isEmpty()) {
            // ── Empty state ───────────────────────────────────────────────
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Stars,
                        contentDescription = null,
                        tint = DigiByteAccent.copy(alpha = 0.4f),
                        modifier = Modifier.size(80.dp)
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        // With the index not answering, an empty list is not "none found": the
                        // wallet could not check its newest receipts (the note above says why).
                        text = stringResource(assetEmptyTitle(indexStatus)),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.al_none_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 22.sp
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    val context = androidx.compose.ui.platform.LocalContext.current
                    OutlinedButton(
                        onClick = {
                            app.aroundtheblock.wallet.ui.util.openExternalUrl(
                                context, "https://digiscope.me/assets/create",
                            )
                        },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = DigiByteAccent,
                        ),
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.al_create),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        } else {
            // ── Asset grid ────────────────────────────────────────────────
            Text(
                // Artifacts are ENUMERATED, not hidden. An asset whose issuer published no
                // metadata is still a real on-chain holding, and someone looking at a list of
                // unfamiliar short ids deserves to know how many of them are that — rather than
                // wondering which ones the wallet failed to load.
                text = buildString {
                    append(stringResource(R.string.al_count, assets.size))
                    val artifacts = assets.count {
                        app.aroundtheblock.wallet.core.asset.AssetDisplayLabel.of(
                            assetId = it.assetId,
                            hasMetadataRow = it.metadata != null,
                            name = it.metadata?.name,
                            documentPending = it.metadata?.documentPending == true,
                        ).kind == app.aroundtheblock.wallet.core.asset.AssetDisplayLabel.Kind.ARTIFACT
                    }
                    if (artifacts > 0) {
                        append(stringResource(R.string.al_artifacts, artifacts))
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(
                    start = 12.dp, end = 12.dp, bottom = 24.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(assets, key = { it.assetId }) { asset ->
                    AssetCard(
                        asset = asset,
                        onClick = {
                            viewModel.selectAsset(asset.assetId)
                            onNavigateToAsset(asset.assetId)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun AssetCard(
    asset: OwnedAsset,
    onClick: () -> Unit
) {
    // See AssetDisplayLabel: an asset whose issuer published NO metadata is a digital artifact,
    // not a failed lookup, and previously rendered as a bare truncated base58 id with no
    // subtitle at all — because the "metadata offline" hint was gated on the metadata row being
    // ABSENT, and an artifact's row exists (carrying on-chain supply) with only a null name.
    val label = app.aroundtheblock.wallet.core.asset.AssetDisplayLabel.of(
        assetId = asset.assetId,
        hasMetadataRow = asset.metadata != null,
        name = asset.metadata?.name,
        symbol = asset.metadata?.symbol,
        documentPending = asset.metadata?.documentPending == true,
    )
    val displayName = label.title
    val subtitle = label.subtitle
    val firstLetter = displayName.firstOrNull()?.uppercaseChar() ?: 'A'

    // Pick a deterministic accent color based on the asset ID hash
    val colorIndex = (asset.assetId.hashCode() and 0x7FFFFFFF) % assetIconColors.size
    val iconColor = assetIconColors[colorIndex]

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ── Icon / thumbnail ─────────────────────────────────────
            Box {
                AssetIcon(
                    imageUrl = asset.metadata?.imageUrl,
                    firstLetter = firstLetter,
                    iconColor = iconColor,
                    size = 56.dp
                )
                // Said, not offered: a file is played on the detail screen only.
                if (AssetMediaFiles.hasVideoOrSong(asset.metadata?.media.orEmpty())) {
                    Icon(
                        Icons.Default.PlayCircle,
                        contentDescription = stringResource(R.string.al_has_media),
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(20.dp)
                            .background(MaterialTheme.colorScheme.surface, CircleShape)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // ── Asset name ───────────────────────────────────────────
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            // ── Subtitle (symbol when known, offline hint otherwise) ─────
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    // Accent only for a published symbol. An artifact's "no name published" and
                    // a pending "metadata offline" are context, not identity, and shouldn't
                    // compete with the assets that do have a name.
                    color = if (label.kind == app.aroundtheblock.wallet.core.asset.AssetDisplayLabel.Kind.NAMED)
                                DigiByteAccent
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // ── Quantity chip ────────────────────────────────────────
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = DigiByteAccent.copy(alpha = 0.12f)
            ) {
                Text(
                    text = formatAssetQuantity(asset.quantity, asset.metadata?.decimals ?: 0),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = DigiByteAccent
                )
            }
        }
    }
}

private val assetIconColors = listOf(
    DigiByteAccent,
    androidx.compose.ui.graphics.Color(0xFF4CAF50),
    androidx.compose.ui.graphics.Color(0xFFFFA726),
    androidx.compose.ui.graphics.Color(0xFFAB47BC),
    androidx.compose.ui.graphics.Color(0xFFEF5350),
    androidx.compose.ui.graphics.Color(0xFF26C6DA),
    androidx.compose.ui.graphics.Color(0xFFFFCA28),
    androidx.compose.ui.graphics.Color(0xFF66BB6A),
)

/** Format a raw quantity with the asset's decimal places. */
internal fun formatAssetQuantity(quantity: Long, decimals: Int): String {
    if (decimals <= 0) return quantity.toString()
    val divisor = Math.pow(10.0, decimals.toDouble())
    val value = quantity / divisor
    return if (value == value.toLong().toDouble()) {
        value.toLong().toString()
    } else {
        String.format("%.${decimals}f", value).trimEnd('0').trimEnd('.')
    }
}

/**
 * The note the list shows beside its holdings for [status], or null for none. Catching up and
 * unreachable are both "the index has not told us yet": the holdings shown stay, and an empty
 * list is not "No DigiAssets found" (DS-FAIL-NOT-EMPTY).
 */
internal fun assetIndexNote(status: app.aroundtheblock.wallet.core.asset.AssetIndexStatus): Int? = when (status) {
    is app.aroundtheblock.wallet.core.asset.AssetIndexStatus.CatchingUp -> R.string.al_index_catching_up
    app.aroundtheblock.wallet.core.asset.AssetIndexStatus.Unreachable -> R.string.al_index_unreachable
    app.aroundtheblock.wallet.core.asset.AssetIndexStatus.Current -> null
}

/** The empty list's title for [status]: "none found" only when nothing says the index has not
 *  answered. Catching up has answered ("syncing"), so it is "not shown yet", not "could not be
 *  checked"; unreachable is "could not be checked". */
internal fun assetEmptyTitle(status: app.aroundtheblock.wallet.core.asset.AssetIndexStatus): Int = when (status) {
    is app.aroundtheblock.wallet.core.asset.AssetIndexStatus.CatchingUp -> R.string.al_none_catching_up
    app.aroundtheblock.wallet.core.asset.AssetIndexStatus.Unreachable -> R.string.al_none_unchecked
    app.aroundtheblock.wallet.core.asset.AssetIndexStatus.Current -> R.string.al_none
}
