package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * The `identifier_hash` marker of a rules file: the file lists the identifiers of its `context` and
 * `segment` rules as hashes, made the way [algorithm] says with [salt].
 *
 * A value the SDK can't use is kept as `null`, so the marker still says the identifiers aren't raw.
 * The salt is public. It is part of the rules file.
 */
@JsonDeserialize(using = IdentifierHashDeserializer::class)
public data class IdentifierHash(
    val algorithm: String? = null,
    val salt: String? = null
)

/** Reads any value as a marker, so a marker the SDK can't read doesn't spoil the flags beside it. */
internal class IdentifierHashDeserializer : StdDeserializer<IdentifierHash>(IdentifierHash::class.java) {
    override fun deserialize(p: JsonParser, ctx: DeserializationContext): IdentifierHash {
        val node: JsonNode = p.codec.readTree(p)
        if (!node.isObject) {
            return IdentifierHash()
        }

        return IdentifierHash(
            algorithm = node.get("algorithm")?.takeIf { it.isTextual }?.asText(),
            salt = node.get("salt")?.takeIf { it.isTextual }?.asText()
        )
    }
}

/**
 * How a rules file lists the identifiers of its `context` and `segment` rules.
 *
 * Rollout bucketing isn't affected: it always uses the identifier as the caller set it.
 */
internal sealed interface IdentifierMatching {
    /** The form the file lists [identifier] in, or null when that can't be worked out. */
    fun listedForm(identifier: String): String?

    /** No marker: identifiers are listed as they are. */
    data object Raw : IdentifierMatching {
        override fun listedForm(identifier: String): String = identifier
    }

    /** Listed as the lowercase hex of the SHA-256 of `salt:identifier`, in UTF-8. */
    data class Sha256(private val salt: String) : IdentifierMatching {
        /**
         * The identifier and the salt are hashed exactly as they are: nothing is trimmed, lowercased or
         * normalized, and the salt is never decoded.
         */
        override fun listedForm(identifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(utf8("$salt:$identifier"))
            val hex = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                hex.append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
            }
            return hex.toString()
        }
    }

    /**
     * A marker with an algorithm this release doesn't know, or with no usable salt. No `context` or
     * `segment` rule can match, negated or not.
     */
    data object Unmatchable : IdentifierMatching {
        override fun listedForm(identifier: String): String? = null
    }

    companion object {
        private const val HEX_DIGITS = "0123456789abcdef"

        /** What U+FFFD is in UTF-8. */
        private val REPLACEMENT = byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte())

        fun of(marker: IdentifierHash?): IdentifierMatching {
            if (marker == null) {
                return Raw
            }

            val salt = marker.salt
            return if (marker.algorithm == "sha256" && !salt.isNullOrEmpty()) Sha256(salt) else Unmatchable
        }

        /**
         * The UTF-8 bytes of [text]. A lone surrogate becomes U+FFFD, as it does in the JavaScript and
         * Dart SDKs: `String.toByteArray()` would write a question mark.
         */
        internal fun utf8(text: String): ByteArray {
            val encoder = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .replaceWith(REPLACEMENT)
            val bytes = encoder.encode(CharBuffer.wrap(text))
            return ByteArray(bytes.remaining()).also { bytes.get(it) }
        }
    }
}

/**
 * The flags of a rules file with how that file lists identifiers. They are replaced together, so a salt
 * is never used with the flags of another file.
 *
 * @property askedAt when the API was asked for them, in Unix milliseconds. Null for a cache entry that doesn't say, which
 *     the SDK didn't write.
 */
internal data class LoadedRules(val flags: List<Flag>, val identifiers: IdentifierMatching, val askedAt: Long?)
