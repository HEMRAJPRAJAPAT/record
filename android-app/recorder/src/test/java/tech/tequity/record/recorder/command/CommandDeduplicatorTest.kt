package tech.tequity.record.recorder.command

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandDeduplicatorTest {

    @Test
    fun `isDuplicate is false the first time and true on repeat`() {
        val dedup = CommandDeduplicator()
        assertFalse(dedup.isDuplicate("cmd-1"))
        assertTrue(dedup.isDuplicate("cmd-1"))
    }

    @Test
    fun `isDuplicate evicts the oldest id once maxSeen distinct ids have been seen`() {
        val dedup = CommandDeduplicator(maxSeen = 3)
        dedup.isDuplicate("cmd-1")
        dedup.isDuplicate("cmd-2")
        dedup.isDuplicate("cmd-3")
        dedup.isDuplicate("cmd-4") // evicts cmd-1
        assertFalse(dedup.isDuplicate("cmd-1")) // treated as new again
    }
}
