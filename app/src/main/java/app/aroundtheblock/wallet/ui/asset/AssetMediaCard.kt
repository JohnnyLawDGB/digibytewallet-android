package app.aroundtheblock.wallet.ui.asset

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aroundtheblock.wallet.R
import app.aroundtheblock.wallet.core.media.MediaCheck
import app.aroundtheblock.wallet.core.media.MediaStop
import app.aroundtheblock.wallet.core.model.AssetMediaKind
import app.aroundtheblock.wallet.media.MediaLimits
import app.aroundtheblock.wallet.media.PlaybackState
import kotlinx.coroutines.delay
import java.util.Date
import java.util.Locale

/**
 * What belongs to the whole screen and not to one card, which goes when it is scrolled away: the end of a download
 * or a playback with the screen or its file, the screen held on, and the picture at full size.
 */
@Composable
fun AssetMediaOnScreen(playback: AssetMediaPlayback, files: List<AssetMediaFile>) {
    val owner = LocalLifecycleOwner.current
    val active by playback.active.collectAsStateWithLifecycle()
    DisposableEffect(owner, playback) {
        // Not left to composition, which does not run while the app is stopped.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) playback.background() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            playback.stop(MediaStop.LEFT)
        }
    }
    // The asset was sent, or no longer names the file.
    val gone = active?.let { now -> files.none { it.url == now.url } } ?: false
    LaunchedEffect(gone) { if (gone) playback.stop(MediaStop.LEFT) }

    val playing = active?.state as? MediaCardState.Playing
    HoldScreenOn(playing?.at?.playing == true)

    if (playback.fullScreen && playing != null && playing.at.hasPicture) FullScreen(playback, playing.at) { playback.fullScreen = false }
}

/** One file of the asset: what it is, and its Play button or what the last tap on it came to. */
@Composable
fun AssetMediaCard(file: AssetMediaFile, knownSize: Long?, playback: AssetMediaPlayback, modifier: Modifier = Modifier) {
    val owner = LocalLifecycleOwner.current
    val active by playback.active.collectAsStateWithLifecycle()
    val state = active?.takeIf { it.url == file.url }?.state
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FileHeader(file, knownSize)
            when (state) {
                null -> Offer(file) { playback.play(file, owner) }
                is MediaCardState.Getting -> Getting(state) { playback.stop(MediaStop.CANCELLED) }
                is MediaCardState.Asking -> Question(state)
                is MediaCardState.Opening -> { Body(stringResource(R.string.am_opening)); VouchedBy(state.check) }
                is MediaCardState.Playing -> {
                    if (state.at.hasPicture) {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
                            if (!playback.fullScreen) Picture(playback, state.at)
                        }
                    }
                    Controls(playback, state.at, onFullScreen = { playback.fullScreen = true }.takeIf { state.at.hasPicture })
                    VouchedBy(state.check)
                }
                is MediaCardState.Said -> Said(state.message) { playback.play(file, owner) }
            }
        }
    }
}

@Composable
private fun FileHeader(file: AssetMediaFile, knownSize: Long?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            when (file.kind) {
                AssetMediaKind.VIDEO -> Icons.Default.Movie
                AssetMediaKind.AUDIO -> Icons.Default.MusicNote
                else -> Icons.AutoMirrored.Filled.InsertDriveFile
            },
            contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(28.dp),
        )
        Column(Modifier.weight(1f)) {
            val kind = stringResource(
                when (file.kind) {
                    AssetMediaKind.VIDEO -> R.string.ad_media_video
                    AssetMediaKind.AUDIO -> R.string.ad_media_audio
                    else -> R.string.am_file
                }
            )
            Text(
                if (file.type == null) kind else stringResource(R.string.ad_media_kind_size, kind, file.type),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onSurface,
            )
            if (knownSize != null && knownSize > 0) Small(sizeText(knownSize))
        }
    }
}

