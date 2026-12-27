package org.skepsun.kototoro.reader.mangatranslate

/**
 * r88: the pace the key allows, kept here so a page waits its turn instead of being
 * refused. Nine slots a minute: the free tier's ten, less one, so a boundary repair or
 * a name extraction never lands on the limit itself.
 *
 * Pure arithmetic and no clock of its own: the caller passes the time, so the same
 * code runs in the app and in a test.
 */
internal class AiRateLimiter(private val intervalMs: Long) {
    /** When the next caller may start. Zero until the first call takes a slot. */
    private var nextSlotAt = 0L

    /**
     * Milliseconds [now]'s caller has to wait, and takes the slot after it. The first
     * call after a quiet spell waits nothing; calls that arrive together are spaced one
     * [intervalMs] apart.
     */
    @Synchronized
    fun reserve(now: Long): Long {
        val slot = if (nextSlotAt > now) nextSlotAt else now
        nextSlotAt = slot + intervalMs
        return slot - now
    }

    /**
     * Holds every caller back until [waitMs] after [now]: the endpoint asked for that
     * long, so nothing else may start before it, not even a call that had its slot.
     */
    @Synchronized
    fun holdUntil(now: Long, waitMs: Long) {
        val until = now + waitMs
        if (until > nextSlotAt) nextSlotAt = until
    }
}

/**
 * r88: one pace for the whole process. The reader's translator and the name screen's
 * are two instances against one key, so the rate has to be shared or each would spend
 * the same minute twice.
 */
internal val aiPace = AiRateLimiter(6_667L)
