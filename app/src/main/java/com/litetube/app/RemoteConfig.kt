package com.litetube.app

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.File
import java.math.BigDecimal
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Signed remote config (v1.15.0) — settings only, never code.
 *
 * Server side: a static file on our own Vercel site
 * (https://littletube.vercel.app/litetube-config.json), envelope
 * `{config, signature, keyId, version}`. The private Ed25519 key
 * lives ONLY in ~/workspace/.litetube-keystore/ (never in any repo,
 * never in chat, never in logs); the public key below is baked in.
 * Rotation = ship a new public key in an app update; configs signed
 * with the old key then stop verifying by design.
 *
 * Contract (exact — the signature depends on it):
 * - The signature covers the CANONICAL JSON of the `config` object
 *   only: Python json.dumps(sort_keys=True, separators=(",", ":"),
 *   ensure_ascii=False), UTF-8 bytes. v1 canonical bytes are 322.
 * - keyId must be "lt-config-1". Envelope `version` must equal
 *   `config.version`. A remote version LOWER than the active one is
 *   rejected (rollback protection).
 * - Fallback chain: signed remote config -> cached last-good config
 *   -> baked-in defaults. No fetch (offline) = keep cached/defaults,
 *   no error shown to the user.
 * - Unknown fields are ignored everywhere (forward compatibility).
 * - Any failure (bad signature, wrong keyId, missing fields, stale
 *   version, parse error) rejects that config ENTIRELY; a partially
 *   verified config is never applied.
 * - NOTHING secret is ever logged: no signature value, no key
 *   material, no token. Presence/version/source only.
 *
 * What v1 wires (and what it deliberately does NOT):
 * - client: the player client. v1 signs "mweb", which IS the baked-in
 *   default (YoutubeRepository init), so v1 changes nothing. An
 *   unknown client value keeps the current client. A changed client
 *   applies to NewPipe for later resolves (YoutubeRepository init
 *   picks it up for the first resolve; a later remote change is
 *   applied directly once NewPipe is initialised).
 * - fallbackOrder: PARSED, validated and logged, but NOT applied to
 *   playback selection in v1 — see the note on [DEFAULT_FALLBACK_ORDER].
 *   The selection code keeps its baked-in order until a corrected
 *   signed v1 is issued (see the report in
 *   litetube-phase2-sabr-playback-2026-12-08.md).
 * - sabr.connectTimeoutMs / sabr.readTimeoutMs: applied to the SABR
 *   OkHttp client, which is built fresh per SabrClient (per playback
 *   session), so a config change applies to the next session, not a
 *   running one. v1 signs an empty sabr object -> baked-in 30 s.
 * - endpoints: parsed and stored, NOT wired — there is no single
 *   place in the code that reads endpoint paths (SABR endpoint comes
 *   from the extractor's YoutubeSabrInfo; search/player paths are
 *   NewPipe internals). Do not fake this wiring.
 * - featureFlags.configLiveTest: when true, the diagnostics overlay
 *   (long-press SABR debug line) and the error detail line carry a
 *   `cfg=v<version>` marker — the visible proof the config channel
 *   is live. When false/absent, no marker. v1 signs true.
 * - notes: human-readable only, never shown to users.
 *
 * minSdk is 24: Signature.getInstance("Ed25519") exists only from
 * API 28 — on older APIs the pure-Kotlin Ed25519Verifier checks
 * the same signature instead (Phase 2), so old TV boxes are no
 * longer locked out of signed config. Either path fails closed.
 * Base64 uses android.util.Base64, NOT java.util.Base64 (API 26).
 */

// ---------------------------------------------------------------------------
// Android-free JSON model: parser + canonicalizer + config extraction.
// Kept free of android.* so RemoteConfigTest can exercise it on the JVM.
// ---------------------------------------------------------------------------

/** A parsed JSON value. Numbers keep their raw literal so the
 *  canonicalizer can reproduce Python's form exactly for integers
 *  (the only numbers a signed config carries today). */
sealed interface JsonValue {
    data class Obj(val entries: Map<String, JsonValue>) : JsonValue
    data class Arr(val items: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Num(val raw: String) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data object Null : JsonValue
}

class JsonParseException(message: String) : Exception(message)

/** Minimal strict JSON parser (objects, arrays, strings, numbers,
 *  true/false/null). No extensions, no trailing content allowed. */
private class JsonParser(private val text: String) {
    private var pos = 0

    fun parse(): JsonValue {
        skipWs()
        val value = parseValue()
        skipWs()
        if (pos != text.length) throw JsonParseException("trailing content at $pos")
        return value
    }

    private fun skipWs() {
        while (pos < text.length && text[pos] in " \t\n\r") pos++
    }

    private fun parseValue(): JsonValue {
        if (pos >= text.length) throw JsonParseException("unexpected end of input")
        return when (val c = text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> JsonValue.Str(parseString())
            't' -> parseLiteral("true", JsonValue.Bool(true))
            'f' -> parseLiteral("false", JsonValue.Bool(false))
            'n' -> parseLiteral("null", JsonValue.Null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw JsonParseException("unexpected character '$c' at $pos")
        }
    }

    private fun parseLiteral(word: String, value: JsonValue): JsonValue {
        if (!text.startsWith(word, pos)) throw JsonParseException("bad literal at $pos")
        pos += word.length
        return value
    }

    private fun parseObject(): JsonValue.Obj {
        pos++ // '{'
        val entries = LinkedHashMap<String, JsonValue>()
        skipWs()
        if (pos < text.length && text[pos] == '}') {
            pos++
            return JsonValue.Obj(entries)
        }
        while (true) {
            skipWs()
            if (pos >= text.length || text[pos] != '"') {
                throw JsonParseException("expected object key at $pos")
            }
            val key = parseString()
            skipWs()
            if (pos >= text.length || text[pos] != ':') {
                throw JsonParseException("expected ':' at $pos")
            }
            pos++
            skipWs()
            // Python json.loads keeps the LAST value for a duplicate
            // key; the map put does the same.
            entries[key] = parseValue()
            skipWs()
            if (pos >= text.length) throw JsonParseException("unterminated object")
            when (text[pos]) {
                ',' -> {
                    pos++
                    continue
                }
                '}' -> {
                    pos++
                    return JsonValue.Obj(entries)
                }
                else -> throw JsonParseException("expected ',' or '}' at $pos")
            }
        }
    }

    private fun parseArray(): JsonValue.Arr {
        pos++ // '['
        val items = ArrayList<JsonValue>()
        skipWs()
        if (pos < text.length && text[pos] == ']') {
            pos++
            return JsonValue.Arr(items)
        }
        while (true) {
            skipWs()
            items.add(parseValue())
            skipWs()
            if (pos >= text.length) throw JsonParseException("unterminated array")
            when (text[pos]) {
                ',' -> {
                    pos++
                    continue
                }
                ']' -> {
                    pos++
                    return JsonValue.Arr(items)
                }
                else -> throw JsonParseException("expected ',' or ']' at $pos")
            }
        }
    }

    private fun parseString(): String {
        // text[pos] == '"'
        pos++
        val out = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= text.length) throw JsonParseException("unterminated escape")
                    when (val e = text[pos++]) {
                        '"', '\\', '/' -> out.append(e)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            val code = parseHex4()
                            if (code in 0xD800..0xDBFF && pos + 1 < text.length &&
                                text[pos] == '\\' && text[pos + 1] == 'u'
                            ) {
                                // Surrogate pair: a high surrogate
                                // followed by \uXXXX low surrogate.
                                val saved = pos
                                pos += 2
                                val low = parseHex4()
                                if (low in 0xDC00..0xDFFF) {
                                    out.append(code.toChar())
                                    out.append(low.toChar())
                                } else {
                                    // Not a pair: emit the high
                                    // surrogate, rewind, let the next
                                    // \uXXXX parse on its own.
                                    out.append(code.toChar())
                                    pos = saved
                                }
                            } else {
                                out.append(code.toChar())
                            }
                        }
                        else -> throw JsonParseException("bad escape '\\$e'")
                    }
                }
                else -> {
                    if (c < ' ') throw JsonParseException("control character in string")
                    out.append(c)
                }
            }
        }
        throw JsonParseException("unterminated string")
    }

    private fun parseHex4(): Int {
        if (pos + 4 > text.length) throw JsonParseException("bad \\u escape")
        var value = 0
        repeat(4) {
            val digit = text[pos++].digitToIntOrNull(16)
                ?: throw JsonParseException("bad \\u escape")
            value = value * 16 + digit
        }
        return value
    }

    private fun parseNumber(): JsonValue.Num {
        val start = pos
        if (pos < text.length && text[pos] == '-') pos++
        if (pos >= text.length || text[pos] !in '0'..'9') {
            throw JsonParseException("bad number at $start")
        }
        if (text[pos] == '0') {
            pos++
        } else {
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && text[pos] == '.') {
            pos++
            if (pos >= text.length || text[pos] !in '0'..'9') {
                throw JsonParseException("bad number at $start")
            }
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
            if (pos >= text.length || text[pos] !in '0'..'9') {
                throw JsonParseException("bad number at $start")
            }
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        return JsonValue.Num(text.substring(start, pos))
    }
}

