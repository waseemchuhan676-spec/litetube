package com.litetube.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the signed-config canonicalizer + parser
 * (RemoteConfigJson — Android-free, so these run on the JVM).
 * The signature verification itself needs android.util.Base64 +
 * java.security Ed25519 and is NOT covered here; it was verified
 * out of band against the live v1 file with openssl (see the
 * v1.15.0 section in litetube-phase2-sabr-playback-2026-12-08.md).
 */
class RemoteConfigTest {

    /** The exact v1 config object, as served (pretty-printed). */
    private val v1Envelope = """
        {
          "config": {
            "client": "mweb",
            "endpoints": {},
            "fallbackOrder": ["progressive", "dash", "sabr"],
            "featureFlags": {"configLiveTest": true},
            "notes": "v1 initial signed config. No behaviour change vs baked-in defaults except diagnostics (cfg=v1). client mweb = current default; fallbackOrder matches the baked-in playbackSourceFor order (progressive direct URL, then dash, then sabr); empty endpoints/sabr = use baked-in defaults.",
            "sabr": {},
            "version": 1
          },
          "keyId": "lt-config-1",
          "signature": "Qk32TubdOV27k8TUaAiFWYTx/I+7b3n8tnpGTHqEfJ2lfaOi8www5z/WVPzTcw2Zjrnlx2YlWBmC7NmVWEVkDQ==",
          "version": 1
        }
    """.trimIndent()

    /** The exact canonical bytes the v1 signature covers (429). */
    private val v1Canonical =
        "{\"client\":\"mweb\",\"endpoints\":{},\"fallbackOrder\":[\"progressive\",\"dash\",\"sabr\"]," +
            "\"featureFlags\":{\"configLiveTest\":true}," +
            "\"notes\":\"v1 initial signed config. No behaviour change vs baked-in defaults except diagnostics (cfg=v1). " +
            "client mweb = current default; fallbackOrder matches the baked-in playbackSourceFor order " +
            "(progressive direct URL, then dash, then sabr); empty endpoints/sabr = use baked-in defaults.\"," +
            "\"sabr\":{},\"version\":1}"

    @Test
    fun v1CanonicalBytesAreExact() {
        val (canonical, parsed, signature) =
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(v1Envelope))
        assertEquals(429, canonical.toByteArray(Charsets.UTF_8).size)
        assertEquals(v1Canonical, canonical)
        assertEquals(1, parsed.version)
        assertEquals("mweb", parsed.client)
        assertEquals(listOf("progressive", "dash", "sabr"), parsed.fallbackOrder)
        assertTrue(parsed.configLiveTest)
        assertEquals(
            "Qk32TubdOV27k8TUaAiFWYTx/I+7b3n8tnpGTHqEfJ2lfaOi8www5z/WVPzTcw2Zjrnlx2YlWBmC7NmVWEVkDQ==",
            signature
        )
    }

    @Test
    fun keysAreSortedRecursively() {
        val parsed = RemoteConfigJson.parse("""{"b":1,"a":{"d":2,"c":3},"c":[3,2,1]}""")
        assertEquals("""{"a":{"c":3,"d":2},"b":1,"c":[3,2,1]}""", RemoteConfigJson.canonical(parsed))
    }

    @Test
    fun stringEscapingMatchesPython() {
        // " and \ escaped; \n \t short forms; 0x01 -> \u0001
        // lowercase hex; / NOT escaped; non-ASCII emitted raw.
        // Raw Kotlin string, so the JSON escapes reach the parser
        // literally.
        val parsed = RemoteConfigJson.parse(
            """{"s":"a\"b\\c/d\n\t\u0001café →"}"""
        )
        assertEquals(
            "{\"s\":\"a\\\"b\\\\c/d\\n\\t\\u0001caf\u00e9 \u2192\"}",
            RemoteConfigJson.canonical(parsed)
        )
    }

    @Test
    fun numbersMatchPython() {
        assertEquals("1", RemoteConfigJson.pythonNumber("1"))
        assertEquals("-42", RemoteConfigJson.pythonNumber("-42"))
        assertEquals("1.5", RemoteConfigJson.pythonNumber("1.5"))
        assertEquals("100.0", RemoteConfigJson.pythonNumber("100.0"))
        assertEquals("123456789.0", RemoteConfigJson.pythonNumber("123456789.0"))
        assertEquals("1e+16", RemoteConfigJson.pythonNumber("1e16"))
        assertEquals("1.5e-07", RemoteConfigJson.pythonNumber("1.5e-7"))
        assertEquals("0.0001", RemoteConfigJson.pythonNumber("0.0001"))
    }

    @Test
    fun duplicateKeyKeepsLastValueLikePython() {
        val parsed = RemoteConfigJson.parse("""{"a":1,"a":2}""")
        assertEquals("""{"a":2}""", RemoteConfigJson.canonical(parsed))
    }

    @Test
    fun wrongKeyIdIsRejected() {
        val bad = v1Envelope.replace("lt-config-1", "lt-config-2")
        assertThrows(JsonParseException::class.java) {
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(bad))
        }
    }

    @Test
    fun envelopeVersionMismatchIsRejected() {
        val doc =
            """{"config":{"version":1},"signature":"eQ==","keyId":"lt-config-1","version":2}"""
        assertThrows(JsonParseException::class.java) {
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(doc))
        }
    }

    @Test
    fun missingSignatureIsRejected() {
        val doc = """{"config":{"version":1},"keyId":"lt-config-1","version":1}"""
        assertThrows(JsonParseException::class.java) {
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(doc))
        }
    }

    @Test
    fun trailingContentIsRejected() {
        assertThrows(JsonParseException::class.java) {
            RemoteConfigJson.parse("""{"a":1} garbage""")
        }
    }

    @Test
    fun unknownFallbackEntriesAreDropped() {
        val (ignored, parsed, ignoredSig) = RemoteConfigJson.parseEnvelope(
            RemoteConfigJson.parse(
                """{"config":{"version":2,"fallbackOrder":["sabr","hls","dash","sabr"]},""" +
                    """"signature":"eQ==","keyId":"lt-config-1","version":2}"""
            )
        )
        assertEquals(listOf("sabr", "dash"), parsed.fallbackOrder)
        assertEquals(2, parsed.version)
    }

    @Test
    fun outOfRangeSabrTimeoutsAreIgnored() {
        val (ignored, parsed, ignoredSig) = RemoteConfigJson.parseEnvelope(
            RemoteConfigJson.parse(
                """{"config":{"version":2,"sabr":{"connectTimeoutMs":50,"readTimeoutMs":999999}},""" +
                    """"signature":"eQ==","keyId":"lt-config-1","version":2}"""
            )
        )
        assertEquals(null, parsed.sabrConnectTimeoutMs)
        assertEquals(null, parsed.sabrReadTimeoutMs)
    }
}
