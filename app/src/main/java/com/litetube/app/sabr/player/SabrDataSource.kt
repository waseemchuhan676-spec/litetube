/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.SabrDataSource — package renamed to
 * com.litetube.app.sabr.player; otherwise unchanged except for the one
 * deliberate change below. See the README in com.litetube.app.sabr for the
 * full attribution note.
 *
 * LiteTube change: upstream's open() catches the SABR exception and throws a
 * bare IOException(), discarding the cause — so the player (and the error
 * UI) can never tell a SABR error, an attestation failure, or a reload
 * request apart. Here the original exception is preserved as the cause
 * (IOException with message + cause), so LiteTube's error UI can show honest
 * error text. Behaviour is otherwise identical.
 */
package com.litetube.app.sabr.player

import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.litetube.app.sabr.parser.CompositeBuffer
import com.litetube.app.sabr.parser.PlaybackRequest
import com.litetube.app.sabr.parser.SabrClient
import com.litetube.app.sabr.parser.SabrProbe
import java.io.IOException

@UnstableApi
class SabrDataSource(
    private val sabrClient: SabrClient,
) : BaseDataSource(true) {
    private var data: CompositeBuffer? = null

    class Factory(
        private val sabrClient: SabrClient
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = SabrDataSource(sabrClient)
    }

    override fun open(dataSpec: DataSpec): Long {
        // (v1.14.3 Stage I, item 15) getNextSegment never returns null
        // now, so the `!!` on it is gone; a missing PlaybackRequest is
        // a named failure, not an NPE.
        val playbackRequest = dataSpec.customData as? PlaybackRequest
            ?: throw IOException("Sabr segment load failed: missing PlaybackRequest")

        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        // (v1.15.11) Diagnostics: an open() was attempted for this
        // itag/sequence — recorded BEFORE getNextSegment, so a
        // failure between selectFormat and open() is visible in
        // the diagnostics instead of an empty probe.
        SabrProbe.recordOpenAttempt(playbackRequest.format.itag, playbackRequest.segment)
        val segment = try {
            sabrClient.getNextSegment(playbackRequest)
        } catch (e: Exception) {
            // (v1.14.3 Stage III, item 44) Pass the throwable on the
            // Log.e — the message alone was losing the cause chain.
            Log.e(
                SabrClient.TAG,
                "open: failed to get segment ${playbackRequest.segment} for ${playbackRequest.format.itag}: $e",
                e
            )
            // Preserve the SABR exception as the cause (upstream threw a
            // bare IOException()): the player error UI needs the real cause
            // to tell a SABR error / attestation failure / reload apart.
            throw IOException("Sabr segment load failed: ${e.message}", e)
        }

        // (v1.14.3 Stage III, item 44 / D12) Never return a 0-byte
        // chunk to the player: an empty segment is a loud failure,
        // not an empty read for the extractor to choke on. (The
        // client already throws on an empty segment after
        // decompression; this is the defence at the data-source
        // boundary for any other path that yields one.)
        if (segment.length() == 0) {
            Log.w(
                SabrClient.TAG,
                "open: empty segment itag=${segment.header.itag} " +
                    "seq=${segment.header.sequenceNumber} init=${segment.header.isInitSeg}; " +
                    "refusing to return a 0-byte chunk"
            )
            throw IOException(
                "SABR segment is empty: itag=${segment.header.itag} " +
                    "seq=${segment.header.sequenceNumber}"
            )
        }

        // (v1.14.2) Diagnostic: the first bytes actually handed to
        // ExoPlayer. If the next phone test still fails with code
        // 3003, this line settles whether the player got gzip
        // (1f8b…), a real container (ftyp / EBML 1a45dfa3) or
        // something else entirely — read together with the
        // MEDIA_HEADER compression log in SabrClient.
        val firstBytes = segment.data.firstOrNull()?.take(16)
            ?.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.orEmpty()
        Log.i(
            SabrClient.TAG,
            "open: segment itag=${segment.header.itag} seq=${segment.header.sequenceNumber} init=${segment.header.isInitSeg} bytes=${segment.length()} firstBytes=$firstBytes"
        )
        // (v1.15.9) Same bytes in the probe (16-byte hex, longest
        // wins over the 8-byte value maybeDecompressSegment
        // recorded): the exact bytes handed to ExoPlayer, so the
        // overlay can name them on a 3003.
        SabrProbe.recordFirstBytes(firstBytes)

        val buffer = CompositeBuffer(segment.data)
        data = buffer
        return buffer.remaining().toLong()
    }

    override fun getUri(): Uri? {
        if (data?.hasRemaining() != true) {
            // signal that this data source failed to be opened
            return null
        }
        return sabrClient.url.toUri()
    }

    override fun close() {
        transferEnded()
        data = null
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        // (v1.14.3 Stage V, item 61a) The three `!!` on `data` are
        // gone: Media3's contract is open-before-read (open() sets
        // `data`, close() clears it), so a null here can only mean
        // a read before open or after close — a player-side bug,
        // not malformed server data — and it now fails as a named
        // IOException naming that contract instead of an NPE.
        // (The old `assert(data != null)` is dropped with them:
        // JVM asserts are off in release builds, so it guarded
        // nothing on a phone.)
        val currentData = data
            ?: throw IOException("SabrDataSource read with no segment data (read before open, or after close)")
        if (length == 0) {
            return 0;
        }

        if (!currentData.hasRemaining()) {
            return C.RESULT_END_OF_INPUT
        }

        val bytesToRead = minOf(length, currentData.remaining())
        currentData.read(buffer, offset, bytesToRead)

        // this is not the actual amount of bytes transferred, since the SABR stream has some overhead,
        // e.g. for format metadata
        bytesTransferred(bytesToRead)
        return bytesToRead
    }
}