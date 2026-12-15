package com.zenmanage.kotlin.rollout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RolloutBucketerTest {
    @Test
    fun crc32IsDeterministic() {
        val a = RolloutBucketer.crc32b("abc")
        val b = RolloutBucketer.crc32b("abc")
        assertEquals(a, b)
    }

    @Test
    fun nullIdentifierIsNeverInBucket() {
        assertFalse(RolloutBucketer.isInBucket("salt", null, 10.0))
    }

    @Test
    fun percentageAbove100IncludesEveryIdentifier() {
        (1..200).forEach { assertTrue(RolloutBucketer.isInBucket("s", "user-$it", 150.0)) }
        assertFalse(RolloutBucketer.isInBucket("s", null, 150.0))
    }

    @Test
    fun percentageBelow0IncludesNobody() {
        (1..200).forEach { assertFalse(RolloutBucketer.isInBucket("s", "user-$it", -50.0)) }
    }
}