/**
 * Canonical JSON + config extraction. Pure Kotlin, no android.*
 * Canonical form = Python json.dumps(sort_keys=True,
 * separators=(",", ":"), ensure_ascii=False):
 * keys sorted recursively, compact separators (no spaces), string
 * escaping matching Python (" and \ and control chars as \uXXXX
 * with LOWERCASE hex; forward slash NOT escaped; non-ASCII emitted
 * as raw UTF-8, not \u escapes).
 */
object RemoteConfigJson {
    fun parse(text: String): JsonValue = JsonParser(text).parse()

    fun canonical(value: JsonValue): String {
        val out = StringBuilder()
        writeCanonical(value, out)
        return out.toString()
    }

    private fun writeCanonical(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonValue.Obj -> {
                out.append('{')
                // Python sort_keys sorts by Unicode code point; Kotlin
                // String compareTo is UTF-16 code-unit order. Identical
                // for ASCII keys (every key a signed config carries);
                // differs only for keys with astral-plane characters.
                value.entries.entries.sortedBy { it.key }.forEachIndexed { index, entry ->
                    if (index > 0) out.append(',')
                    writeCanonicalString(entry.key, out)
                    out.append(':')
                    writeCanonical(entry.value, out)
                }
                out.append('}')
            }
            is JsonValue.Arr -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    writeCanonical(item, out)
                }
                out.append(']')
            }
            is JsonValue.Str -> writeCanonicalString(value.value, out)
            is JsonValue.Num -> out.append(pythonNumber(value.raw))
            is JsonValue.Bool -> out.append(if (value.value) "true" else "false")
            JsonValue.Null -> out.append("null")
        }
    }

    /** Python string escaping for json.dumps(ensure_ascii=False):
     *  " -> \", \ -> \\, \b \f \n \r \t short forms, other control
     *  chars (< 0x20) -> \uXXXX lowercase hex. / is NOT escaped.
     *  Everything else (including non-ASCII) is emitted raw. */
    fun writeCanonicalString(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (c < ' ') {
                        out.append("\\u")
                        out.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(c)
                    }
                }
            }
        }
        out.append('"')
    }

    /**
     * Python repr for a JSON number literal. Integer literals pass
     * through exactly (arbitrary precision, same as Python ints).
     * Non-integers use Python float repr rules: plain decimal for
     * 1e-4 <= |v| < 1e16 (with ".0" for integral floats), exponent
     * form outside that range with a signed, min-2-digit exponent
     * ("1e+16", "1.5e-07"). A literal so large it overflows Double
     * throws — verification then fails closed.
     */
    fun pythonNumber(raw: String): String {
        if (raw.matches(Regex("-?\\d+"))) return raw
        val d = raw.toDoubleOrNull()
            ?: throw JsonParseException("bad number '$raw'")
        if (!d.isFinite()) throw JsonParseException("non-finite number '$raw'")
        if (d == 0.0) return if (raw.startsWith("-")) "-0.0" else "0.0"
        val abs = kotlin.math.abs(d)
        if (d == kotlin.math.floor(d) && abs < 1e16) {
            return "${d.toLong()}.0"
        }
        if (abs >= 1e-4 && abs < 1e16) {
            // BigDecimal.valueOf uses Double.toString (shortest
            // round-trip digits) and toPlainString expands it without
            // an exponent — the plain-decimal Python form.
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()
        }
        // Exponent form: Java "1.0E16" / "1.5E-7" -> Python
        // "1e+16" / "1.5e-07".
        val java = d.toString()
        val ePos = java.indexOf('E')
        if (ePos < 0) return java
        var mantissa = java.substring(0, ePos)
        if (mantissa.endsWith(".0")) mantissa = mantissa.dropLast(2)
        val exp = java.substring(ePos + 1).toInt()
        val expText = if (exp >= 0) "+${exp.toString().padStart(2, '0')}"
            else "-${(-exp).toString().padStart(2, '0')}"
        return "${mantissa}e$expText"
    }

    /** The raw (unresolved) fields of a verified-envelope config.
     *  [client] is the literal string from the config, or null when
     *  absent — an UNKNOWN client value is NOT an error here; apply
     *  time keeps the current client instead (see RemoteConfig). */
    data class ParsedConfig(
        val version: Int,
        val client: String?,
        val fallbackOrder: List<String>,
        val endpoints: Map<String, String>,
        val sabrConnectTimeoutMs: Long?,
        val sabrReadTimeoutMs: Long?,
        val configLiveTest: Boolean,
        val notes: String?
    )

    /**
     * Structural validation of a parsed envelope. Returns the
     * canonical JSON of the `config` object (the exact bytes the
     * signature covers), the parsed config fields, and the base64
     * signature string. Throws JsonParseException on any structural
     * problem — the caller rejects the envelope. The SIGNATURE itself
     * is verified by RemoteConfig (needs android.util.Base64 + java.security).
     * Required: config (object), signature (string), keyId (string,
     * must be "lt-config-1"), version (int, must equal
     * config.version), config.version (int >= 1). Everything else
     * is optional; a wrongly-typed optional field is ignored, not
     * fatal — unknown fields are ignored everywhere.
     */
    fun parseEnvelope(root: JsonValue): Triple<String, ParsedConfig, String> {
        val envelope = root as? JsonValue.Obj
            ?: throw JsonParseException("envelope is not an object")
        val configValue = envelope.entries["config"]
            ?: throw JsonParseException("envelope missing 'config'")
        val configObj = configValue as? JsonValue.Obj
            ?: throw JsonParseException("'config' is not an object")
        val signature = envelope.entries["signature"] as? JsonValue.Str
            ?: throw JsonParseException("envelope missing 'signature'")
        if (signature.value.isBlank()) {
            throw JsonParseException("'signature' is blank")
        }
        val keyId = envelope.entries["keyId"] as? JsonValue.Str
            ?: throw JsonParseException("envelope missing 'keyId'")
        if (keyId.value != RemoteConfig.EXPECTED_KEY_ID) {
            throw JsonParseException("wrong keyId '${keyId.value}'")
        }
        val envelopeVersion = (envelope.entries["version"] as? JsonValue.Num)
            ?.raw?.toIntOrNull()
            ?: throw JsonParseException("envelope 'version' is not an integer")
        val configVersion = (configObj.entries["version"] as? JsonValue.Num)
            ?.raw?.toIntOrNull()
            ?: throw JsonParseException("config 'version' is not an integer")
        if (configVersion < 1) throw JsonParseException("config version $configVersion < 1")
        if (envelopeVersion != configVersion) {
            throw JsonParseException(
                "envelope version $envelopeVersion != config version $configVersion"
            )
        }
        val canonical = canonical(configValue)

        val client = (configObj.entries["client"] as? JsonValue.Str)?.value
        val fallbackOrder = (configObj.entries["fallbackOrder"] as? JsonValue.Arr)
            ?.items
            ?.mapNotNull { (it as? JsonValue.Str)?.value }
            ?.filter { it in RemoteConfig.KNOWN_SOURCES }
            ?.distinct()
            ?: emptyList()
        val endpoints = (configObj.entries["endpoints"] as? JsonValue.Obj)
            ?.entries
            ?.mapNotNull { (key, value) ->
                (value as? JsonValue.Str)?.value?.let { key to it }
            }
            ?.toMap()
            ?: emptyMap()
        val sabrObj = configObj.entries["sabr"] as? JsonValue.Obj
        val sabrConnectTimeoutMs = sabrObj?.entries?.get("connectTimeoutMs")
            ?.let { (it as? JsonValue.Num)?.raw?.toLongOrNull() }
            ?.takeIf { it in RemoteConfig.SABR_TIMEOUT_MIN_MS..RemoteConfig.SABR_TIMEOUT_MAX_MS }
        val sabrReadTimeoutMs = sabrObj?.entries?.get("readTimeoutMs")
            ?.let { (it as? JsonValue.Num)?.raw?.toLongOrNull() }
            ?.takeIf { it in RemoteConfig.SABR_TIMEOUT_MIN_MS..RemoteConfig.SABR_TIMEOUT_MAX_MS }
        val configLiveTest = ((configObj.entries["featureFlags"] as? JsonValue.Obj)
            ?.entries?.get("configLiveTest") as? JsonValue.Bool)?.value ?: false
        val notes = (configObj.entries["notes"] as? JsonValue.Str)?.value

        return Triple(
            canonical,
            ParsedConfig(
                version = configVersion,
                client = client,
                fallbackOrder = fallbackOrder,
                endpoints = endpoints,
                sabrConnectTimeoutMs = sabrConnectTimeoutMs,
                sabrReadTimeoutMs = sabrReadTimeoutMs,
                configLiveTest = configLiveTest,
                notes = notes
            ),
            signature.value
        )
    }
}

