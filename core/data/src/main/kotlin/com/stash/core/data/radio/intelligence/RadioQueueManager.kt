package com.stash.core.data.radio.intelligence

/**
 * The dynamic queue's planner: given the songs a station may still move, and what the listener has
 * taught it so far, the new order they should play in — and how many more to fetch. Pure: no player,
 * no database, no clock. The player layer (PlayerRepositoryImpl) is the only caller; the tests here
 * are the queue's invariants, the apply-side tests are PlayerRepositorySmartRadioTest's.
 *
 * What it never does, by construction:
 * - It is only ever HANDED the movable songs: the song playing, the song right after it (the one
 *   crossfade has primed its spare on and prefetch has resolved) and every "Play next" the user
 *   queued never reach this class, so no plan can move them.
 * - It never adds or drops a song: the plan is a permutation of exactly what it was given, plus a
 *   refill count. The queue's three representations (the player's timeline, the logical queue, the
 *   persisted queue) all keep their sizes; only the order of the future changes.
 */
object RadioQueueManager {

    /** One song the planner may move: its queue identity, what the listener taught it, and where it stands. */
    data class MovableSong(
        val id: Long,
        val copy: Int,
        val artistKey: String,
        val songKey: String,
        /** The learned profile's score for this song, weights already applied (see RadioRecommendationEngine). */
        val score: Double,
        /** True when the listener already knows the song or its artist (plays, likes, repeats). */
        val known: Boolean,
        /** How many songs ahead of it already hold this artist (for spacing). */
        val repeatsInQueue: Int = 0,
    )

    /** A plan: the movable songs in their new play order, and how many new candidates to fetch. */
    data class Plan(
        val newOrder: List<MovableSong>,
        /** How many new songs the station should fetch to fill the mode's queue size (0 for unlimited). */
        val refill: Int,
        /** True when the order it proposes is the order the songs are already in: the queue is left alone. */
        val isNoOp: Boolean = false,
    )

    /**
     * Plans the future region.
     *
     * [movable] is the region in its CURRENT play order. [targetFutureSize] is how many songs the
     * mode wants queued after the playing one (the region plus everything protected and pinned —
     * the caller passes the whole future's size, so the refill keeps the user's own "Play next"
     * songs counted, not replaced).
     *
     * The arrangement:
     * 1. Discovery steering: the known share is pushed toward [knownTarget] by nudging scores
     *    (mild, per song: a nudge, never a filter — a "known only" queue can still play a new song
     *    when nothing else is left, and "discovery only" can still play a favourite).
     * 2. Artist spacing: an artist never takes the slot right after its own previous pick while
     *    another artist's song is waiting (the design's promise), and [ARTIST_SPACING_PENALTY]
     *    holds its other copies back while they sit within [ARTIST_WINDOW] slots of it.
     * 3. Highest adjusted score first; ties keep the current relative order (so a plan of equal
     *    scores is a no-op, and the queue does not churn on every song).
     */
    fun plan(
        movable: List<MovableSong>,
        knownTarget: Double,
        targetFutureSize: Int,
        currentFutureSize: Int,
        queueSizeMode: RadioQueueSizeMode = RadioQueueSizeMode.UNLIMITED,
    ): Plan {
        val refill = refillFor(queueSizeMode, targetFutureSize, currentFutureSize)
        if (movable.size < 2) return Plan(movable, refill, isNoOp = true)

        // 1. Discovery steering. Off-target counts, as a share, become a per-song nudge.
        val knownCount = movable.count { it.known }
        val desiredKnown = (knownTarget * movable.size).let { Math.round(it).toInt() }
        val offTarget = when {
            knownCount < desiredKnown -> (desiredKnown - knownCount).toDouble() / movable.size
            knownCount > desiredKnown -> -(knownCount - desiredKnown).toDouble() / movable.size
            else -> 0.0
        }

        // 2 + 3. Greedy placement: scores plus the steering nudge, with artist spacing.
        val remaining = movable.mapIndexed { i, s ->
            Entry(index = i, song = s, adjusted = s.score + if (s.known) offTarget else -offTarget)
        }.toMutableList()
        val placed = ArrayList<Entry>(remaining.size)
        val lastArtistAt = HashMap<String, Int>()
        while (remaining.isNotEmpty()) {
            // The hard promise (design section 5): an artist never takes the slot right after its
            // own previous pick while another artist's song is still waiting. The soft penalty
            // below still spreads an artist wider than one slot when the scores allow it.
            val artistsLeft = remaining.map { it.song.artistKey }.toSet()
            fun followsItsOwnPrevious(i: Int): Boolean =
                artistsLeft.size > 1 && lastArtistAt[remaining[i].song.artistKey] == placed.size
            var pick = -1
            for (i in remaining.indices) {
                if (followsItsOwnPrevious(i)) continue
                if (pick == -1 || remaining[i].adjusted > remaining[pick].adjusted) pick = i
            }
            if (pick == -1) pick = 0
            val entry = remaining.removeAt(pick)
            placed.add(entry)
            lastArtistAt[entry.song.artistKey] = placed.size
            // Same artist inside the window: hold its other copies back one round.
            for (i in remaining.indices) {
                val s = remaining[i].song
                val last = lastArtistAt[s.artistKey] ?: continue
                if (placed.size - last < RadioLearningWeights.ARTIST_WINDOW) {
                    remaining[i] = remaining[i].copy(adjusted = remaining[i].adjusted - RadioLearningWeights.ARTIST_SPACING_PENALTY)
                }
            }
        }
        // The plan is a no-op exactly when every song stays where it already was.
        val noOp = placed.withIndex().all { (position, entry) -> entry.index == position }
        return Plan(placed.map { it.song }, refill, noOp)
    }

