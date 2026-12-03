package io.github.valerioisufi.pageboard.store.room.db

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * The value of the JSON [stored] by this store, also when the driver damaged it before the texts
 * were bound well formed (see [WellFormedTextDriver]): half a surrogate pair alone and the quote
 * closing its string were stored as one letter, whose second half is [SWALLOWED_QUOTE]. Those
 * letters are put back as U+FFFD and the quote, the fewest first, until the JSON reads. Otherwise
 * it fails with the error of [stored] itself. Nothing is written.
 */
internal fun <T : Any> Json.decodeStored(deserializer: DeserializationStrategy<T>, stored: String): T = try {
    decodeFromString(deserializer, stored)
} catch (failure: SerializationException) {
    repaired(stored).firstNotNullOfOrNull { text ->
        try {
            decodeFromString(deserializer, text)
        } catch (_: IllegalArgumentException) {
            // A SerializationException, or a value refused by its class
            null
        }
    } ?: throw failure
}

/** The readings of [stored] with some of its letters put back, the ones with the fewest first. */
private fun repaired(stored: String): Sequence<String> {
    val letters = (0 until stored.length - 1).filter { stored[it].isHighSurrogate() && stored[it + 1] == SWALLOWED_QUOTE }
    if (letters.isEmpty() || letters.size > MAX_LETTERS) return emptySequence()
    return (1 until (1 shl letters.size)).sortedBy { it.countOneBits() }.asSequence().map { chosen ->
        val chars = stored.toCharArray()
        letters.forEachIndexed { bit, index ->
            if (chosen and (1 shl bit) != 0) {
                chars[index] = '�'
                chars[index + 1] = '"'
            }
        }
        chars.concatToString()
    }
}

/** The second half of a pair the driver made of a quote. */
private const val SWALLOWED_QUOTE = '\uDC22'

/** The letters tried at most (2^n readings): a row with more is left as it is. */
private const val MAX_LETTERS = 10
