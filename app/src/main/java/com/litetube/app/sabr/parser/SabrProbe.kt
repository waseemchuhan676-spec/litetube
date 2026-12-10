/*
 * (v1.15.9) SABR probe: the facts of the CURRENT source attempt that
 * the error overlay needs, kept where a SabrClient construction
 * cannot wipe them.
 *
 * Why this exists: the overlay's SABR tail used to read
 * SabrClient.lastDebugInfo(), whose fields are reset in every
 * SabrClient init — and a new client is constructed for every
 * playSabr call, including the ladder's own rebuilds (codec
 * fallback, low-quality pin, re-resolve). On v1.15.8 Guzarish
 * failed with code 3003 on branch=sabr and the tail was EMPTY
 * (no itag, no firstBytes): the snapshot had been reset after
 * the facts were known, so the overlay could not name the bytes.
 * This holder is reset ONLY from MainActivity.playSource (a new
 * source attempt — the same lifecycle as the direct probe's
 * resetDirectProbe), never from a client init, so it always holds
 * the current attempt's facts: the selected itags (selectFormat),
 * the last segment's facts (maybeDecompressSegment — including
 * bytes the segment guard REFUSED), and the exact bytes handed
 * to ExoPlayer (SabrDataSource.open). Written on the dispatcher
 * / loading threads, read on the main thread; @Volatile single
 * values are enough for a diagnostic snapshot, as in SabrClient.
 * No token, no URL, no media bytes — firstBytes is hex only.
 */
package com.litetube.app.sabr.parser

object SabrProbe {
    @Volatile
    var videoItag: Int? = null
        private set
    @Volatile
    var audioItag: Int? = null
        private set
    @Volatile
    var compression: String? = null
        private set
    @Volatile
    var lastSegmentSequence: Long? = null
        private set
    /** First bytes (hex) of the last segment handed to the player —
     *  longest wins: maybeDecompressSegment records 8 bytes, the
     *  data source records 16. */
    @Volatile
    var firstBytes: String? = null
        private set
    @Volatile
    var segmentBytes: Int? = null
        private set
    @Volatile
    var declaredCompression: String? = null
        private set
    /** True when the last recorded segment is the init segment —
     *  the 3003 almost always fires on the init chunk. */
    @Volatile
    var segmentIsInit: Boolean? = null
        private set
    /** True when the segment guard refused the last segment's bytes
     *  (non-media) instead of handing them to the player. */
    @Volatile
    var refusedNonMedia: Boolean = false
        private set
    /** (v1.15.11) True once DefaultSabrChunkSource.getNextChunk has
     *  been entered for the current attempt — recorded BEFORE the
     *  fatalError early-return, so a failure that never reaches
     *  selectFormat is visible instead of an empty probe. */
    @Volatile
    var chunkSourceCalled: Boolean = false
        private set
    /** (v1.15.11) The itag/sequence of the last SabrDataSource.open()
     *  attempt — recorded BEFORE getNextSegment, so a failure
     *  between selectFormat and open() is visible. */
    @Volatile
    var openAttemptItag: Int? = null
        private set
    @Volatile
    var openAttemptSeq: Long? = null
        private set

    /** A new source attempt owns a fresh probe: called from
     *  MainActivity.playSource, next to resetDirectProbe. */
    fun reset() {
        videoItag = null
        audioItag = null
        compression = null
        lastSegmentSequence = null
        firstBytes = null
        segmentBytes = null
        declaredCompression = null
        segmentIsInit = null
        refusedNonMedia = false
        // (v1.15.11) Same for the path markers: a new attempt owns
        // fresh "did loading start at all" facts.
        chunkSourceCalled = false
        openAttemptItag = null
        openAttemptSeq = null
        // (v1.15.10) Persist the cleared probe too: a new attempt
        // must not show the previous video's facts in the
        // diagnostics file — the fresh attempt's facts fill it in
        // as they are recorded below.
        PlaybackDiagnostics.persist()
    }

    fun recordSelectedItags(video: Int?, audio: Int?) {
        videoItag = video
        audioItag = audio
        PlaybackDiagnostics.persist()
    }

    fun recordSegment(
        compression: String?,
        sequence: Long?,
        firstBytesHex: String?,
        bytes: Int?,
        declared: String?,
        isInit: Boolean?,
    ) {
        this.compression = compression
        lastSegmentSequence = sequence
        recordFirstBytes(firstBytesHex)
        segmentBytes = bytes
        declaredCompression = declared
        segmentIsInit = isInit
        // (v1.15.10) Persist on every update: the diagnostics file
        // is the record the copy button reads, and a later client
        // rebuild must never wipe it.
        PlaybackDiagnostics.persist()
    }

    fun recordFirstBytes(hex: String?) {
        if (hex.isNullOrBlank()) return
        val cur = firstBytes
        if (cur == null || hex.length > cur.length) firstBytes = hex
        PlaybackDiagnostics.persist()
    }

    fun recordRefusedNonMedia() {
        refusedNonMedia = true
        PlaybackDiagnostics.persist()
    }

    /** (v1.15.11) Chunk loading started: called at the top of
     *  DefaultSabrChunkSource.getNextChunk, before the fatalError
     *  early-return. */
    fun recordChunkSourceCalled() {
        chunkSourceCalled = true
        PlaybackDiagnostics.persist()
    }

    /** (v1.15.11) A SabrDataSource.open() was attempted for this
     *  itag/sequence: called before getNextSegment. */
    fun recordOpenAttempt(itag: Int?, seq: Long?) {
        openAttemptItag = itag
        openAttemptSeq = seq
        PlaybackDiagnostics.persist()
    }
}
