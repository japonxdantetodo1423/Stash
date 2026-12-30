package com.stash.core.data.radio.intelligence

import com.stash.core.data.radio.RadioStation
import com.stash.core.model.Track

/**
 * The station's candidate pool: the batches its engine found, held back until the queue wants
 * them, so the queue can be filled to its mode's size in one grow instead of one batch at a time
 * (the design's "the station loads more when it needs to", on top of the engine's own paging —
 * for YouTube Music stations that is the continuation token's next page).
 *
 * Single-threaded by contract: the player's grow is mutex-guarded, and only it pulls here.
 */
class RadioContinuationLoader(
    private val station: RadioStation,
    private val poolTarget: Int = POOL_TARGET,
) {
    private val pool = ArrayDeque<Track>()
    private var exhausted = false

    /** True when the engine itself said the station is over (an empty batch, once). */
    val isExhausted: Boolean get() = exhausted

    /** How many candidates are already found and waiting. */
    val pooled: Int get() = pool.size

    /**
     * Makes sure at least [want] candidates are pooled (or the station has none left), then takes
     * up to [take]. Never throws for a station that fails to answer: an empty take says "nothing
     * more now", and the next grow tries again while the pool still has songs.
     */
    suspend fun take(want: Int): List<Track> {
        var failures = 0
        while (!exhausted && pool.size < want && failures < MAX_FAILED_BATCHES) {
            val batch = try {
                station.nextBatch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                if (pool.isEmpty()) break else continue
            }
            if (batch.isEmpty()) {
                exhausted = true
                break
            }
            batch.forEach { pool.addLast(it) }
        }
        val out = ArrayList<Track>(minOf(want, pool.size))
        repeat(minOf(want, pool.size)) { out.add(pool.removeFirst()) }
        return out
    }

    companion object {
        /** The pool grows to this many ahead before a grow stops asking the engine for more. */
        const val POOL_TARGET = 50

        /** A station that keeps failing to answer gives up for this grow after this many tries. */
        const val MAX_FAILED_BATCHES = 2
    }
}
