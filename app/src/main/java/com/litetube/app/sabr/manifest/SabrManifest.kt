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
 * - Grouping keys (v1.14.3 Stage III, item 38): video by container
 *   mimeType, audio by mimeType + (audioTrackId ?: xtags-language ?:
 *   itag) — never the string "null" (the old key concatenated the
 *   nullable audioTrackId directly).
 * - Streams are paired to their `YoutubeSabrInfo.Format` by itag (video)
 *   or by itag + audioTrackId (audio, for multi-track audio where one
 *   itag is served once per language). A format with a null mimeType is
 *   still pairable (the stream's type says what it is; Representation
 *   derives the container mime) — `isVideo`/`isAudio` are false for a
 *   null mime, so the pairing predicate accepts null-mime formats.
 *   Two formats sharing an itag differ only by xtags (the stream side
 *   carries no xtags — ItagItem has none — so no xtags match is
 *   possible here); the pairing picks deterministically (single
 *   non-DRC variant, else first) and logs the ambiguity (item 39).
 *   A stream with no matching format is skipped with a warning log
 *   instead of crashing: without its Format there is no lastModified
 *   / xtags to build a FormatId from.
 * - (item 37) Representations whose codec has no MediaCodecList
 *   decoder on the device are dropped (with a log) at build time; a
 *   type left with nothing playable is reported via
 *   hasVideoRepresentations / hasAudioRepresentations so the caller
 *   returns null instead of building an unplayable source.
 * - (item 36) A non-positive duration falls back to C.TIME_UNSET with
 *   a WARN — never a negative/zero timeline.
 * - Missing SABR inputs fail fast with IllegalArgumentException (same
 *   stance as the fork session ctor, which throws on a missing streaming
 *   URL): there is no safe default for "no SABR endpoint at all". The
 *   message names the missing field so the caller can tell it apart from
 *   a playback failure.
 */
package com.litetube.app.sabr.manifest

