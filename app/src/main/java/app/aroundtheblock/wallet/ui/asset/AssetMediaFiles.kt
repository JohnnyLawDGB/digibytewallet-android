package app.aroundtheblock.wallet.ui.asset

import app.aroundtheblock.wallet.core.ipfs.IpfsLocation
import app.aroundtheblock.wallet.core.model.AssetMediaEntry
import app.aroundtheblock.wallet.core.model.AssetMediaKind
import app.aroundtheblock.wallet.media.AssetMediaPlayer

/**
 * What became of the asset's picture on this screen. [FAILED]: it never will be drawn ([AssetPicture.neverDrawn]).
 * One that only could not be loaded now is [LOADING] still.
 */
enum class PictureState { LOADING, DRAWN, FAILED }

/** Where the asset's picture is, as its metadata has it. */
data class AssetPicture(val url: String, val state: PictureState) {
    companion object {
        /**
         * Whether a picture that did not load never will: its bytes were fetched and are none ([knownNotAPicture]), or
         * it is no file the wallet fetches. A gateway out of reach says nothing about the file.
         */
        fun neverDrawn(url: String?, knownNotAPicture: (cid: String) -> Boolean): Boolean {
            val at = IpfsLocation.parse(url) ?: return true
            return at.hasPath || knownNotAPicture(at.cid)
        }
    }
}

/** What the detail screen offers for a file an asset declares, known without asking anyone. */
enum class MediaOffer {
    PLAY,

    /** A kind this wallet has no reader for, by its declared type. What a file really is, only its bytes say. */
    NOT_OPENED,
    NOT_ON_IPFS,
    IN_A_FOLDER,
    NOT_ON_THIS_ANDROID,
}

/**
 * One file as the detail screen lists it. [type] is the issuer's word for it. [fileId] is there only when it is
 * the file's own: for a file in a folder the metadata names the folder's.
 */
data class AssetMediaFile(val url: String, val kind: AssetMediaKind, val type: String?, val fileId: String?, val offer: MediaOffer)

/**
 * The files of an asset that get a card. A picture gets none (the picture is on screen), nor does a file the
 * metadata says nothing about: the wallet makes no claim about it. An SVG is not drawn here, so it gets one.
 */
object AssetMediaFiles {
    /** The most cards shown. Real assets declare one such file. */
    const val MAX_CARDS = 4

    data class Listed(val files: List<AssetMediaFile>, val more: Boolean)

    fun of(media: List<AssetMediaEntry>, picture: AssetPicture?, android: Int): Listed {
        val all = media.filter { it.kind in SHOWN || it.mimeType == SVG }.filterNot { isPicture(it, picture) }.distinctBy { it.url }
        // What can play goes first when there is no room for all: the picture's card can come late, and must not take
        // the place of one that plays. They are shown as the metadata has them.
        val shown = all.sortedByDescending { it.kind == AssetMediaKind.AUDIO || it.kind == AssetMediaKind.VIDEO }.take(MAX_CARDS)
        return Listed(all.filter { it in shown }.map { file(it, android) }, more = all.size > MAX_CARDS)
    }

    /**
     * The picture on the screen, declared as something else (`application/png`): the same file, however it is
     * spelled. Any file named "icon" is stored as the picture and only its bytes decide, so one that never will be
     * drawn keeps its card. While that is not known, a document has one and anything else has none. A video or a
     * song always has one: until 4.1.5 a song named "icon" was stored as the picture.
     */
    private fun isPicture(entry: AssetMediaEntry, picture: AssetPicture?): Boolean {
        if (entry.kind == AssetMediaKind.AUDIO || entry.kind == AssetMediaKind.VIDEO || picture == null) return false
        val drawn = picture.state == PictureState.DRAWN || (picture.state == PictureState.LOADING && !isDocument(entry.mimeType))
        return drawn && (entry.url == picture.url || IpfsLocation.parse(picture.url)?.let { entry.location?.sameFileAs(it) } == true)
    }

    private fun isDocument(type: String?) =
        type == "application/pdf" || type == SVG || type?.startsWith("text/") == true || type?.startsWith("model/") == true

    /** For the asset list: it carries a video or a song. */
    fun hasVideoOrSong(media: List<AssetMediaEntry>): Boolean =
        media.any { it.kind == AssetMediaKind.AUDIO || it.kind == AssetMediaKind.VIDEO }

    private fun file(entry: AssetMediaEntry, android: Int) = AssetMediaFile(
        entry.url, if (entry.mimeType == SVG) AssetMediaKind.OTHER else entry.kind, typeName(entry.mimeType),
        entry.cid.takeIf { entry.fetchable }, offer(entry, android),
    )

    private fun offer(entry: AssetMediaEntry, android: Int): MediaOffer = when {
        entry.cid == null -> MediaOffer.NOT_ON_IPFS
        !entry.fetchable -> MediaOffer.IN_A_FOLDER
        entry.kind != AssetMediaKind.AUDIO && entry.kind != AssetMediaKind.VIDEO -> MediaOffer.NOT_OPENED
        entry.mimeType?.substringAfter('/') in NEVER_OPENED -> MediaOffer.NOT_OPENED
        !AssetMediaPlayer.playsOn(android) -> MediaOffer.NOT_ON_THIS_ANDROID
        else -> MediaOffer.PLAY
    }

    /** The declared type as people know it, else as written. Null for one that does not look like a type: it is a stranger's text. */
    internal fun typeName(mimeType: String?): String? =
        KNOWN[mimeType] ?: mimeType?.takeIf { it.length <= MAX_TYPE_LENGTH && TYPE.matches(it) }

    private val SHOWN = setOf(AssetMediaKind.AUDIO, AssetMediaKind.VIDEO, AssetMediaKind.OTHER)
    private const val SVG = "image/svg+xml"

    /** Containers the wallet has no reader for (the design's 1.3). A type not named here is tried. */
    private val NEVER_OPENED = setOf(
        "webm", "ogg", "opus", "flac", "x-flac", "x-matroska", "x-msvideo", "avi", "x-ms-wmv", "x-ms-wma", "x-flv", "midi", "x-midi",
    )
    private val KNOWN = mapOf(
        "video/mp4" to "MP4", "video/x-m4v" to "MP4", "video/quicktime" to "MOV", "audio/mpeg" to "MP3", "audio/mp3" to "MP3",
        "audio/mp4" to "M4A", "audio/x-m4a" to "M4A", "audio/m4a" to "M4A", "audio/wav" to "WAV", "audio/x-wav" to "WAV",
        "audio/wave" to "WAV", "audio/vnd.wave" to "WAV", "video/webm" to "WebM", "audio/webm" to "WebM", "audio/ogg" to "Ogg",
        "video/ogg" to "Ogg", "audio/flac" to "FLAC", "audio/x-flac" to "FLAC", "application/pdf" to "PDF", "text/html" to "HTML", SVG to "SVG",
    )
    private val TYPE = Regex("[a-z0-9]+/[a-z0-9.+-]+")
    private const val MAX_TYPE_LENGTH = 40
}
