/*
 * (v1.14.3 Stage I, spec items 14/16/17) Incremental UMP framing for the
 * streaming SABR read.
 *
 * Extracted verbatim from SabrClient (which owned this logic inline in
 * v1.14.0–v1.14.2) so it is unit-testable without Android: this file has
 * no Android, Media3 or network dependencies.
 *
 * - Amortised-growth pending buffer (item 17): the v1.14.0 code did
 *   `pending.copyOf(pending.size + read)` on EVERY 64 KiB read — O(n^2)
 *   over a batch. Here the backing array doubles when it runs out and
 *   the consumed prefix is reclaimed by sliding the window, so appends
 *   are amortised O(1). Consuming a complete part only advances `head`
 *   (plus an occasional compaction); the one remaining copy per part is
 *   the slice handed to UmpParser, which needs a standalone ByteArray.
 * - Round-1 framing fix (8 Dec 2026, code 3003) preserved EXACTLY:
 *   UMP part wire format is varint(part type) varint(data length)
 *   data — the SECOND varint's VALUE is the data length. Using the
 *   type value as the length desyncs the whole stream (see
 *   [partLengthAt]).
 * - Truncated batch (item 14): [finish] throws when the batch ends
 *   mid-part instead of asserting.
 * - Part-length cap (item 16): [partLengthAt] rejects totals above
 *   256 MB instead of buffering forever.
 */
package com.litetube.app.sabr.parser

/** Maximum total bytes of one UMP part (spec item 16). */
internal const val MAX_UMP_PART_BYTES = 256 * 1024 * 1024

/**
 * Holds the not-yet-parsed tail of a SABR response body and yields
 * complete UMP parts from it.
 *
 * Usage: [feed] each network read chunk, call [drainParts] after each
 * feed (and once at end-of-stream), then [finish] to detect a batch
 * that ended mid-part.
 */
internal class UmpStreamFramer {
    private var buf = ByteArray(INITIAL_CAPACITY)
    private var head = 0
    private var tail = 0

    /** Bytes buffered but not yet consumed as a complete part. */
    val pendingBytes: Int get() = tail - head

    /**
     * Appends [length] bytes from [chunk]. Growth is amortised
     * (doubling) and the consumed prefix is reclaimed first.
     */
    fun feed(chunk: ByteArray, length: Int = chunk.size) {
        require(length >= 0 && length <= chunk.size) {
            "feed length $length out of range for chunk size ${chunk.size}"
        }
        if (length == 0) return
        if (tail + length > buf.size) {
            if (head > 0) {
                buf.copyInto(buf, 0, head, tail)
                tail -= head
                head = 0
            }
            if (tail + length > buf.size) {
                var newSize = buf.size * 2
                while (newSize < tail + length) newSize *= 2
                buf = buf.copyOf(newSize)
            }
        }
        chunk.copyInto(buf, tail, 0, length)
        tail += length
    }

    /**
     * Parses and delivers every complete UMP part currently buffered,
     * in order. An incomplete part stays buffered verbatim for the
     * next [feed]. Throws [IllegalStateException] when a buffered part
     * claims an impossible length ([partLengthAt]) or cannot be parsed.
     */
    fun drainParts(action: (UmpParser.Part) -> Unit) {
        while (true) {
            // Bound the peek at `tail`: bytes past it are unwritten
            // capacity, not buffered data.
            val partLength = partLengthAt(buf, head, tail) ?: return
            if (pendingBytes < partLength) return
            val partBytes = buf.copyOfRange(head, head + partLength)
            head += partLength
            val part = UmpParser(partBytes).readPart()
                ?: throw IllegalStateException("SabrClient: failed to parse a complete UMP part")
            action(part)
            // Keep the window from drifting: once the consumed prefix
            // is at least half the buffer, slide the remainder down.
            if (head > 0 && head * 2 >= buf.size) {
                buf.copyInto(buf, 0, head, tail)
                tail -= head
                head = 0
            }
        }
    }

    /**
     * Call at end-of-stream. Throws when the batch ended mid-part
     * (spec item 14) instead of silently dropping the leftover bytes.
     */
    fun finish() {
        if (pendingBytes > 0) {
            throw IllegalStateException("SABR batch ended mid-part: $pendingBytes leftover bytes")
        }
    }

    companion object {
        private const val INITIAL_CAPACITY = 64 * 1024
    }
}

/**
 * Total length in bytes of the UMP part starting at [offset] in [bytes],
 * or null when the part's header (type/size varints) is not fully
 * buffered yet. Only bytes before [endExclusive] count as buffered
 * (defaults to the whole array; the framer passes its `tail` so the
 * peek never reads unwritten backing capacity as if it were data).
 *
 * @throws IllegalStateException if the part claims a length above
 * [MAX_UMP_PART_BYTES] (corrupt stream) instead of buffering forever.
 */
internal fun partLengthAt(bytes: ByteArray, offset: Int, endExclusive: Int = bytes.size): Int? {
    // UMP part wire format: varint(part type) varint(data length) data.
    // The FIRST varint is the type, the SECOND varint's VALUE is the
    // data length — do not mix them up: using the type value as the
    // length desyncs the whole stream (the part is sliced at the wrong
    // boundary, following parts parse from mid-payload, and the segment
    // bytes fed to ExoPlayer are garbage -> code 3003
    // UnrecognizedInputFormatException on the phone, 8 Dec 2026).
    val (_, typeLen) = readVarintAt(bytes, offset, endExclusive) ?: return null
    val (size, sizeLen) = readVarintAt(bytes, offset + typeLen, endExclusive) ?: return null
    val total = typeLen.toLong() + sizeLen.toLong() + size.toLong()
    if (total > MAX_UMP_PART_BYTES) {
        throw IllegalStateException("SABR part too large: $total bytes (cap $MAX_UMP_PART_BYTES bytes)")
    }
    return total.toInt()
}

/**
 * Reads a UMP varint starting at [offset] in [bytes] without consuming
 * anything: returns the value and the number of bytes it occupies, or
 * null when the varint is not fully buffered yet (only bytes before
 * [endExclusive] count as buffered). The decoding is identical to
 * [UmpParser.readVarint] — keep the two in sync.
 */
internal fun readVarintAt(bytes: ByteArray, offset: Int, endExclusive: Int = bytes.size): Pair<UInt, Int>? {
    if (offset >= endExclusive) return null
    val prefix = bytes[offset].toUByte()

    // decode the size from the first 5 bits
    // [0...4] bits corresponds to a size of 1...5 bytes
    val varintSize = minOf(prefix.inv().countLeadingZeroBits(), 4) + 1
    if (offset + varintSize > endExclusive) return null

    var shift = 0
    var result = 0u

    if (varintSize != 5) {
        shift = 8 - varintSize
        // compute mask of prefix
        val mask = (1u shl shift) - 1u
        result = result or (prefix.toUInt() and mask)
    }

    for (i in 1 until varintSize) {
        val byte = bytes[offset + i].toUByte().toUInt() // unsigned: Byte.toUInt() sign-extends
        result = result or (byte shl shift)
        shift += 8
    }

    return result to varintSize
}
