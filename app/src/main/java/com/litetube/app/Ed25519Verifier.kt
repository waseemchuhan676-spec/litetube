package com.litetube.app

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure-Kotlin Ed25519 verification (Phase 2, v1.15.16) for API
 * 24–27, where `Signature.getInstance("Ed25519")` does not exist
 * (it arrived in API 28) and the signed remote config was always
 * rejected on old TV boxes. No new dependency (BouncyCastle/Tink
 * would add megabytes to a low-RAM TV app for one signature check
 * at launch): RFC 8032 verification with [BigInteger] field
 * arithmetic in extended twisted-Edwards coordinates.
 *
 * Verification only — no signing, no private key anywhere near
 * this file. The equation checked is the RFC 8032 cofactorless
 * one, [S]B = R + [k]A with k = SHA-512(R || A || M), plus the
 * standard hardening: S must be in [0, L), and neither the public
 * key nor R may be a small-order point. RemoteConfig prefers the
 * platform verifier where it exists and falls back to this.
 * Unit-tested against the RFC 8032 vectors and the live v1
 * config signature (Ed25519VerifierTest).
 */
internal object Ed25519Verifier {

    private val P: BigInteger =
        BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.valueOf(2).pow(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = mod(
        BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
    )
    private val I: BigInteger =
        BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    /** Extended coordinates (X, Y, T, Z) with x = X/Z, y = Y/Z. */
    private class Point(
        val x: BigInteger,
        val y: BigInteger,
        val t: BigInteger,
        val z: BigInteger
    )

    private val IDENTITY = Point(
        BigInteger.ZERO, BigInteger.ONE, BigInteger.ZERO, BigInteger.ONE
    )

    private val BASE: Point by lazy {
        val by = mod(BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(P)))
        // Base point x is even (sign bit 0 in its encoding).
        val bx = recoverX(by, signBit = 0)
            ?: error("Ed25519 base point recovery failed")
        Point(bx, by, mod(bx.multiply(by)), BigInteger.ONE)
    }

    private fun mod(v: BigInteger): BigInteger = v.mod(P)

    /** x from y and the sign (LSB) of x, or null when no curve
     *  point has this y. p = 5 (mod 8) square root. */
    private fun recoverX(y: BigInteger, signBit: Int): BigInteger? {
        val y2 = mod(y.multiply(y))
        val xx = mod(
            y2.subtract(BigInteger.ONE).multiply(
                mod(D.multiply(y2).add(BigInteger.ONE)).modInverse(P)
            )
        )
        var x = xx.modPow(
            P.add(BigInteger.valueOf(3)).shiftRight(3), P
        )
        if (mod(x.multiply(x)) != xx) {
            x = mod(x.multiply(I))
        }
        if (mod(x.multiply(x)) != xx) return null
        if (x == BigInteger.ZERO && signBit == 1) return null
        if (x.testBit(0) != (signBit == 1)) x = P.subtract(x)
        return x
    }

    /** Decodes a 32-byte compressed point, or null when invalid
     *  (y >= p, no such point, or small order). */
    private fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val signBit = (bytes[31].toInt() shr 7) and 1
        val yBytes = bytes.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = littleEndianToBigInteger(yBytes)
        if (y >= P) return null
        val x = recoverX(y, signBit) ?: return null
        val point = Point(x, y, mod(x.multiply(y)), BigInteger.ONE)
        // Small-order points (order dividing 8) enable forgery
        // classes against cofactorless verification; the real
        // config key and any honest R are prime-order.
        if (isIdentity(scalarMultiply(point, BigInteger.valueOf(8)))) {
            return null
        }
        return point
    }

    private fun littleEndianToBigInteger(bytes: ByteArray): BigInteger {
        var result = BigInteger.ZERO
        for (i in bytes.indices.reversed()) {
            result = result.shiftLeft(8)
                .add(BigInteger.valueOf(bytes[i].toLong() and 0xFF))
        }
        return result
    }

    /** Extended-coordinate addition for a = -1 (RFC 8032 §6). */
    private fun add(p1: Point, p2: Point): Point {
        val a = mod(p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)))
        val b = mod(p1.y.add(p1.x).multiply(p2.y.add(p2.x)))
        val c = mod(
            BigInteger.valueOf(2).multiply(D).multiply(p1.t).multiply(p2.t)
        )
        val d = mod(BigInteger.valueOf(2).multiply(p1.z).multiply(p2.z))
        val e = mod(b.subtract(a))
        val f = mod(d.subtract(c))
        val g = mod(d.add(c))
        val h = mod(b.add(a))
        return Point(
            mod(e.multiply(f)),
            mod(g.multiply(h)),
            mod(e.multiply(h)),
            mod(f.multiply(g))
        )
    }

    private fun double(p: Point): Point {
        val a = mod(p.x.multiply(p.x))
        val b = mod(p.y.multiply(p.y))
        val c = mod(BigInteger.valueOf(2).multiply(p.z).multiply(p.z))
        val d = mod(a.negate())
        val e = mod(
            p.x.add(p.y).multiply(p.x.add(p.y)).subtract(a).subtract(b)
        )
        val g = mod(d.add(b))
        val f = mod(g.subtract(c))
        val h = mod(d.subtract(b))
        return Point(
            mod(e.multiply(f)),
            mod(g.multiply(h)),
            mod(e.multiply(h)),
            mod(f.multiply(g))
        )
    }

    private fun scalarMultiply(point: Point, scalar: BigInteger): Point {
        var result = IDENTITY
        var addend = point
        var k = scalar
        while (k > BigInteger.ZERO) {
            if (k.testBit(0)) result = add(result, addend)
            addend = double(addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun isIdentity(p: Point): Boolean =
        mod(p.x) == BigInteger.ZERO && mod(p.y.subtract(p.z)) == BigInteger.ZERO

    private fun pointsEqual(p1: Point, p2: Point): Boolean =
        mod(p1.x.multiply(p2.z)) == mod(p2.x.multiply(p1.z)) &&
            mod(p1.y.multiply(p2.z)) == mod(p2.y.multiply(p1.z))

    /**
     * True when [signature] (64 bytes) is a valid Ed25519
     * signature of [message] under [publicKey] (32 raw bytes).
     * Never throws — malformed input is simply false (fail
     * closed, exactly like the platform path).
     */
    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray
    ): Boolean {
        return try {
            if (publicKey.size != 32 || signature.size != 64) return false
            val a = decode(publicKey) ?: return false
            val rBytes = signature.copyOfRange(0, 32)
            val r = decode(rBytes) ?: return false
            val s = littleEndianToBigInteger(signature.copyOfRange(32, 64))
            if (s >= L) return false
            val digest = MessageDigest.getInstance("SHA-512").apply {
                update(rBytes)
                update(publicKey)
                update(message)
            }.digest()
            val k = littleEndianToBigInteger(digest)
            pointsEqual(
                scalarMultiply(BASE, s),
                add(r, scalarMultiply(a, k))
            )
        } catch (e: Exception) {
            false
        }
    }
}
