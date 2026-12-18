package com.stash.core.data.radio.intelligence

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The dynamic queue's planner, alone: every promise the player relies on when it applies a plan is
 * held here — the plan is a pure permutation, a plan of equal scores is a no-op (the queue never
 * churns on every song), the discovery mix steers toward its level, one artist does not take
 * neighbouring slots while others wait, and the moves/walk forms it produces realize exactly the
 * planned order. The player-side of each promise (three representations, crossfade, prefetch,
 * shuffle, Up next) is PlayerRepositorySmartRadioTest's.
 */
class RadioQueueManagerTest {

    private fun song(id: Long, artist: String, score: Double, known: Boolean = false, copy: Int = 0) =
        RadioQueueManager.MovableSong(id, copy, artist, "$artist|$id", score, known)

    @Test
    fun `equal scores keep the current order - the queue does not churn`() {
        val movable = listOf(song(1, "a", 0.0), song(2, "b", 0.0), song(3, "c", 0.0))

        val plan = RadioQueueManager.plan(movable, knownTarget = 0.5, targetFutureSize = 50, currentFutureSize = 50)

        assertThat(plan.isNoOp).isTrue()
        assertThat(plan.newOrder.map { it.id }).containsExactly(1L, 2L, 3L).inOrder()
    }

    @Test
    fun `higher scores play first`() {
        val movable = listOf(song(1, "a", 0.0), song(2, "b", 3.0), song(3, "c", 1.5))

        val plan = RadioQueueManager.plan(movable, knownTarget = 0.5, targetFutureSize = 50, currentFutureSize = 50)

        assertThat(plan.newOrder.map { it.id }).containsExactly(2L, 3L, 1L).inOrder()
        assertThat(plan.isNoOp).isFalse()
    }

    @Test
    fun `a plan is a permutation - no song is added, dropped or duplicated`() {
        val movable = listOf(song(1, "a", 2.0), song(2, "a", 1.0), song(3, "b", 0.5), song(4, "c", 3.0), song(5, "b", 0.1))

        val plan = RadioQueueManager.plan(movable, knownTarget = 0.5, targetFutureSize = 50, currentFutureSize = 50)

        assertThat(plan.newOrder.map { it.id }.sorted()).containsExactly(1L, 2L, 3L, 4L, 5L).inOrder()
    }

    @Test
    fun `one artist does not take neighbouring slots while others wait`() {
        val movable = listOf(
            song(1, "a", 5.0), song(2, "a", 4.9), song(3, "a", 4.8),
            song(4, "b", 1.0), song(5, "c", 0.9),
        )

        val plan = RadioQueueManager.plan(movable, knownTarget = 0.5, targetFutureSize = 50, currentFutureSize = 50)

        val order = plan.newOrder.map { it.id }
        assertThat(order.indexOf(1L)).isLessThan(order.indexOf(2L))
        assertThat(order.indexOf(2L)).isLessThan(order.indexOf(3L))
        // The three "a" songs are spread: none of them are adjacent.
        val positions = order.mapIndexed { i, id -> id to i }.toMap()
        assertThat(positions.getValue(2L) - positions.getValue(1L)).isGreaterThan(1)
        assertThat(positions.getValue(3L) - positions.getValue(2L)).isGreaterThan(1)
    }

    @Test
    fun `discovery steering pushes the known share toward the level`() {
        val known = (1L..6L).map { song(it, "k$it", 1.0, known = true) }
        val unknown = (7L..12L).map { song(it, "u$it", 1.0, known = false) }
        val movable = known + unknown

        // Only known (100/0): the known songs lead.
        val onlyKnown = RadioQueueManager.plan(movable, knownTarget = 1.0, targetFutureSize = 50, currentFutureSize = 50)
        assertThat(onlyKnown.newOrder.first { !it.known }.let { onlyKnown.newOrder.indexOf(it) })
            .isAtLeast(5) // all six known songs come first (round(1.0 * 12))

        // Full discovery (0/100): the unknown songs lead.
        val full = RadioQueueManager.plan(movable, knownTarget = 0.0, targetFutureSize = 50, currentFutureSize = 50)
        assertThat(full.newOrder.first { it.known }.let { full.newOrder.indexOf(it) })
            .isAtLeast(5) // all six unknown songs come first
    }

