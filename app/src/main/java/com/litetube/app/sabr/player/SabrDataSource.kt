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
        val playbackRequest = dataSpec.customData as PlaybackRequest?

        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        val segment = try {
            sabrClient.getNextSegment(playbackRequest!!)!!
        } catch (e: Exception) {
            Log.e(
                SabrClient::class.java.name,
                "open: failed to get segment ${playbackRequest!!.segment} for ${playbackRequest.format.itag}: $e"
            )
            // Preserve the SABR exception as the cause (upstream threw a
            // bare IOException()): the player error UI needs the real cause
            // to tell a SABR error / attestation failure / reload apart.
            throw IOException("Sabr segment load failed: ${e.message}", e)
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
            SabrClient::class.java.name,
            "open: segment itag=${segment.header.itag} seq=${segment.header.sequenceNumber} init=${segment.header.isInitSeg} bytes=${segment.length()} firstBytes=$firstBytes"
        )

        data = CompositeBuffer(segment.data)
        return data!!.remaining().toLong()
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
        assert(data != null)
        if (length == 0) {
            return 0;
        }

        if (!data!!.hasRemaining()) {
            return C.RESULT_END_OF_INPUT
        }

        val bytesToRead = minOf(length, data!!.remaining())
        data!!.read(buffer, offset, bytesToRead)

        // this is not the actual amount of bytes transferred, since the SABR stream has some overhead,
        // e.g. for format metadata
        bytesTransferred(bytesToRead)
        return bytesToRead
    }
}