package com.mishora.recorder.command

/**
 * Tracks recently-seen FCM command ids so a redelivered push (FCM offers
 * at-least-once delivery) doesn't get executed twice.
 *
 * Bounded memory: once [maxSeen] distinct ids have been recorded, the oldest
 * id is evicted to make room for the next one (FIFO), so this never grows
 * without bound even if the service runs for a long time.
 */
class CommandDeduplicator(private val maxSeen: Int = 50) {

    private val seen = LinkedHashSet<String>()

    /** Peeks whether [commandId] has already been seen, without itself marking it seen. */
    @Synchronized
    fun alreadySeen(commandId: String): Boolean = seen.contains(commandId)

    /**
     * Returns false the first time [commandId] is seen, true on any repeat
     * (until it has been evicted, at which point it is treated as new again).
     */
    @Synchronized
    fun isDuplicate(commandId: String): Boolean {
        if (seen.contains(commandId)) {
            return true
        }
        if (seen.size >= maxSeen) {
            val oldest = seen.iterator().next()
            seen.remove(oldest)
        }
        seen.add(commandId)
        return false
    }
}
