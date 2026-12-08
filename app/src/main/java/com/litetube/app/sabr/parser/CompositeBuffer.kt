/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.parser.CompositeBuffer — package
 * renamed to com.litetube.app.sabr.parser; otherwise unchanged. See the
 * README in com.litetube.app.sabr for the full attribution note.
 */
package com.litetube.app.sabr.parser

import kotlin.math.min

/**
 * A buffer that wraps multiple smaller contiguous buffers,
 * allowing to treat them, as if they were a single buffer.
 */
class CompositeBuffer(
    private val data: List<ByteArray>,
) {
    // (v1.14.3 Stage V, item 58d) TAG for consistency with the rest
    // of the SABR layer. No log is added: the spec names no log for
    // this file, and no speculative logging is added in this pass.
    companion object {
        private const val TAG = "CompositeBuffer"
    }

    private var position: Int = 0
    private val length = data.sumOf { it.size }

    /**
     * Returns the number of [Byte]s remaining in the buffer.
     */
    fun remaining() = length - position

    /**
     * Returns whether the buffer still has [Byte]s to read.
     */
    fun hasRemaining() = position != length

    /**
     * Transfers [length] bytes into [destination] starting at [offset].
     */
    @Throws(IndexOutOfBoundsException::class)
    fun read(destination: ByteArray, offset: Int, length: Int) {
        if (destination.size < offset + length) {
            throw IndexOutOfBoundsException("Destination buffer does not have enough space to hold ${offset + length} bytes" )
        }

        var bytesTransferred = 0
        var globalOffset = 0
        var writeOffset = offset

        for (chunk in data) {
            if (position >= globalOffset + chunk.size) {
                globalOffset += chunk.size
                continue
            }

            val chunkOffset = position - globalOffset
            val available = chunk.size - chunkOffset
            val remaining = length - bytesTransferred
            val toCopy = min(available, remaining)

            chunk.copyInto(
                destination,
                writeOffset,
                chunkOffset,
                chunkOffset + toCopy
            )

            position += toCopy
            writeOffset += toCopy
            bytesTransferred += toCopy

            if (bytesTransferred == length) break
            globalOffset += chunk.size
        }
    }
}
