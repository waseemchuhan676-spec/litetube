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
 *   derived from the track's display name instead, lowercased, with the
 *   full upstream mapping (descriptive / original / dubbed /
 *   auto-dubbed / dubbed-auto / secondary -> supplementary); the fork's
 *   `isOriginalAudio()` stays as the fallback for the original track.
 *   (v1.14.3 Stage III, item 38)
 * - The fork's `mimeType` may carry parameters (e.g. `; codecs=...`)
 *   and may be null; the container mime is stripped at `';'` and
 *   trimmed, falls back to the stream's itag MediaFormat mime and then
 *   to a codec-derived container, and a format that still cannot be
 *   classified is logged loudly. (v1.14.3 Stage III, item 34)
 * - Channel count comes from the itag (`ItagItem.audioChannels`, set from
 *   the player response) instead of upstream's hardcoded 2, falling back
 *   to 2 when unknown.
 * - The xtags language lookup is wrapped in `runCatching`: a malformed
 *   xtags string must never crash manifest building; the locale fallback
 *   chain then falls through to the stream's audio locale.
 */
package com.litetube.app.sabr.manifest

import android.util.Log
import androidx.media3.common.C.ROLE_FLAG_DESCRIBES_VIDEO
import androidx.media3.common.C.ROLE_FLAG_DUB
import androidx.media3.common.C.ROLE_FLAG_MAIN
import androidx.media3.common.C.ROLE_FLAG_SUPPLEMENTARY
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
            .setContainerMimeType(
                containerMimeType(
                    sabrFormat.mimeType,
                    videoStream.format?.mimeType,
                    sabrFormat.itag,
                    videoStream.codec,
                    isVideo = true
                )
            )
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
            .setContainerMimeType(
                containerMimeType(
                    sabrFormat.mimeType,
                    audioStream.format?.mimeType,
                    sabrFormat.itag,
                    audioStream.codec,
                    isVideo = false
                )
            )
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
        private const val TAG = "Representation"

        /**
         * (v1.14.3 Stage III, item 34) The fork's `mimeType` may carry
         * parameters (`video/mp4; codecs="avc1..."`) — strip at `';'`
         * and trim. When it is null, fall back to the stream's itag
         * MediaFormat mime (the itag encodes the container), then to a
         * codec-derived container; a format that still cannot be
         * classified keeps a null container mime and is logged loudly
         * (selection will WARN and skip it — see SabrClient
         * selectFormat — rather than feeding the player an
         * unclassifiable format).
         */
        private fun containerMimeType(
            rawMimeType: String?,
            streamMimeType: String?,
            itag: Int,
            codec: String?,
            isVideo: Boolean,
        ): String? {
            rawMimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            streamMimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            deriveContainerMimeType(codec)?.let { return it }
            Log.w(
                TAG,
                "Representation: cannot classify container for itag=$itag " +
                    "codec=$codec isVideo=$isVideo " +
                    "(no mimeType, no stream format, no codec match)"
            )
            return null
        }

        /**
         * Container from a codec string alone. YouTube SABR serves AVC
         * and AV1 in MP4, VP9 in WebM, AAC in MP4 and Opus in WebM; the
         * itag's MediaFormat (tried first above) is authoritative when
         * present, this is only the fallback for a missing one. The
         * codec prefix determines the container on its own, so no
         * video/audio hint is needed.
         */
        private fun deriveContainerMimeType(codec: String?): String? {
            val c = codec?.lowercase()?.trim().orEmpty()
            return when {
                c.startsWith("avc") -> MimeTypes.VIDEO_MP4
                c.startsWith("vp09") || c.startsWith("vp9") -> MimeTypes.VIDEO_WEBM
                c.startsWith("av01") -> MimeTypes.VIDEO_MP4
                c.startsWith("mp4a") -> MimeTypes.AUDIO_MP4
                c.startsWith("opus") -> MimeTypes.AUDIO_WEBM
                else -> null
            }
        }

        /**
         * The fork extractor carries no audio-track type field, so the role
         * is derived from the track's display name — the only type-ish
         * signal the player response gives — lowercased, with the full
         * upstream mapping. Unknown tracks get no flag.
         *
         * (v1.14.3 Stage III, item 38) `auto-dubbed` / `dubbed-auto`
         * map to ROLE_FLAG_DUB: Media3 1.3.1's C has no separate
         * auto-dubbed flag, and "dubbed" is the behaviour the track
         * selector keys on. `isOriginalAudio()` stays as the fallback
         * for the original track when the display name does not say
         * "original" itself.
         */
        private fun roleFlagsFor(sabrFormat: YoutubeSabrInfo.Format): Int {
            val name = sabrFormat.audioTrackDisplayName?.lowercase().orEmpty()
            return when {
                "descriptive" in name -> ROLE_FLAG_DESCRIBES_VIDEO
                "auto-dubbed" in name || "dubbed-auto" in name -> ROLE_FLAG_DUB
                "dubbed" in name -> ROLE_FLAG_DUB
                "original" in name -> ROLE_FLAG_MAIN
                "secondary" in name -> ROLE_FLAG_SUPPLEMENTARY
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
 *
 * `internal` (v1.14.3 Stage III, item 38): SabrManifest reuses it for
 * the audio grouping key (audioTrackId ?: xtags-language ?: itag).
 */
internal fun safeXtagsLanguage(xtags: String?): String? =
    runCatching { Xtags(xtags.orEmpty()).language() }.getOrNull()
