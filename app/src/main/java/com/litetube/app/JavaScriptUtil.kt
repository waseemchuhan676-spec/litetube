package com.litetube.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * PoToken helpers, adapted from LibreTube's JavaScriptUtil.kt
 * (GPL-3.0-or-later, https://github.com/libre-tube/LibreTube).
 * Adaptations for LiteTube: kotlinx-serialization replaced with
 * org.json (built into Android) and okio ByteString replaced with
 * android.util.Base64, so no new dependencies are needed.
 */

/**
 * Parses the raw challenge data obtained from the Create endpoint and returns an object that can be
 * embedded in a JavaScript snippet.
 */
fun parseChallengeData(rawChallengeData: String): String {
    val scrambled = JSONArray(rawChallengeData)

    val challengeData = if (scrambled.length() > 1 && scrambled.get(1) is String) {
        val descrambled = descramble(scrambled.getString(1))
        JSONArray(descrambled)
    } else {
        scrambled.getJSONArray(0)
    }

    val messageId = challengeData.getString(0)
    val interpreterHash = challengeData.getString(3)
    val program = challengeData.getString(4)
    val globalName = challengeData.getString(5)
    val clientExperimentsStateBlob = challengeData.getString(7)

    val privateDoNotAccessOrElseSafeScriptWrappedValue =
        findFirstString(challengeData.optJSONArray(1))
    val privateDoNotAccessOrElseTrustedResourceUrlWrappedValue =
        findFirstString(challengeData.optJSONArray(2))

    val interpreterJavascript = JSONObject().apply {
        put(
            "privateDoNotAccessOrElseSafeScriptWrappedValue",
            privateDoNotAccessOrElseSafeScriptWrappedValue ?: JSONObject.NULL
        )
        put(
            "privateDoNotAccessOrElseTrustedResourceUrlWrappedValue",
            privateDoNotAccessOrElseTrustedResourceUrlWrappedValue ?: JSONObject.NULL
        )
    }

    return JSONObject().apply {
        put("messageId", messageId)
        put("interpreterJavascript", interpreterJavascript)
        put("interpreterHash", interpreterHash)
        put("program", program)
        put("globalName", globalName)
        put("clientExperimentsStateBlob", clientExperimentsStateBlob)
    }.toString()
}

private fun findFirstString(array: JSONArray?): String? {
    if (array == null) return null
    for (i in 0 until array.length()) {
        val value = array.opt(i)
        if (value is String) return value
    }
    return null
}

/**
 * Parses the raw integrity token data obtained from the GenerateIT endpoint to a JavaScript
 * `Uint8Array` that can be embedded directly in JavaScript code, and a [Long] representing the
 * duration of this token in seconds.
 */
fun parseIntegrityTokenData(rawIntegrityTokenData: String): Pair<String, Long> {
    val integrityTokenData = JSONArray(rawIntegrityTokenData)
    return base64ToU8(integrityTokenData.getString(0)) to integrityTokenData.getLong(1)
}

/**
 * Converts a string (usually the identifier used as input to `obtainPoToken`) to a JavaScript
 * `Uint8Array` that can be embedded directly in JavaScript code.
 */
fun stringToU8(identifier: String): String {
    return newUint8Array(identifier.toByteArray())
}

/**
 * Takes a poToken encoded as a sequence of bytes represented as integers separated by commas
 * (e.g. "97,98,99" would be "abc"), which is the output of `Uint8Array::toString()` in JavaScript,
 * and converts it to the specific base64 representation for poTokens.
 */
fun u8ToBase64(poToken: String): String {
    val bytes = poToken.split(",")
        .map { it.toUByte().toByte() }
        .toByteArray()
    // URL-safe base64 with padding, matching okio's base64() + the
    // "+" -> "-" and "/" -> "_" replacements LibreTube applied.
    return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
}

/**
 * Takes the scrambled challenge, decodes it from base64, adds 97 to each byte.
 */
private fun descramble(scrambledChallenge: String): String {
    return base64ToByteString(scrambledChallenge)
        .map { (it + 97).toByte() }
        .toByteArray()
        .decodeToString()
}

/**
 * Decodes a base64 string encoded in the specific base64 representation used by YouTube, and
 * returns a JavaScript `Uint8Array` that can be embedded directly in JavaScript code.
 */
private fun base64ToU8(base64: String): String {
    return newUint8Array(base64ToByteString(base64))
}

private fun newUint8Array(contents: ByteArray): String {
    return "new Uint8Array([" + contents.joinToString(separator = ",") { it.toUByte().toString() } + "])"
}

/**
 * Decodes a base64 string encoded in the specific base64 representation used by YouTube.
 */
private fun base64ToByteString(base64: String): ByteArray {
    val base64Mod = base64
        .replace('-', '+')
        .replace('_', '/')
        .replace('.', '=')

    return Base64.decode(base64Mod, Base64.DEFAULT)
}
