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
        for (user in 1..200) {
            assertTrue(RolloutBucketer.isInBucket("s", "user-$user", 150.0))
        }
        assertFalse(RolloutBucketer.isInBucket("s", null, 150.0))
    }

    @Test
    fun percentageBelow0IncludesNobody() {
        for (user in 1..200) {
            assertFalse(RolloutBucketer.isInBucket("s", "user-$user", -50.0))
        }
    }
}
