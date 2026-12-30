package com.stash.core.media

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioSession
import com.stash.core.data.radio.RadioStation
import com.stash.core.data.radio.RadioStationGenerator
import com.stash.core.data.radio.intelligence.DynamicQueuePlan
import com.stash.core.data.radio.intelligence.QueuedSong
import com.stash.core.data.radio.intelligence.RadioObservation
import com.stash.core.data.radio.intelligence.RadioQueueManager
import com.stash.core.data.radio.intelligence.SmartRadioConfig
import com.stash.core.data.radio.intelligence.SongReason
import com.stash.core.data.radio.intelligence.StationOpening
import com.stash.core.data.radio.intelligence.StashRadioIntelligenceEngine
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.service.StashPlaybackService
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamSourceRegistry
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The dynamic queue's invariants, exactly as the design's demand states them: a station that learns
 * re-orders its own future — and must not break
 *
 *  1. the three representations of the queue (the player's timeline, the logical queue the sheet
 *     and prefetch read, the persisted queue a restart resumes from) staying in step,
 *  2. the crossfade (the primed next song stays the next song),
 *  3. the prefetch (the resolved next song stays the next song),
 *  4. the shuffle (the walk is re-sent as a permutation; the timeline is not touched),
 *  5. the Up next sheet (the published queue is the queue that will play),
 *  6. and a big queue's QueueWindow (its order, the timeline, the logical queue and the published
 *     state all still agree, slot for slot).
 *
 * A stateful fake player stands behind the MediaController mock (as PlayerRepositoryBigQueueTest's),
 * and a scriptable Smart Radio engine stands where Hilt puts the real one.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositorySmartRadioTest {

    private val playbackStateStore: PlaybackStateStore = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { trackDeletions } returns MutableSharedFlow()
    }
    private val streamingPreference: StreamingPreference = mockk(relaxed = true) { coEvery { current() } returns true }
    private val streamResolver: StreamSourceRegistry = mockk(relaxed = true)
    private val streamUrlCache: StreamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null }
    private val connectivity: ConnectivityMonitor = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val controller: MediaController = mockk(relaxed = true)
    private val radioGenerator: RadioStationGenerator = mockk()
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }

    private lateinit var repo: PlayerRepositoryImpl
    private val fake = FakePlayer()
    private val smart = FakeSmartEngine()

    /** Every queue the persisted save was asked for (the third representation). */
    private val savedQueues = mutableListOf<List<Long>>()

    private fun track(id: Long) = Track(id = id, title = "T$id", artist = "A$id", isStreamable = true)

    private fun library(n: Int) = (1L..n.toLong()).map(::track)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The player behind the controller: items, the playing slot, shuffle (with its walk) and repeat. */
    private inner class FakePlayer {
        val items = mutableListOf<MediaItem>()
        var cur = 0
        var shuffle = false
        var repeat = Player.REPEAT_MODE_OFF
        var order = mutableListOf<Int>()
        var replaceCalls = 0
        var moveCalls = 0
        val customCommands = mutableListOf<Pair<String, Bundle>>()

        fun ids() = items.map { it.mediaId.toLong() }
        fun playOrder() = (if (shuffle) order else items.indices.toList())
        fun playOrderIds() = playOrder().map { items[it].mediaId.toLong() }

        fun timeline(): Timeline = object : Timeline() {
            val n = items.size
            val seq get() = if (shuffle) order.toList() else (0 until n).toList()
            override fun getWindowCount() = n
            override fun getPeriodCount() = n
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
                window.set(windowIndex, null, null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, false, false, null, 0L, C.TIME_UNSET, windowIndex, windowIndex, 0L)
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
                period.set(periodIndex, periodIndex, periodIndex, C.TIME_UNSET, 0L)
            override fun getIndexOfPeriod(uid: Any): Int = (uid as? Int) ?: C.INDEX_UNSET
            override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
            override fun getFirstWindowIndex(shuffleModeEnabled: Boolean) = seq.firstOrNull() ?: C.INDEX_UNSET
            override fun getNextWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean): Int {
                val w = seq
                val at = w.indexOf(windowIndex)
                return when {
                    at in 0 until w.size - 1 -> w[at + 1]
                    repeatMode == Player.REPEAT_MODE_ALL && w.isNotEmpty() -> w.first()
                    else -> C.INDEX_UNSET
                }
            }
            override fun getPreviousWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean): Int {
                val w = seq
                val at = w.indexOf(windowIndex)
                return when {
                    at > 0 -> w[at - 1]
                    repeatMode == Player.REPEAT_MODE_ALL && w.isNotEmpty() -> w.last()
                    else -> C.INDEX_UNSET
                }
            }
        }

        fun install() {
            every { controller.isConnected } returns true
            every { controller.mediaItemCount } answers { items.size }
            every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
            every { controller.currentMediaItemIndex } answers { cur }
            every { controller.currentMediaItem } answers { items.getOrNull(cur) }
            every { controller.shuffleModeEnabled } answers { shuffle }
            every { controller.shuffleModeEnabled = any() } answers { shuffle = firstArg() }
            every { controller.repeatMode } answers { repeat }
            every { controller.repeatMode = any() } answers { repeat = firstArg() }
            every { controller.currentTimeline } answers { timeline() }
            every { controller.isPlaying } returns true
            every { controller.playWhenReady } returns true
            every { controller.playbackState } returns Player.STATE_READY
            every { controller.currentPosition } returns 30_000L
            every { controller.duration } returns 180_000L
            every { controller.nextMediaItemIndex } answers { timeline().getNextWindowIndex(cur, repeat, shuffle) }
            every { controller.hasNextMediaItem() } answers { cur < items.size - 1 }
            every { controller.seekToNextMediaItem() } answers { cur = timeline().getNextWindowIndex(cur, repeat, shuffle) }
            every { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) } answers {
                items.clear(); items += firstArg<List<MediaItem>>(); cur = secondArg()
                order = items.indices.toMutableList()
            }
            every { controller.addMediaItems(any<List<MediaItem>>()) } answers {
                items += firstArg<List<MediaItem>>(); order = items.indices.toMutableList()
            }
            every { controller.removeMediaItem(any()) } answers {
                val at = firstArg<Int>(); items.removeAt(at); if (at < cur) cur--
            }
            every { controller.removeMediaItems(any(), any()) } answers {
                val from = firstArg<Int>(); val to = secondArg<Int>()
                repeat(to - from) { items.removeAt(from) }
                if (cur >= to) cur -= (to - from) else if (cur >= from) cur = from
                order = items.indices.toMutableList()
            }
            every { controller.replaceMediaItems(any(), any(), any()) } answers {
                replaceCalls++
                val from = firstArg<Int>(); val to = secondArg<Int>(); val list = thirdArg<List<MediaItem>>()
                repeat(to - from) { items.removeAt(from) }
                items.addAll(from, list)
                if (cur >= to) cur += list.size - (to - from)
                order = items.indices.toMutableList()
            }
            every { controller.moveMediaItem(any(), any()) } answers {
                moveCalls++
                val from = firstArg<Int>(); val to = secondArg<Int>()
                val moved = items.removeAt(from); items.add(to, moved)
                order = items.indices.toMutableList()
                cur = when {
                    cur == from -> to
                    from < cur && to >= cur -> cur - 1
                    from > cur && to <= cur -> cur + 1
                    else -> cur
                }
            }
            every { controller.sendCustomCommand(any(), any()) } answers {
                val action = firstArg<SessionCommand>().customAction
                val args = secondArg<Bundle>()
                customCommands += action to args
                if (action == StashPlaybackService.COMMAND_SET_SHUFFLE_ORDER) {
                    args.getIntArray(StashPlaybackService.EXTRA_SHUFFLE_ORDER)?.let { order = it.toMutableList() }
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
    }

    /**
     * The Smart Radio as the player sees it. The plan it hands back is fully scripted: by default
     * it REVERSES the movable songs it is given — a permutation nobody can mistake for a no-op.
     */
    private class FakeSmartEngine : StashRadioIntelligenceEngine {
        val startedSeeds = mutableListOf<String>()
        val queuedIds = mutableListOf<Long>()
        val observations = mutableListOf<Pair<Long, RadioObservation>>()
        override var config: SmartRadioConfig = SmartRadioConfig()
        var planOverride: ((List<RadioQueueManager.MovableSong>) -> List<RadioQueueManager.MovableSong>)? = null
        var candidates: List<Track> = emptyList()
        private var stationIds = setOf<Long>()

        override val active: Boolean get() = stationIds.isNotEmpty()
        override val learns: Boolean get() = config.learns
        override fun isStationSong(trackId: Long): Boolean = trackId in stationIds

        override suspend fun stationStarted(
            seedLabel: String,
            seedArtists: Collection<String>,
            engineKey: String,
            station: RadioStation?,
            firstBatch: List<Track>,
            nowMs: Long,
        ): StationOpening {
            startedSeeds += seedLabel
            stationIds = firstBatch.mapTo(HashSet()) { it.id }
            return StationOpening(firstBatch, stationIds, firstBatch.associate { it.id to SongReason(SongReason.Kind.SEED, it.artist) })
        }

        /** Claim ids as the session's own, as the real engine's queued() does when it queues them. */
        fun claim(ids: List<Long>) {
            stationIds = stationIds + ids
        }

        override fun stationEnded(nowMs: Long) {
            stationIds = emptySet()
        }

        override fun observed(interaction: com.stash.core.data.radio.intelligence.RadioInteraction, nowMs: Long) = Unit

        override fun observed(trackId: Long, artist: String, title: String, observation: RadioObservation, positionRatio: Float) {
            observations += trackId to observation
        }

        override fun observedLike(trackId: Long, liked: Boolean) = Unit

        override suspend fun nextCandidates(want: Int): List<Track>? = candidates.takeIf { it.isNotEmpty() }

        override fun growWanted(futureRemaining: Int, unlimitedDefault: Int): Int = when (config.queueSize) {
            com.stash.core.data.radio.intelligence.RadioQueueSizeMode.UNLIMITED -> unlimitedDefault
            else -> (config.queueSize.initial - futureRemaining).coerceAtLeast(0)
        }

        override fun queued(tracks: List<Track>, firstCopy: Int, nowMs: Long) {
            queuedIds += tracks.map { it.id }
            stationIds = stationIds + tracks.map { it.id }
        }

        override suspend fun planQueue(movable: List<QueuedSong>, futureSizeTotal: Int): DynamicQueuePlan? {
            val old = movable.map {
                RadioQueueManager.MovableSong(it.trackId, it.copy, it.artist, it.title, 0.0, false)
            }
            val new = planOverride?.invoke(old) ?: old.asReversed()
            return DynamicQueuePlan(old, new, refill = 0, isNoOp = new == old)
        }

        override suspend fun reason(trackId: Long): SongReason? = SongReason(SongReason.Kind.STATION_PICK, null)
    }

    @Before
    fun setUp() {
        coEvery { playbackStateStore.saveQueue(any(), any(), any(), any()) } answers {
            savedQueues += firstArg<List<Long>>()
            Unit
        }
        repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = playbackStateStore,
            musicRepository = musicRepository,
            streamingPreference = streamingPreference,
            streamResolver = streamResolver,
            streamUrlCache = streamUrlCache,
            connectivity = connectivity,
            trackDao = trackDao,
            playbackResumer = PlaybackResumer(playbackStateStore, trackDao),
            radioEngines = radioEngines(radioGenerator),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus().apply { onServiceCreated() },
            smartRadio = smart,
        )
        fake.install()
        repo.controllerDeferred = controller
        // Room by id (a window's songs are read back through this): any order, like SQLite's IN.
        coEvery { trackDao.getByIds(any()) } answers {
            firstArg<List<Long>>().reversed().map {
                com.stash.core.data.db.entity.TrackEntity(id = it, title = "T$it", artist = "A$it", isStreamable = true)
            }
        }
    }

    /** A fresh station of [n] songs (ids 101, 102, ...), playing its first song, state published. */
    private suspend fun startStation(n: Int = 6) {
        val batch = (0 until n).map { track(101L + it) }
        coEvery { radioGenerator.start(any()) } returns (mockk<RadioSession>(relaxed = true) to batch)
        // The station's own continuation is empty: the engine (not the generator) feeds any grow.
        coEvery { radioGenerator.nextBatch(any()) } returns emptyList()
        smart.candidates = emptyList()

        val started = repo.startRadio(RadioSeed.Artist("MBV", "id"))
        idle()
        repo.updateState(controller) // the player reports its new queue, as the service would
        idle()

        assertThat(started).isEqualTo(com.stash.core.model.RadioStartResult.Started)
        assertThat(smart.startedSeeds).containsExactly("MBV")
        assertThat(smart.queuedIds).containsAtLeastElementsIn(batch.map { it.id }).inOrder()
    }

    // ── 1 + 2 + 3 + 5: straight queue ────────────────────────────────────────────

    @Test
    fun `a reorder keeps the three representations in step and leaves the seam alone`() = runTest {
        startStation(6)
        val beforeIds = fake.ids()
        assertThat(beforeIds).containsExactly(101L, 102L, 103L, 104L, 105L, 106L).inOrder()

        repo.applySmartRadioReorder()
        idle()

        // The planned future (positions 2..5 reversed; 0 = playing, 1 = the primed next, both protected).
        val expected = listOf(101L, 102L, 106L, 105L, 104L, 103L)
        // 1. The player's timeline.
        assertThat(fake.ids()).containsExactlyElementsIn(expected).inOrder()
        // 2. The logical queue (what the sheet shows and prefetch reads).
        assertThat(repo.currentQueueTracks.map { it.id }).containsExactlyElementsIn(expected).inOrder()
        // 3. The persisted queue (what a restart resumes from).
        assertThat(savedQueues.last()).containsExactlyElementsIn(expected).inOrder()
        // 5. Up next: the published queue is the queue that will play, current index unchanged.
        val state = repo.playerState.value
        assertThat(state.queue.map { it.id }).containsExactlyElementsIn(expected).inOrder()
        assertThat(state.currentIndex).isEqualTo(0)
        // 2 + 3. Crossfade and prefetch: the song playing and the song primed behind it are untouched.
        assertThat(fake.items[0].mediaId.toLong()).isEqualTo(101L)
        assertThat(fake.items[1].mediaId.toLong()).isEqualTo(102L)
        assertThat(fake.timeline().getNextWindowIndex(fake.cur, fake.repeat, fake.shuffle)).isEqualTo(1)
    }

    @Test
    fun `a Play next the user queued keeps its place`() = runTest {
        startStation(6)
        // The user queued one of their own next, right behind the playing song.
        fake.items[1] = PlayNext.tag(fake.items[1])

        repo.applySmartRadioReorder()
        idle()

        // The tagged song is still right behind the playing one (and still tagged).
        assertThat(PlayNext.isTagged(fake.items[1])).isTrue()
        assertThat(fake.items[1].mediaId.toLong()).isEqualTo(102L)
        // The movable region started after it: the rest is reversed.
        assertThat(fake.ids()).containsExactly(101L, 102L, 106L, 105L, 104L, 103L).inOrder()
    }

    // ── 4: shuffle ───────────────────────────────────────────────────────────────

    @Test
    fun `under shuffle the walk is re-sent as a permutation and the timeline is not touched`() = runTest {
        startStation(6)
        fake.shuffle = true
        repo.updateState(controller) // the display walks the new mode
        idle()
        val timelineBefore = fake.ids()

        repo.applySmartRadioReorder()
        idle()

        // The command the service validates went out with the planned walk.
        val sent = fake.customCommands.filter { it.first == StashPlaybackService.COMMAND_SET_SHUFFLE_ORDER }
        assertThat(sent).hasSize(1)
        val walk = sent.single().second.getIntArray(StashPlaybackService.EXTRA_SHUFFLE_ORDER)!!.toList()
        assertThat(walk.sorted()).isEqualTo(walk.indices.toList()) // a permutation, as the service demands
        // Play order: the current song, the primed next, then the rest reversed.
        assertThat(walk).containsExactly(0, 1, 5, 4, 3, 2).inOrder()
        // The timeline itself did not move (the fake applied the walk; nothing else changed).
        assertThat(fake.replaceCalls).isEqualTo(0)
        assertThat(fake.moveCalls).isEqualTo(0)
        assertThat(fake.ids()).isEqualTo(timelineBefore)
        // And the queue that will actually play now follows the new walk.
        assertThat(fake.playOrderIds()).containsExactly(101L, 102L, 106L, 105L, 104L, 103L).inOrder()
    }

    // ── 6: a big queue's window ──────────────────────────────────────────────────

    @Test
    fun `a windowed big queue re-orders in its slots and every representation still agrees`() = runTest {
        // A whole library the player holds as a window, playing its last song. The window is full,
        // so first the queue's own eviction makes room at its end (as playback's slides do), then
        // the station's songs are appended the way a station behind the last song is: into the
        // whole order's end, as many into the player as the window takes.
        repo.setQueue(library(600), startIndex = 599)
        idle()
        assertThat(repo.queueWindow).isNotNull()
        repo.evictFromQueue(setOf(594L, 595L, 596L, 597L, 598L, 599L))
        repo.updateState(controller)
        idle()
        val window = repo.queueWindow
        assertThat(window).isNotNull()
        assertThat(window!!.endsAtOrderEnd).isTrue()

        val station = (0 until 6).map { track(701L + it) }
        assertThat(repo.addToQueue(station)).isTrue()
        repo.updateState(controller)
        idle()
        // The station's six went into the window's end - the session's own songs, as queued() names them.
        smart.claim(station.map { it.id })
        assertThat(fake.ids().takeLast(6)).containsExactly(701L, 702L, 703L, 704L, 705L, 706L).inOrder()

        val curSlot = fake.cur
        assertThat(fake.items[curSlot].mediaId.toLong()).isEqualTo(600L) // the last library song still playing

        repo.applySmartRadioReorder()
        idle()

        val windowIds = window.windowIds().toList()
        // The window's order IS the timeline, slot for slot, and the logical queue mirrors it.
        assertThat(windowIds).isEqualTo(fake.ids())
        assertThat(repo.currentQueueTracks.map { it.id }).isEqualTo(windowIds)
        // The published Up next is the same order (the display overlays the logical queue).
        repo.updateState(controller)
        idle()
        assertThat(repo.playerState.value.queue.map { it.id }).isEqualTo(windowIds)
        // The playing song and the song right behind it are untouched - the window moved only
        // its own future, in its own slots, with moveMediaItem pairs (no replace, no re-set).
        assertThat(fake.items[curSlot].mediaId.toLong()).isEqualTo(600L)
        assertThat(fake.items[curSlot + 1].mediaId.toLong()).isEqualTo(701L)
        assertThat(fake.replaceCalls).isEqualTo(0)
        assertThat(fake.moveCalls).isGreaterThan(0)
        // The station's movable future reversed: 706 now plays first of the reversed part.
        assertThat(fake.ids().takeLast(6)).containsExactly(701L, 706L, 705L, 704L, 703L, 702L).inOrder()
        // The window still vouches for the timeline (what updateState's sync check reads).
        assertThat(repo.queueWindow).isSameInstanceAs(window)
    }

    // ── The lessons the player reports ───────────────────────────────────────────

    @Test
    fun `a skip teaches Skipped and an auto-advance teaches Played`() = runTest {
        startStation(6)
        repo.updateState(controller)
        idle()

        // Skip the first song 30s into its 3 minutes (a clear early skip).
        repo.skipNext()
        idle()
        repo.playerListener.onMediaItemTransition(fake.items[1], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        idle()
        repo.updateState(controller)
        idle()

        assertThat(smart.observations).containsExactly(101L to RadioObservation.SKIPPED)

        // The second song plays out on its own.
        repo.playerListener.onMediaItemTransition(fake.items[2], Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        idle()

        assertThat(smart.observations).containsExactly(
            101L to RadioObservation.SKIPPED,
            102L to RadioObservation.PLAYED,
        ).inOrder()
    }

    @Test
    fun `a replaced queue teaches nothing and closes the session`() = runTest {
        startStation(6)

        repo.setQueue(listOf(track(9)))
        idle()

        assertThat(smart.active).isFalse()
        assertThat(smart.observations).isEmpty()
        coVerify(exactly = 0) { radioGenerator.nextBatch(any()) }
    }

    // ── Growing through the engine ────────────────────────────────────────────────

    @Test
    fun `a grow takes the engine's ranked candidates, not the station's next batch`() = runTest {
        startStation(6)
        val extra = listOf(track(201), track(202))
        smart.candidates = extra
        savedQueues.clear()

        repo.growRadio()
        repo.updateState(controller) // the player reports the grown timeline, as the service would
        idle()

        // The engine provided the batch (its pool wrapped the station; the player asked the engine).
        assertThat(fake.ids().takeLast(2)).containsExactly(201L, 202L).inOrder()
        assertThat(smart.queuedIds).containsAtLeast(201L, 202L).inOrder()
        coVerify(exactly = 0) { radioGenerator.nextBatch(any()) }
        // The grown queue is persisted in the same step, like every append before it.
        assertThat(savedQueues.last().takeLast(2)).containsExactly(201L, 202L).inOrder()
    }

    @Test
    fun `a limited queue mode fills to its size when the station starts`() = runTest {
        smart.config = SmartRadioConfig(
            queueSize = com.stash.core.data.radio.intelligence.RadioQueueSizeMode.FIFTY,
        )
        // The first batch is small; the engine's pool has the rest of the mode's size.
        val batch = (0 until 5).map { track(101L + it) }
        coEvery { radioGenerator.start(any()) } returns (mockk<RadioSession>(relaxed = true) to batch)
        smart.candidates = (5 until 12).map { track(101L + it) } // 7 more: still short of 50, the pool is exhausted

        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        idle()

        // The whole opening (5 + 7) is queued: the mode fills as far as the station can reach.
        assertThat(fake.ids()).hasSize(12)
        assertThat(repo.currentQueueTracks).hasSize(12)
    }
}