@Composable
private fun Offer(file: AssetMediaFile, onPlay: () -> Unit) {
    when (file.offer) {
        MediaOffer.PLAY -> Button(onPlay, Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Default.PlayArrow, contentDescription = null)
            Text(stringResource(R.string.am_play), Modifier.padding(start = 8.dp))
        }
        MediaOffer.NOT_ON_IPFS -> Body(stringResource(R.string.am_not_ipfs))
        MediaOffer.IN_A_FOLDER -> Body(stringResource(R.string.am_in_folder))
        MediaOffer.NOT_ON_THIS_ANDROID -> Body(stringResource(R.string.am_old_android))
        MediaOffer.NOT_OPENED -> {
            Body(stringResource(R.string.am_not_opened))
            if (file.fileId != null) CopyFileId(file.fileId)
        }
    }
}

@Composable
private fun CopyFileId(fileId: String) {
    val context = LocalContext.current
    val label = stringResource(R.string.am_copy_file_id)
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_500); copied = false } }
    TextButton(
        onClick = {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, fileId))
            copied = true
        },
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(if (copied) stringResource(R.string.common_copied) else label) }
}

@Composable
private fun Getting(state: MediaCardState.Getting, onCancel: () -> Unit) {
    Body(stringResource(R.string.am_getting))
    val of = state.of
    if (of != null && of > 0) {
        LinearProgressIndicator(progress = { (state.bytes.toFloat() / of).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Small(stringResource(R.string.am_progress, sizeText(state.bytes), sizeText(of)))
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    TextButton(onCancel, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.am_cancel_download)) }
}

/** Every notice that applies, in one place. Cancel is the prominent answer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Question(state: MediaCardState.Asking) {
    val q = state.question
    val size = sizeText(q.size)
    Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (q.torIsOff) Body(stringResource(R.string.am_q_tor_off))
        if (q.metered) Body(stringResource(R.string.am_q_metered))
        Body(stringResource(if (q.exact) R.string.am_q_size else R.string.am_q_size_up_to, size))
        if (q.overTor) Body(stringResource(R.string.am_q_over_tor))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button({ state.answer(false) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_cancel)) }
        OutlinedButton({ state.answer(true) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.am_q_download)) }
    }
}

@Composable
private fun Said(message: MediaMessage, onAgain: () -> Unit) {
    val context = LocalContext.current
    val text = if (message.notBefore != null) {
        // The next whole minute: the time shown has no seconds.
        val at = Date((message.notBefore + DateUtils.MINUTE_IN_MILLIS - 1) / DateUtils.MINUTE_IN_MILLIS * DateUtils.MINUTE_IN_MILLIS)
        stringResource(message.text, android.text.format.DateFormat.getTimeFormat(context).format(at))
    } else {
        stringResource(message.text, sizeText(AssetMediaWords.MAX_BYTES), sizeText(message.size ?: 0))
    }
    Body(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (message.again) OutlinedButton(onAgain, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.am_try_again)) }
}

@Composable
private fun VouchedBy(check: MediaCheck) =
    Small(stringResource(if (check == MediaCheck.BY_FILE_ID) R.string.am_check_file_id else R.string.am_check_server))

/** Width over height to lay the picture out with, 5 to 1 at most either way: the numbers are the file's, and can be anything. */
internal fun pictureShape(width: Int, height: Int): Float =
    if (width > 0 && height > 0) (width.toFloat() / height).coerceIn(0.2f, 5f) else 16f / 9f

/** The picture, whole and never stretched, as large as the space it is given. */
@Composable
private fun Picture(playback: AssetMediaPlayback, at: PlaybackState.Ready) {
    BoxWithShape(pictureShape(at.width, at.height)) {
        AndroidView(factory = { SurfaceView(it).also(playback::showOn) }, modifier = Modifier.fillMaxSize(), onRelease = playback::hideFrom)
    }
}

@Composable
private fun BoxWithShape(shape: Float, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val byHeight = maxWidth / maxHeight > shape
        Box(if (byHeight) Modifier.size(maxHeight * shape, maxHeight) else Modifier.size(maxWidth, maxWidth / shape)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(playback: AssetMediaPlayback, at: PlaybackState.Ready, onFullScreen: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth()) {
        val duration = at.durationMs?.takeIf { it > 0 }
        if (at.canSeek && duration != null) Scrubber(at.positionMs, duration, playback::seekTo)
        val elapsed = DateUtils.formatElapsedTime(at.positionMs / 1_000)
        Small(if (duration == null) elapsed else stringResource(R.string.am_progress, elapsed, DateUtils.formatElapsedTime(duration / 1_000)))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (at.playing) Control(Icons.Default.Pause, R.string.am_pause) { playback.pause() }
            else Control(Icons.Default.PlayArrow, R.string.am_play) { playback.resume() }
            if (at.muted) Control(Icons.AutoMirrored.Filled.VolumeOff, R.string.am_unmute) { playback.setMuted(false) }
            else Control(Icons.AutoMirrored.Filled.VolumeUp, R.string.am_mute) { playback.setMuted(true) }
            if (onFullScreen != null) Control(Icons.Default.Fullscreen, R.string.am_full_screen, onFullScreen)
        }
    }
}

@Composable
private fun Control(icon: ImageVector, name: Int, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(48.dp)) { Icon(icon, contentDescription = stringResource(name)) }

@Composable
private fun Scrubber(positionMs: Long, durationMs: Long, onSeek: (Long) -> Unit) {
    // While it is dragged it shows the finger's place, not the player's.
    var dragged by remember { mutableStateOf<Float?>(null) }
    val locale = LocalConfiguration.current.locales[0]
    val shown = (dragged ?: positionMs.toFloat()).coerceIn(0f, durationMs.toFloat())
    val name = stringResource(R.string.am_position)
    val spoken = stringResource(R.string.am_position_of, spokenTime(shown.toLong(), locale), spokenTime(durationMs, locale))
    Slider(
        value = shown,
        onValueChange = { dragged = it },
        onValueChangeFinished = { dragged?.let { onSeek(it.toLong()) }; dragged = null },
        valueRange = 0f..durationMs.toFloat(),
        modifier = Modifier.semantics { contentDescription = name; stateDescription = spoken },
    )
}

/** "1 minute 5 seconds" in the reader's language, with its plurals, from the platform. */
internal fun spokenTime(ms: Long, locale: Locale): String {
    val seconds = Measure(ms / 1_000 % 60, MeasureUnit.SECOND)
    val minutes = ms / 60_000
    val format = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
    return if (minutes == 0L) format.formatMeasures(seconds) else format.formatMeasures(Measure(minutes, MeasureUnit.MINUTE), seconds)
}

/** The same player in a window of its own. The controls stand below the picture, never over it, and never hide. */
@Composable
private fun FullScreen(playback: AssetMediaPlayback, at: PlaybackState.Ready, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The window under this one is covered, and a covered window does not hold the screen on.
        HoldScreenOn(at.playing)
        Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Column {
                IconButton(onClose, Modifier.align(Alignment.End).size(48.dp)) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.am_close))
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Picture(playback, at) }
                Box(Modifier.padding(horizontal = 16.dp)) { Controls(playback, at, onFullScreen = null) }
            }
        }
    }
}

/** Keeps this window's screen on while [on], for [MediaLimits.MAX_PLAY_MS] at most. */
@Composable
internal fun HoldScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        val letGo = Runnable { view.keepScreenOn = false }
        view.keepScreenOn = on
        if (on) view.postDelayed(letGo, MediaLimits.MAX_PLAY_MS)
        onDispose { view.removeCallbacks(letGo); view.keepScreenOn = false }
    }
}

@Composable
private fun sizeText(bytes: Long): String = sizeWords(LocalContext.current, bytes)

/** Every size on the card: never less than it stands for. */
internal fun sizeWords(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, AssetMediaWords.roundedUp(bytes))

@Composable
private fun Body(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)

@Composable
private fun Small(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall)