// ---------------------------------------------------------------------------
// Android side: verification, fetch, cache, apply.
// ---------------------------------------------------------------------------

/** The active (applied) config: what the app actually runs on. */
data class ActiveRemoteConfig(
    val version: Int,
    val client: String,
    val fallbackOrder: List<String>,
    val endpoints: Map<String, String>,
    val sabrConnectTimeoutMs: Long?,
    val sabrReadTimeoutMs: Long?,
    val configLiveTest: Boolean
)

object RemoteConfig {
    private const val TAG = "RemoteConfig"

    const val CONFIG_URL = "https://littletube.vercel.app/litetube-config.json"
    const val EXPECTED_KEY_ID = "lt-config-1"
    const val CACHE_FILE_NAME = "litetube-config.json"
    private const val MAX_ENVELOPE_BYTES = 65_536

    /** Known playback-source kinds for fallbackOrder. */
    val KNOWN_SOURCES = setOf("sabr", "dash", "progressive")

    /** Known YouTube player clients. Anything else keeps the current
     *  client — the app only wires values it already supports. */
    val KNOWN_CLIENTS = setOf("mweb", "web", "android", "ios", "tv", "visionos", "tv_samsung", "android_vr")

    /** (v1.15.18 ladder) Direct-URL clients first, SABR-capable mweb last.
     *  Signed config client, when set to a non-mweb value, leads the ladder;
     *  fallbackOrder containing "sabr" first flips mweb to the front. */
    fun ladderClients(): List<String> {
        val direct = listOf("visionos", "tv_samsung", "android_vr")
        val lead = active.client.takeIf { it in KNOWN_CLIENTS && it != "mweb" }
        val ordered = (listOfNotNull(lead) + direct).distinct()
        return if (active.fallbackOrder.firstOrNull() == "sabr") listOf("mweb") + ordered
               else ordered + "mweb"
    }