import android.media.MediaCodecList
import android.media.MediaFormat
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
     *
     * (v1.14.3 Stage III, item 36) Normalised in the property
     * initializer: a non-positive value (the extractor reports 0 / -1
     * when the player response omits the duration) becomes
     * [C.TIME_UNSET] with a WARN, never a negative/zero timeline.
     * The chunk source reconciles the period duration against the
     * init metadata and the segment index after the init chunk
     * completes, so an unknown duration still ends up with a real
     * period length before any media chunk is requested.
     */
    durationMs: Long,
) : FilterableManifest<SabrManifest?> {
    val durationMs: Long = if (durationMs <= 0) {
        Log.w(TAG, "SabrManifest: durationMs=$durationMs invalid for $videoId, using TIME_UNSET")
        C.TIME_UNSET
    } else {
        durationMs
    }

    var adaptationSets: List<AdaptationSet> = emptyList()
        private set

    /**
     * (v1.14.3 Stage III, items 33/37) Whether the manifest still
     * holds a playable representation of each type after pairing and
     * decoder filtering. `sabrSourceFor` / `playSabrAudio` check these:
     * a manifest with no video (or no audio, for audio-only) is a null
     * source, never a player built on an empty adaptation set.
     */
    val hasVideoRepresentations: Boolean
        get() = adaptationSets.any {
            it.type == C.TRACK_TYPE_VIDEO && it.representations.any { rep -> rep != null }
        }
    val hasAudioRepresentations: Boolean
        get() = adaptationSets.any {
            it.type == C.TRACK_TYPE_AUDIO && it.representations.any { rep -> rep != null }
        }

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
        // (v1.14.3 Stage III, item 34) Log the raw container
        // mimeTypes once per manifest build, before any stripping or
        // derivation — the stripped/derived value in Representation is
        // what the player sees, this line is what the server sent.
        val rawMimeTypes = sabrInfo.formats.mapNotNull { it.mimeType }.distinct()
        Log.i(TAG, "SabrManifest: $videoId raw container mimeTypes=$rawMimeTypes")

        // (item 39) Two formats sharing an itag differ only by xtags
        // (e.g. a DRC variant) — the pairing below picks
        // deterministically, but the ambiguity itself is worth a log.
        sabrInfo.formats.groupBy { it.itag }
            .filter { it.value.size > 1 }
            .forEach { (itag, dups) ->
                Log.w(
                    TAG,
                    "SabrManifest: $videoId itag=$itag has ${dups.size} formats " +
                        "(xtags differ); pairing picks deterministically"
                )
            }

        // (v1.15.1) The fork puts SABR video streams in
        // videoOnlyStreams, not videoStreams (buildSabrStreams adds
        // VIDEO_ONLY formats to cachedVideoOnlyStreams), so pairing
        // from videoStreams alone built zero video adaptation sets
        // for every SABR-only video — "no playable stream found
        // (video=0 audio=4 sabr)". Pair from both lists; the SABR
        // delivery filter below excludes any direct video-only
        // stream from the manifest. The WARN distinguishes the two
        // remaining causes on the next phone test: extractor gave no
        // video at all (both counts 0) vs pairing/filter dropped it
        // (per-stream WARNs below would fire instead).
        val sabrVideoStreams = (streamInfo.videoStreams.orEmpty() +
            streamInfo.videoOnlyStreams.orEmpty())
            .filter { it.deliveryMethod == DeliveryMethod.SABR }
        if (sabrVideoStreams.isEmpty()) {
            Log.w(
                TAG,
                "SabrManifest: $videoId has no SABR video streams " +
                    "(video=${streamInfo.videoStreams.size} " +
                    "videoOnly=${streamInfo.videoOnlyStreams.size})"
            )
        }
        val videoAdaptionSets = sabrVideoStreams
            .mapNotNull { stream ->
                val format = pickFormat(
                    sabrInfo.formats.filter {
                        it.itag == stream.itag && (it.isVideo || it.mimeType == null)
                    },
                    videoId
                )
                if (format == null) {
                    Log.w(TAG, "No SABR format for video itag=${stream.itag}; skipping stream")
                    null
                } else {
                    Representation(stream, format)
                }
            }
            .groupBy { it.format.containerMimeType.orEmpty() }
            .map { (_, representations) ->
                AdaptationSet(C.TRACK_TYPE_VIDEO, representations)
            }

        val audioAdaptationSets = streamInfo.audioStreams.orEmpty()
            .filter { it.deliveryMethod == DeliveryMethod.SABR }
            .mapNotNull { stream ->
                val format = pickFormat(
                    sabrInfo.formats.filter {
                        it.itag == stream.itag &&
                            (it.isAudio || it.mimeType == null) &&
                            it.audioTrackId == stream.audioTrackId
                    },
                    videoId
                )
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
            // (item 38) Group audio by mimeType + (audioTrackId ?:
            // xtags-language ?: itag) — never the string "null": the
            // old key concatenated the nullable audioTrackId
            // directly, so a null track id grouped every such track
            // under a literal "...null" suffix.
            .groupBy { it.format.containerMimeType.orEmpty() + audioGroupKey(it.sabrFormat) }
            .map { (_, representations) ->
                AdaptationSet(C.TRACK_TYPE_AUDIO, representations)
            }

        // (item 37) Drop representations whose codec has no decoder
        // on this device; a type left with nothing playable reports
        // as such (see hasVideoRepresentations /
        // hasAudioRepresentations) so sabrSourceFor returns null
        // instead of building a source the player cannot decode.
        adaptationSets = filterPlayable(videoAdaptionSets + audioAdaptationSets, videoId)
    }

    override fun copy(streamKeys: List<StreamKey>): SabrManifest {
        return this
    }

    companion object {
        private const val TAG = "SabrManifest"

        /**
         * (v1.14.3 Stage III, item 39) Pick one format from the
         * candidates sharing an itag. Closest equivalent to the
         * spec's itag+xtags match: the stream side carries no xtags
         * (the fork's ItagItem has no xtags field and neither
         * VideoStream nor AudioStream exposes one — verified in the
         * local fork clone), so an xtags match is impossible here.
         * The itag (+ trackId, for audio) match runs instead, and
         * when it is ambiguous the pick is deterministic: the single
         * non-DRC variant when there is exactly one, else the first.
         * The duplicate-itag WARN at build time names the ambiguity.
         */
        private fun pickFormat(
            candidates: List<YoutubeSabrInfo.Format>,
            videoId: String,
        ): YoutubeSabrInfo.Format? {
            if (candidates.isEmpty()) return null
            if (candidates.size == 1) return candidates[0]
            val nonDrc = candidates.filter { !it.isDrc }
            val picked = if (nonDrc.size == 1) nonDrc[0] else candidates[0]
            Log.w(
                TAG,
                "SabrManifest: $videoId itag=${candidates[0].itag} ambiguous " +
                    "(${candidates.size} formats); picked " +
                    (if (picked.isDrc) "DRC" else "non-DRC") + " variant"
            )
            return picked
        }

        /**
         * (item 38) The audio grouping suffix: audioTrackId, else the
         * xtags language, else the itag — never the string "null".
         */
        private fun audioGroupKey(format: YoutubeSabrInfo.Format): String =
            format.audioTrackId
                ?: safeXtagsLanguage(format.xtags)
                ?: format.itag.toString()

        /**
         * (item 37) Drop representations this device cannot decode,
         * and representations that cannot be classified at all (no
         * container mime and no sample mime — selection could never
         * pick one). An adaptation set left empty is dropped, with a
         * log naming the type, so the manifest reports "no playable
         * SABR video/audio" instead of carrying an empty set into the
         * track groups. A representation whose codec is unknown (no
         * sample mime) is kept — fail-open — since the extractor may
         * still sniff it; selection logs if it turns out unusable.
         * A MediaCodecList failure also fails open (keeps everything)
         * rather than emptying the manifest on a platform error.
         */
        private fun filterPlayable(
            sets: List<AdaptationSet>,
            videoId: String,
        ): List<AdaptationSet> {
            val codecList = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS) }
                .getOrNull()
            if (codecList == null) {
                Log.w(
                    TAG,
                    "SabrManifest: MediaCodecList unavailable for $videoId; " +
                        "keeping all representations unfiltered"
                )
                return sets
            }
            return sets.mapNotNull { set ->
                val kept = set.representations.filterNotNull().filter { rep ->
                    when {
                        rep.format.containerMimeType == null &&
                            rep.format.sampleMimeType == null -> {
                            Log.w(
                                TAG,
                                "SabrManifest: dropping unclassifiable representation " +
                                    "itag=${rep.sabrFormat.itag} for $videoId " +
                                    "(no container or sample mime)"
                            )
                            false
                        }
                        !hasDecoder(codecList, rep) -> {
                            Log.w(
                                TAG,
                                "SabrManifest: dropping itag=${rep.sabrFormat.itag} " +
                                    "codec=${rep.format.codecs} " +
                                    "sampleMimeType=${rep.format.sampleMimeType} " +
                                    "for $videoId (no decoder on this device)"
                            )
                            false
                        }
                        else -> true
                    }
                }
                if (kept.isEmpty()) {
                    Log.w(
                        TAG,
                        "SabrManifest: no playable SABR " +
                            (if (set.type == C.TRACK_TYPE_VIDEO) "video" else "audio") +
                            " representations remain for $videoId"
                    )
                    null
                } else {
                    AdaptationSet(set.type, kept)
                }
            }
        }

        /**
         * (item 37) True when [codecList] has a decoder for the
         * representation's sample mime type. Only the mime family is
         * checked (the MediaFormat carries mime only) — that is the
         * spec's "codec has no decoder" level, e.g. AV1 on a device
         * with no AV1 decoder. Unknown codec (null sample mime) or a
         * lookup failure returns true: fail-open, see filterPlayable.
         */
        private fun hasDecoder(codecList: MediaCodecList, representation: Representation): Boolean {
            val sampleMime = representation.format.sampleMimeType ?: return true
            return runCatching {
                val mediaFormat = MediaFormat().apply {
                    setString(MediaFormat.KEY_MIME, sampleMime)
                }
                codecList.findDecoderForFormat(mediaFormat) != null
            }.getOrDefault(true)
        }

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
