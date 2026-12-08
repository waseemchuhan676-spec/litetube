/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.manifest.SabrManifest, REWRITTEN
 * for LiteTube (see below). See the README in com.litetube.app.sabr for the
 * full attribution note.
 *
 * What changed vs upstream and why:
 * - Upstream's internal ctor takes LibreTube's `Streams` DTO. LiteTube's
 *   equivalent is the fork extractor's `StreamInfo`, which — unlike
 *   upstream's — carries NO serverAbrStreamingUrl / ustreamerConfig fields
 *   of its own (verified in the fork's StreamInfo.java at d949debb). Those
 *   values live only on the shared `YoutubeSabrInfo` attached to every
 *   SABR stream's `deliveryMethodInfo`, so this ctor resolves the info
 *   from the first SABR stream that carries one.
 * - Grouping keys are unchanged: video by mimeType, audio by
 *   mimeType + audioTrackId (both read from the fork `Format`, which is
 *   the authoritative source — the stream classes carry the same values
 *   only via their ItagItem / builder fields).
 * - Streams are paired to their `YoutubeSabrInfo.Format` by itag (video)
 *   or by itag + audioTrackId (audio, for multi-track audio where one
 *   itag is served once per language). A stream with no matching format
 *   is skipped with a warning log instead of crashing: without its
 *   Format there is no lastModified / xtags to build a FormatId from.
 * - Missing SABR inputs fail fast with IllegalArgumentException (same
 *   stance as the fork session ctor, which throws on a missing streaming
 *   URL): there is no safe default for "no SABR endpoint at all". The
 *   message names the missing field so the caller can tell it apart from
 *   a playback failure.
 */
package com.litetube.app.sabr.manifest

import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.FilterableManifest
import org.schabi.newpipe.extractor.services.youtube.sabr.YoutubeSabrInfo
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * Represents server adaptive-bitrate streaming media metadata.
 */
@UnstableApi
class SabrManifest(
    /**
     * Identifier of the video being streamed.
     */
    val videoId: String,
    /**
     * URL of the streaming server.
     */
    val serverAbrStreamingUri: Uri,
    /**
     * Required config for media playback.
     */
    val videoPlaybackUstreamerConfig: ByteArray,
    /**
     * The duration of the presentation in milliseconds, or [C.TIME_UNSET] if not applicable.
     */
    val durationMs: Long,
) : FilterableManifest<SabrManifest?> {
    var adaptationSets: List<AdaptationSet> = emptyList()
        private set

    /**
     * Builds the manifest from a fork extractor [StreamInfo].
     *
     * The SABR endpoint, ustreamer config and per-format data come from the
     * shared [YoutubeSabrInfo] attached to the SABR streams; [StreamInfo]
     * itself carries only the stream lists and the duration (seconds).
     * Non-SABR streams in the info are ignored.
     *
     * @throws IllegalArgumentException if no SABR stream carries a
     * [YoutubeSabrInfo], or the info has a blank streaming URL or
     * ustreamer config.
     */
    internal constructor(
        videoId: String,
        streamInfo: StreamInfo
    ) : this(videoId, streamInfo, requireSabrInfo(videoId, streamInfo))

    private constructor(
        videoId: String,
        streamInfo: StreamInfo,
        sabrInfo: YoutubeSabrInfo
    ) : this(
        videoId,
        (sabrInfo.serverAbrStreamingUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException(
                "SabrManifest: no serverAbrStreamingUrl for $videoId"
            )).toUri(),
        Base64.decode(
            sabrInfo.videoPlaybackUstreamerConfig?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException(
                    "SabrManifest: no videoPlaybackUstreamerConfig for $videoId"
                ),
            Base64.URL_SAFE
        ),
        streamInfo.duration * 1000,
    ) {
        val videoAdaptionSets = streamInfo.videoStreams.orEmpty()
            .filter { it.deliveryMethod == DeliveryMethod.SABR }
            .mapNotNull { stream ->
                val format = sabrInfo.formats.firstOrNull {
                    it.isVideo && it.itag == stream.itag
                }
                if (format == null) {
                    Log.w(TAG, "No SABR format for video itag=${stream.itag}; skipping stream")
                    null
                } else {
                    Representation(stream, format)
                }
            }
            .groupBy { it.sabrFormat.mimeType }
            .map { (_, representations) ->
                AdaptationSet(C.TRACK_TYPE_VIDEO, representations)
            }

        val audioAdaptationSets = streamInfo.audioStreams.orEmpty()
            .filter { it.deliveryMethod == DeliveryMethod.SABR }
            .mapNotNull { stream ->
                val format = sabrInfo.formats.firstOrNull {
                    it.isAudio && it.itag == stream.itag &&
                        it.audioTrackId == stream.audioTrackId
                }
                if (format == null) {
                    Log.w(
                        TAG,
                        "No SABR format for audio itag=${stream.itag} " +
                            "track=${stream.audioTrackId}; skipping stream"
                    )
                    null
                } else {
                    Representation(stream, format)
                }
            }
            .groupBy { it.sabrFormat.mimeType + it.sabrFormat.audioTrackId }
            .map { (_, representations) ->
                AdaptationSet(C.TRACK_TYPE_AUDIO, representations)
            }
        adaptationSets = videoAdaptionSets + audioAdaptationSets
    }

    override fun copy(streamKeys: List<StreamKey>): SabrManifest {
        return this
    }

    companion object {
        private const val TAG = "SabrManifest"

        /**
         * The fork attaches the same [YoutubeSabrInfo] instance to every
         * SABR stream's `deliveryMethodInfo`; the first one found wins.
         */
        private fun requireSabrInfo(videoId: String, streamInfo: StreamInfo): YoutubeSabrInfo {
            val streams = ArrayList<Stream>()
            streams += streamInfo.videoStreams.orEmpty()
            streams += streamInfo.audioStreams.orEmpty()
            return streams.asSequence()
                .filter { it.deliveryMethod == DeliveryMethod.SABR }
                .mapNotNull { it.deliveryMethodInfo as? YoutubeSabrInfo }
                .firstOrNull()
                ?: throw IllegalArgumentException(
                    "SabrManifest: no YoutubeSabrInfo on any SABR stream for $videoId"
                )
        }
    }
}