    /** SABR timeout bounds for config values (ms). Outside this
     *  range a value is ignored, not fatal. */
    const val SABR_TIMEOUT_MIN_MS = 1_000L
    const val SABR_TIMEOUT_MAX_MS = 120_000L

    /**
     * BAKED-IN fallback order — the order playbackSourceFor() in
     * MainActivity actually attempts sources for Auto: best
     * progressive direct URL first, then the DASH manifest URL, then
     * a merged video+audio pair, then the first video URL, and SABR
     * only when every direct branch yields null. In the config's
     * three-kind vocabulary that is ["progressive", "dash", "sabr"]:
     * "progressive" covers Single + Merged + first-video (all direct
     * progressive URLs; the config vocabulary has no "merged" entry).
     * NOTE (v1.15.0): the first signed v1 config said ["sabr",
     * "dash", "progressive"] — SABR first — which is NOT this
     * baked-in order; applying it would have flipped the primary
     * playback path (a behaviour change on top of an un-phone-tested
     * SABR core). It was caught before release and the config was
     * re-signed with ["progressive", "dash", "sabr"], matching this
     * order exactly. fallbackOrder is still parsed, validated and
     * logged but NOT applied to playback selection in v1.15.0 —
     * wiring the apply is a follow-up; a future config that wants
     * SABR primary is a behaviour change needing its own phone test.
     * See litetube-phase2-sabr-playback-2026-12-08.md.
     */
    val DEFAULT_FALLBACK_ORDER = listOf("progressive", "dash", "sabr")