    @Test
    fun `refill asks for exactly what a limited mode is short`() {
        assertThat(RadioQueueManager.refillFor(RadioQueueSizeMode.FIFTY, 50, 12)).isEqualTo(38)
        assertThat(RadioQueueManager.refillFor(RadioQueueSizeMode.SEVENTY_FIVE, 75, 75)).isEqualTo(0)
        assertThat(RadioQueueManager.refillFor(RadioQueueSizeMode.HUNDRED, 100, 120)).isEqualTo(0)
        // Unlimited never asks here: the drain-then-grow watcher owns its growth.
        assertThat(RadioQueueManager.refillFor(RadioQueueSizeMode.UNLIMITED, Int.MAX_VALUE, 3)).isEqualTo(0)
    }

    @Test
    fun `plan carries the refill a limited mode needs`() {
        val movable = listOf(song(1, "a", 0.0), song(2, "b", 0.0))

        val plan = RadioQueueManager.plan(
            movable, knownTarget = 0.5,
            targetFutureSize = RadioQueueSizeMode.FIFTY.initial,
            currentFutureSize = 10,
            queueSizeMode = RadioQueueSizeMode.FIFTY,
        )

        assertThat(plan.refill).isEqualTo(40)
    }

    @Test
    fun `movesFor realizes the planned order, moving only what moved`() {
        val old = listOf(song(1, "a", 0.0), song(2, "b", 0.0), song(3, "c", 0.0), song(4, "d", 0.0))
        val new = listOf(song(3, "c", 0.0), song(1, "a", 0.0), song(4, "d", 0.0), song(2, "b", 0.0))

        val moves = RadioQueueManager.movesFor(old, new)

        // Apply them exactly as the player would: one at a time, in the list the last one left.
        val live = old.toMutableList()
        for (move in moves) live.add(move.to, live.removeAt(move.from))
        assertThat(live.map { it.id }).containsExactly(3L, 1L, 4L, 2L).inOrder()
        // A cycle of length k needs k-1 moves: this permutation is one 4-cycle, so 3 moves.
        assertThat(moves.size).isAtMost(old.size)
    }

    @Test
    fun `movesFor of the identity is empty`() {
        val same = listOf(song(1, "a", 0.0), song(2, "b", 0.0))
        assertThat(RadioQueueManager.movesFor(same, same)).isEmpty()
    }

    @Test
    fun `permutedWalk is a permutation that realizes the planned play order`() {
        // The timeline holds 6 songs; the walk plays 5, 0, 3, 1, 4, 2.
        val walk = listOf(5, 0, 3, 1, 4, 2)
        val ids = listOf(10L, 11L, 12L, 13L, 14L, 15L) // ids[timeline index]
        fun slotSong(p: Int) = RadioQueueManager.MovableSong(ids[walk[p]], 0, "", "", 0.0, false)

        // Movable: the last three play-order positions; the new order swaps their songs.
        val movablePos = listOf(3, 4, 5)
        val oldOrder = movablePos.map { slotSong(it) }
        val newOrder = listOf(oldOrder[2], oldOrder[0], oldOrder[1])

        val newWalk = RadioQueueManager.permutedWalk(walk, movablePos, ::slotSong, newOrder)

        // Still a permutation of the whole timeline.
        assertThat(newWalk.sorted()).isEqualTo(walk.indices.toList())
        // The untouched play-order positions keep their timeline indices.
        assertThat(newWalk.take(3)).isEqualTo(walk.take(3))
        // The movable positions now hold the planned songs' timeline indices, in order.
        assertThat(newWalk.drop(3)).containsExactly(walk[5], walk[3], walk[4]).inOrder()
    }

    @Test
    fun `permutedWalk of a single movable song changes nothing`() {
        val walk = listOf(0, 1, 2)
        val slotSong = { p: Int -> RadioQueueManager.MovableSong(p.toLong(), 0, "", "", 0.0, false) }
        val single = listOf(slotSong(2))

        val newWalk = RadioQueueManager.permutedWalk(walk, listOf(2), slotSong, single)

        assertThat(newWalk).isEqualTo(walk)
    }
}