    /**
     * How many songs to fetch so the future reaches the mode's size. Unlimited grows from the
     * player's own drain-then-grow watcher, exactly as stations always have, so it asks for none
     * here; a limited mode asks for exactly what it is short.
     */
    fun refillFor(mode: RadioQueueSizeMode, targetFutureSize: Int, currentFutureSize: Int): Int = when (mode) {
        RadioQueueSizeMode.UNLIMITED -> 0
        else -> (targetFutureSize - currentFutureSize).coerceAtLeast(0)
    }

    private data class Entry(val index: Int, val song: MovableSong, val adjusted: Double)

    /**
     * Turns a plan into the moves that realize it, in the caller's own index space. `from`/`to` are
     * indices into the list the caller applies them to, one at a time, exactly like Media3's
     * moveMediaItem: each move happens in the list the previous one left. Kept here (pure) so the
     * apply-side and its tests agree on the arithmetic.
     *
     * Cycle decomposition: every permutation is a set of cycles, and a cycle of length k needs k-1
     * moves, so a plan never moves a song that is already where it belongs.
     */
    fun movesFor(oldOrder: List<MovableSong>, newOrder: List<MovableSong>): List<Move> {
        require(oldOrder.size == newOrder.size) { "movesFor: ${oldOrder.size} songs into ${newOrder.size} slots" }
        val current = oldOrder.toMutableList()
        val moves = ArrayList<Move>()
        // Where each (id, copy) sits right now.
        fun at(song: MovableSong): Int =
            current.indexOfFirst { it.id == song.id && it.copy == song.copy }.also { check(it >= 0) { "movesFor: ${song.id} is not in the list" } }
        for (to in newOrder.indices) {
            val wanted = newOrder[to]
            val from = at(wanted)
            if (from == to) continue
            current.add(to, current.removeAt(from))
            moves.add(Move(from, to))
        }
        return moves
    }

    /** One `moveMediaItem`: the song at [from] goes to [to], in the list as it stands after the last [Move]. */
    data class Move(val from: Int, val to: Int)

    /**
     * The walk (timeline indices in play order) after the movable part of it was re-ordered, for a
     * shuffled queue: the same indices, with the ones the plan moves sent to their new play-order
     * places. The timeline itself is NOT touched by this — the walk alone says what plays next —
     * and the result is still a permutation of `0 until walk.size`, which the service's
     * COMMAND_SET_SHUFFLE_ORDER demands.
     *
     * [movableSlots] are the walk positions that may change (play-order indices of the movable
     * songs), [newOrder] the planned order of the songs currently at those slots (by id/copy).
     */
    fun permutedWalk(
        walk: List<Int>,
        movableSlots: List<Int>,
        slotSong: (Int) -> MovableSong,
        newOrder: List<MovableSong>,
    ): List<Int> {
        require(movableSlots.size == newOrder.size) { "permutedWalk: ${movableSlots.size} slots for ${newOrder.size} songs" }
        if (movableSlots.size < 2) return walk
        val sorted = movableSlots.sorted()
        // The timeline index each movable song sits at right now (read through the caller's own
        // walk, so a sparse timeline or a window never needs a second opinion).
        val timelineOf = HashMap<Pair<Long, Int>, Int>()
        for (slot in sorted) {
            val song = slotSong(slot)
            timelineOf[song.id to song.copy] = walk[slot]
        }
        val out = walk.toMutableList()
        newOrder.forEachIndexed { ordinal, planned ->
            out[sorted[ordinal]] = timelineOf.getValue(planned.id to planned.copy)
        }
        return out
    }
}