    /** Baked-in defaults: what the app runs on with no config at all.
     *  version 0 = "no signed config". client "mweb" is the value
     *  YoutubeRepository init has always set. */
    val DEFAULTS = ActiveRemoteConfig(
        version = 0,
        client = "mweb",
        fallbackOrder = DEFAULT_FALLBACK_ORDER,
        endpoints = emptyMap(),
        sabrConnectTimeoutMs = null,
        sabrReadTimeoutMs = null,
        configLiveTest = false
    )

    /** Ed25519 public key, raw 32 bytes, hex
     *  55f520234bc1fb465307c03dacc72e895e54db20cda210c4c8fe25b444f83b46
     *  (base64 VfUgI0vB+0ZTB8A9rMcuiV5U2yDNohDEyP4ltET4O0Y=).
     *  PUBLIC key only — the private key is never in the app. */
    private val PUBLIC_KEY_RAW = byteArrayOf(
        0x55, 0xf5.toByte(), 0x20, 0x23, 0x4b, 0xc1.toByte(), 0xfb.toByte(), 0x46,
        0x53, 0x07, 0xc0.toByte(), 0x3d, 0xac.toByte(), 0xc7.toByte(), 0x2e, 0x89.toByte(),
        0x5e, 0x54, 0xdb.toByte(), 0x20, 0xcd.toByte(), 0xa2.toByte(), 0x10, 0xc4.toByte(),
        0xc8.toByte(), 0xfe.toByte(), 0x25, 0xb4.toByte(), 0x44, 0xf8.toByte(), 0x3b, 0x46
    )

