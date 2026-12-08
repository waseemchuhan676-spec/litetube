/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.manifest.Representation, REWRITTEN
 * for LiteTube (see below). See the README in com.litetube.app.sabr for the
 * full attribution note.
 *
 * What changed vs upstream and why:
 * - Upstream's Representation takes LibreTube's `PipedStream`. LiteTube has
 *   no PipedStream; its streams come from the PipePipe fork extractor as
 *   `VideoStream` / `AudioStream`, each carrying the shared
 *   `YoutubeSabrInfo` in `deliveryMethodInfo`. The representation is now
 *   built from the fork's `YoutubeSabrInfo.Format` (the authoritative source
 *   for itag / lastModified / xtags / mimeType / bitrate / width / height /
 *   audioTrackId / isDrc) plus the matching `VideoStream` / `AudioStream`
 *   (the only source of codec, fps and the audio locale).
 * - `formatId()` no longer uses `!!`: the fork stores `lastModified` as a
 *   primitive `long` that is -1 when the player response omits it, and
 *   `xtags` / `mimeType` / `audioTrackId` are nullable. The encoding mirrors
 *   the fork extractor's own `SabrProto.formatId` (the ground truth for what
 *   the server accepts): itag is always sent, lastModified only when > 0
 *   (a -1 would encode as a huge uint64), xtags only when non-empty.
 * - The fork carries no `audioTrackType`, so the audio role flags are
 *   derived from the track's display name instead ("descriptive" /
 *   "dubbed" / original-audio, via `Format.isOriginalAudio()`); anything
 *   else gets no role flag.
 * - Channel count comes from the itag (`ItagItem.audioChannels`, set from
 *   the player response) instead of upstream's hardcoded 2, falling back
 *   to 2 when unknown.
 * - The xtags language lookup is wrapped in `runCatching`: a malformed
 *   xtags string must never crash manifest building; the locale fallback
 *   chain then falls through to the stream's audio locale.
 */
package com.litetube.app.sabr.manifest

import androidx.media3.common.C.ROLE_FLAG_DESCRIBES_VIDEO
import androidx.media3.common.C.ROLE_FLAG_DUB
import androidx.media3.common.C.ROLE_FLAG_MAIN
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.litetube.app.sabr.parser.Xtags
import misc.Common.FormatId
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream

/** A Sabr representation.  */
@UnstableApi
data class Representation(
    /** The format of the representation.  */
    val format: Format,
    /** The fork SABR format this representation was built from. */
    val sabrFormat: YoutubeSabrInfo.Format,
) {
    /**
     * The [FormatId] the SABR server uses to identify this format.
     *
     * Encoding mirrors the fork extractor's `SabrProto.formatId`: the itag
     * is always sent, `lastModified` only when positive (the fork stores
     * -1 when the player response omits it), and `xtags` only when
     * non-empty. Never throws on missing fork fields.
     */
    fun formatId(): FormatId {
        val builder = FormatId.newBuilder()
            .setItag(sabrFormat.itag)
        if (sabrFormat.lastModified > 0) {
            builder.setLastModified(sabrFormat.lastModified)
        }
        if (!sabrFormat.xtags.isNullOrEmpty()) {
            builder.setXtags(sabrFormat.xtags)
        }
        return builder.build()
    }

    constructor(videoStream: VideoStream, sabrFormat: YoutubeSabrInfo.Format) : this(
        Format.Builder()
            .setCodecs(videoStream.codec?.takeIf { it.isNotBlank() })
            .setContainerMimeType(sabrFormat.mimeType)
            .setSampleMimeType(
                MimeTypes.getVideoMediaMimeType(
                    videoStream.codec?.takeIf { it.isNotBlank() }
                )
            )
            .setAverageBitrate(sabrFormat.bitrate.takeIf { it >= 0 } ?: -1)
            .setFrameRate(videoStream.fps.takeIf { it > 0 }?.toFloat() ?: -1f)
            .setWidth(sabrFormat.width.takeIf { it > 0 } ?: -1)
            .setHeight(sabrFormat.height.takeIf { it > 0 } ?: -1)
            .build(),
        sabrFormat
    )

    constructor(audioStream: AudioStream, sabrFormat: YoutubeSabrInfo.Format) : this(
        Format.Builder()
            .setCodecs(audioStream.codec?.takeIf { it.isNotBlank() })
            .setContainerMimeType(sabrFormat.mimeType)
            .setSampleMimeType(
                MimeTypes.getAudioMediaMimeType(
                    audioStream.codec?.takeIf { it.isNotBlank() }
                )
            )
            .setAverageBitrate(sabrFormat.bitrate.takeIf { it >= 0 } ?: -1)
            .setChannelCount(audioStream.itagItem?.audioChannels?.takeIf { it > 0 } ?: 2)
            .setLanguage(
                audioStream.audioTrackId?.take(2)
                    ?: safeXtagsLanguage(sabrFormat.xtags)
                    ?: audioStream.audioLocale
            )
            .setRoleFlags(roleFlagsFor(sabrFormat))
            .build(),
        sabrFormat
    )

    companion object {
        /**
         * The fork extractor carries no audio-track type field, so the role
         * is derived from the track's display name — the only type-ish
         * signal the player response gives. Unknown tracks get no flag.
         */
        private fun roleFlagsFor(sabrFormat: YoutubeSabrInfo.Format): Int {
            val name = sabrFormat.audioTrackDisplayName?.lowercase().orEmpty()
            return when {
                "descriptive" in name -> ROLE_FLAG_DESCRIBES_VIDEO
                "dubbed" in name -> ROLE_FLAG_DUB
                sabrFormat.isOriginalAudio -> ROLE_FLAG_MAIN
                else -> 0
            }
        }
    }
}

/**
 * Best-effort language from an xtags string; null when malformed.
 * Top-level (not a lambda in a constructor delegation call): the audio
 * secondary constructor calls this from its `this(...)` delegation, where
 * a `runCatching { ... }` lambda is rejected by the compiler
 * ("Cannot access '<this>' before the instance has been initialized",
 * CI run #48). A plain function call is fine there. Behaviour is identical
 * to the previous inline lookup: a malformed xtags string never crashes
 * manifest building, and the caller falls through to the next locale.
 */
private fun safeXtagsLanguage(xtags: String?): String? =
    runCatching { Xtags(xtags.orEmpty()).language() }.getOrNull()