    /** Ed25519 X.509 (SubjectPublicKeyInfo) prefix, 12 bytes. */
    private val PUBLIC_KEY_X509_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65,
        0x70, 0x03, 0x21, 0x00
    )

    enum class Source { REMOTE, CACHED, DEFAULT }

    @Volatile
    var active: ActiveRemoteConfig = DEFAULTS
        private set

    @Volatile
    var activeSource: Source = Source.DEFAULT
        private set

    private val lock = Any()
    private var started = false

    /** The client value actually handed to NewPipe, or null when
     *  YoutubeRepository init has not run yet. A remote config that
     *  arrives before then is picked up by init; one that arrives
     *  after is applied directly here (see applyVerified). */
    @Volatile
    private var appliedClient: String? = null

    /** Effective player client for the next resolve. */
    fun activeClient(): String = active.client

    /** SABR connect timeout (ms) for a fresh SabrClient: the config
     *  value, or null meaning "use SabrClient's baked-in default".
     *  Read at SabrClient construction (per playback session). */
    fun sabrConnectTimeoutMs(): Long? = active.sabrConnectTimeoutMs

    /** SABR read timeout (ms). See [sabrConnectTimeoutMs]. */
    fun sabrReadTimeoutMs(): Long? = active.sabrReadTimeoutMs

    /**
     * Diagnostics marker for the overlay / error detail line:
     * ` · cfg=v<version>` when the active config's configLiveTest
     * flag is on, else "". v1 signs configLiveTest=true, so the
     * marker shows once any signed config is active. The marker is
     * the on-screen proof the config channel is live; it is NOT
     * shown for baked-in defaults (configLiveTest=false there).
     */
    fun diagnosticsSuffix(): String =
        if (active.configLiveTest) " · cfg=v${active.version}" else ""

    /**
     * Idempotent launch hook. Call BEFORE the first YoutubeRepository
     * is created (MainActivity.onCreate, PlaybackService.onCreate):
     * loads the last verified cached config SYNCHRONOUSLY (small
     * file — it decides the player client for the first resolve),
     * then fetches the signed remote config on a background thread.
     * Never blocks playback and never shows the user an error.
     */
    fun start(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val appContext = context.applicationContext
        loadCached(appContext)
        thread(name = "RemoteConfig-fetch", isDaemon = true) {
            fetchRemote(appContext)
        }
    }

    /** Called by YoutubeRepository init right after it hands the
     *  client to NewPipe, so a later remote change knows NewPipe is
     *  initialised and can be re-set directly. */
    fun markClientApplied(client: String) {
        appliedClient = client
    }

    private fun logActive() {
        Log.i(
            TAG,
            "RemoteConfig active v${active.version} source=${activeSource.name.lowercase()} " +
                "client=${active.client} fallbackOrder=${active.fallbackOrder} " +
                "configLiveTest=${active.configLiveTest}"
        )
    }

    private fun reject(reason: String) {
        Log.w(
            TAG,
            "RemoteConfig rejected: $reason " +
                "(keeping v${active.version} source=${activeSource.name.lowercase()})"
        )
    }

    private fun cacheFile(context: Context): File =
        File(context.filesDir, CACHE_FILE_NAME)

    /** Synchronous cached-config load. A cached envelope is verified
     *  again on every load — a tampered cache file is rejected (and
     *  deleted) exactly like a tampered remote one. */
    private fun loadCached(context: Context) {
        val file = cacheFile(context)
        if (!file.exists()) {
            Log.i(TAG, "RemoteConfig: no cached config, using baked-in defaults")
            logActive()
            return
        }
        if (file.length() > MAX_ENVELOPE_BYTES) {
            reject("cached envelope too large (${file.length()} bytes)")
            return
        }
        try {
            val bytes = file.readBytes()
            if (bytes.size > MAX_ENVELOPE_BYTES) {
                reject("cached envelope too large (${bytes.size} bytes)")
                return
            }
            val text = bytes.toString(Charsets.UTF_8)
            val parsed = verifyEnvelope(text)
            if (parsed == null) {
                // verifyEnvelope already logged the reason. A cached
                // envelope that no longer verifies (tampered or
                // signed with a rotated key) is deleted so it cannot
                // fail again on every launch; the next remote fetch
                // replaces it.
                file.delete()
                return
            }
            applyVerified(parsed, Source.CACHED)
        } catch (e: Exception) {
            reject("cached config unreadable: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Background remote fetch. Small timeouts (~8 s); cache-buster
     *  query param + "Cache-Control: no-cache" (there is no no-store
     *  rule for this file on the server). Any failure keeps the
     *  current config silently — offline is normal, not an error. */
    private fun fetchRemote(context: Context) {
        try {
            val url = URL("$CONFIG_URL?t=${System.currentTimeMillis()}")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.connect()
                if (connection.responseCode != HttpsURLConnection.HTTP_OK) {
                    Log.w(
                        TAG,
                        "RemoteConfig fetch failed: HTTP ${connection.responseCode} " +
                            "(keeping v${active.version} source=${activeSource.name.lowercase()})"
                    )
                    return
                }
                // Capped read: never buffer more than the cap + 1
                // byte, so a pathological body cannot OOM the app
                // before the size check below.
                val bytes = connection.inputStream.use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8_192)
                    var total = 0
                    while (total <= MAX_ENVELOPE_BYTES) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        total += read
                    }
                    out.toByteArray()
                }
                if (bytes.size > MAX_ENVELOPE_BYTES) {
                    reject("remote envelope too large (${bytes.size} bytes)")
                    return
                }
                val text = bytes.toString(Charsets.UTF_8)
                val parsed = verifyEnvelope(text)
                if (parsed == null) return // already logged
                applyVerified(parsed, Source.REMOTE)
                writeCache(context, text)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.w(
                TAG,
                "RemoteConfig fetch failed: ${e.javaClass.simpleName}: ${e.message} " +
                    "(keeping v${active.version} source=${activeSource.name.lowercase()})"
            )
        }
    }

    /** Atomic cache write: temp file + rename, only ever called
     *  with an already-verified envelope. */
    private fun writeCache(context: Context, envelopeText: String) {
        try {
            val file = cacheFile(context)
            val temp = File(context.filesDir, "$CACHE_FILE_NAME.tmp")
            temp.writeText(envelopeText, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                temp.delete()
                Log.w(TAG, "RemoteConfig: cache write failed (rename)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "RemoteConfig: cache write failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Verifies an envelope end to end: parse + structural checks
     * (RemoteConfigJson) + Ed25519 signature over the canonical
     * config bytes. Returns the parsed config on success, null on
     * any failure (with the distinct reason logged). Fail closed
     * on both paths: platform Ed25519 (API 28+) or the built-in
     * Ed25519Verifier (API 24–27, Phase 2).
     * The signature VALUE is never logged.
     */
    fun verifyEnvelope(envelopeText: String): RemoteConfigJson.ParsedConfig? {
        val (canonical, parsed, signatureBase64) = try {
            RemoteConfigJson.parseEnvelope(RemoteConfigJson.parse(envelopeText))
        } catch (e: JsonParseException) {
            reject("parse error: ${e.message}")
            return null
        } catch (e: Exception) {
            reject("parse error: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        val signatureBytes = try {
            Base64.decode(signatureBase64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            reject("signature is not valid base64")
            return null
        }
        val canonicalBytes = canonical.toByteArray(Charsets.UTF_8)
        val ok = try {
            val publicKeyBytes = PUBLIC_KEY_X509_PREFIX + PUBLIC_KEY_RAW
            val publicKey = KeyFactory.getInstance("Ed25519")
                .generatePublic(X509EncodedKeySpec(publicKeyBytes))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(publicKey)
            verifier.update(canonicalBytes)
            verifier.verify(signatureBytes)
        } catch (e: Exception) {
            // (Phase 2) API < 28 has no platform Ed25519
            // (NoSuchAlgorithmException): fall back to the
            // pure-Kotlin verifier instead of rejecting every
            // config on old TV boxes. A bad signature length or
            // malformed key fails closed there too — verify()
            // returns false, never throws.
            Log.i(
                TAG,
                "RemoteConfig: platform Ed25519 unavailable " +
                    "(${e.javaClass.simpleName}), using built-in verifier"
            )
            Ed25519Verifier.verify(PUBLIC_KEY_RAW, canonicalBytes, signatureBytes)
        }
        if (!ok) {
            reject("signature mismatch")
            return null
        }
        return parsed
    }

    /** Applies a verified config. Monotonic versions only: a version
     *  LOWER than the active one is rejected (rollback protection);
     *  equal re-applies idempotently. Unknown client values keep the
     *  current client. A changed client is pushed to NewPipe when
     *  NewPipe is already initialised (appliedClient != null);
     *  otherwise YoutubeRepository init picks it up from
     *  activeClient(). */
    private fun applyVerified(parsed: RemoteConfigJson.ParsedConfig, source: Source) {
        synchronized(lock) {
            if (parsed.version < active.version) {
                reject(
                    "stale version ${parsed.version} < active v${active.version}"
                )
                return
            }
            val client = if (parsed.client != null && parsed.client in KNOWN_CLIENTS) {
                parsed.client
            } else {
                if (parsed.client != null) {
                    Log.w(
                        TAG,
                        "RemoteConfig: unknown client '${parsed.client}', keeping '${active.client}'"
                    )
                }
                active.client
            }
            // The config's fallbackOrder is recorded (and logged) but
            // NOT applied to playback selection in v1.15.0 — see
            // DEFAULT_FALLBACK_ORDER. The corrected signed v1 matches
            // the baked-in order, so nothing is lost; wiring the
            // apply is a follow-up.
            // (v1.15.18) fallbackOrder now APPLIED: it drives ladderClients().
            val fallbackOrder = parsed.fallbackOrder.ifEmpty { DEFAULT_FALLBACK_ORDER }
            Log.i(TAG, "RemoteConfig: fallbackOrder=$fallbackOrder applied")
            active = ActiveRemoteConfig(
                version = parsed.version,
                client = client,
                fallbackOrder = fallbackOrder,
                endpoints = parsed.endpoints,
                sabrConnectTimeoutMs = parsed.sabrConnectTimeoutMs,
                sabrReadTimeoutMs = parsed.sabrReadTimeoutMs,
                configLiveTest = parsed.configLiveTest
            )
            activeSource = source
            val previousApplied = appliedClient
            if (previousApplied != null && previousApplied != client) {
                try {
                    org.schabi.newpipe.extractor.NewPipe.setYoutubePlayerClient(client)
                    appliedClient = client
                    Log.i(TAG, "RemoteConfig: player client changed to '$client' for later resolves")
                } catch (e: Exception) {
                    Log.w(
                        TAG,
                        "RemoteConfig: could not apply client '$client': " +
                            "${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
            logActive()
        }
    }
}
