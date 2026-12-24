package com.stash.core.data.radio.intelligence

import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.SmartRadioPreference
import com.stash.core.data.radio.RadioEngines
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioStation
import com.stash.core.data.recs.Freshness
import com.stash.core.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One queued song as the player hands it to the planner: the identity the queue knows it by
 * (id + copy) and the words the profile knows it by.
 *
 * [currentOrdinal] is where the song stands right now within the region it can move in (0 first):
 * the planner's engine-order bias is sticky — a plan of equal scores leaves the queue exactly as
 * it is, so the queue never churns on every song.
 */
data class QueuedSong(
    val trackId: Long,
    val copy: Int,
    val artist: String,
    val title: String,
    val currentOrdinal: Int,
    val regionSize: Int,
)

/** The engine's answer when a station opens: the first batch in the order the listener's taste asks. */
data class StationOpening(
    val ordered: List<Track>,
    /** The ids the session itself queued (seed included): only these may ever be re-ordered. */
    val stationIds: Set<Long>,
    /** Why each song was queued, by id. */
    val reasons: Map<Long, SongReason>,
)

/**
 * The Smart Radio the player talks to (design 2026-12-14/15): the engine whose candidates the
 * station found, plus what the listener teaches it, plus the queue that re-orders itself while it
 * plays. Everything the player must NOT worry about lives behind this interface: the session row,
 * the profiles, the reason rows, the candidate pool.
 *
 * The player's side of the contract, in one place:
 * - [stationStarted] when a station starts (both entry points), [stationEnded] when it is over.
 * - [observed] for every interaction it sees (a song that played, a skip, a repeat, a return).
 * - [nextCandidates] instead of the station's own next batch while a smart session is open.
 * - [planQueue] after every song change, with ONLY the songs it may move (the song playing, the
 *   song after it, and every Play next are already excluded by the player).
 */
interface StashRadioIntelligenceEngine {
    /** True while a smart session is open (a station that started with learning on). */
    val active: Boolean

    /** The open session's configuration (its per-radio snapshot), or null with no session. */
    val config: SmartRadioConfig?

    /** True while the open session learns — the player skips every learning hook otherwise. */
    val learns: Boolean

    /** The ids the session queued itself; a song not in them is the listener's own choice, never moved. */
    fun isStationSong(trackId: Long): Boolean

    suspend fun stationStarted(
        seedLabel: String,
        seedArtists: Collection<String>,
        engineKey: String,
        station: RadioStation?,
        firstBatch: List<Track>,
        nowMs: Long,
    ): StationOpening?

    /**
     * Closes the open session (station off, queue replaced). Synchronous on the caller's thread —
     * the session is gone the moment this returns — so a station that starts right after can
     * never have its own row closed by the previous one's goodbye. The row write is queued.
     */
    fun stationEnded(nowMs: Long)

    /** Learns one interaction; a no-op with no session or with learning off. */
    fun observed(interaction: RadioInteraction, nowMs: Long)

    /**
     * The player's shorthand: the lesson in words, with the song's own id/title/artist. The
     * engine folds the profile keys itself.
     */
    fun observed(trackId: Long, artist: String, title: String, observation: RadioObservation, positionRatio: Float = 0f)

    /** A like the player saw (track id only: the engine looks the song's words up itself). */
    fun observedLike(trackId: Long, liked: Boolean)

    /**
     * The songs to queue next, in the order the listener's taste asks for: the station's pool,
     * filled to [want] and ranked. Null when no smart session is open — the player then takes the
     * station's own next batch, exactly as it always did.
     */
    suspend fun nextCandidates(want: Int): List<Track>?

    /** How many songs the next grow should aim for: the mode's size less what is still queued. */
    fun growWanted(futureRemaining: Int, unlimitedDefault: Int): Int

    /** Records why each freshly queued song was queued (its copy, as the queue holds it). */
    fun queued(tracks: List<Track>, firstCopy: Int, nowMs: Long)

    /**
     * The dynamic queue plan for the songs it may move. Null when there is nothing to plan (no
     * session, learning off, or the region is too small to matter).
     */
    suspend fun planQueue(movable: List<QueuedSong>, futureSizeTotal: Int): DynamicQueuePlan?

    /** Why a queued song was queued, for the row under it in Up next. */
    suspend fun reason(trackId: Long): SongReason?
}

/**
 * The real engine. One session at a time (a station replaces the queue; two stations never
 * coexist). The session is written on the main thread only (the player's hooks all arrive there);
 * the database writes go through [RadioHistoryRepository]'s writer thread; the global summary is
 * [RadioPreferenceAnalyzer]'s cached read. Nothing here touches a player: the player applies what
 * it is told.
 *
 * The hybrid branch's design: the candidate pool the session draws from is the MERGED pool of
 * every engine this build has ([RadioHybridCandidates]) — the station's own engine ahead, the
 * others behind — so the layer's learning, scoring, filtering, re-ranking and explanations work
 * on all three engines' candidates, not one engine's. [engines] is null in hand-built tests (the
 * source manager's pattern); in the graph it is always present, and a build with one engine runs
 * exactly as the single-engine Smart Radio always did.
 */
@Singleton
class StashRadioIntelligenceEngineImpl @Inject constructor(
    private val history: RadioHistoryRepository,
    private val learning: RadioLearningManager,
    private val analyzer: RadioPreferenceAnalyzer,
    private val recommender: RadioRecommendationEngine,
    private val preference: SmartRadioPreference,
    private val trackDao: TrackDao,
    /** Null in hand-built tests; when present, the hybrid pool asks it for the other engines. */
    private val engines: RadioEngines? = null,
) : StashRadioIntelligenceEngine {

    private class Session(
        val id: Long,
        val config: SmartRadioConfig,
        val engineKey: String,
        val label: String,
        val seedArtists: Set<String>,
        val profile: RadioLearningManager.SessionProfile,
        val loader: RadioContinuationLoader?,
        val stationIds: MutableSet<Long>,
        val reasons: HashMap<Long, SongReason>,
        /** The seed as a one-song [RadioSeed]: what the hybrid pool starts the other engines' stations from. */
        val seedForPool: RadioSeed,
        var heardRecently: Set<String> = emptySet(),
        var heardReadAt: Long = 0,
        /** The merged candidate pool, built lazily on the first grow so the station opens at once. */
        var hybrid: RadioHybridCandidates? = null,
    )

    /** The like lookup runs on IO and reads [session]; everything else writes it on the main thread. */
    @Volatile
    private var session: Session? = null

    /**
     * The scope the like lookup runs on. Test seam: a test passes its own scheduler-driven scope
     * so the lookup is deterministic; production keeps the app-lifetime IO one.
     */
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val active: Boolean get() = session != null
    override val config: SmartRadioConfig? get() = session?.config
    override val learns: Boolean get() = session?.config?.learns == true

    private fun now(): Long = System.currentTimeMillis()

    override fun isStationSong(trackId: Long): Boolean = session?.stationIds?.contains(trackId) == true

    override suspend fun stationStarted(
        seedLabel: String,
        seedArtists: Collection<String>,
        engineKey: String,
        station: RadioStation?,
        firstBatch: List<Track>,
        nowMs: Long,
    ): StationOpening? {
        val prefs = preference.current()
        if (prefs.learningMode == RadioLearningMode.OFF || firstBatch.isEmpty()) return null
        val loader = station?.let { RadioContinuationLoader(it) }
        val sessionId = history.openSession(seedLabel, engineKey, prefs, nowMs)
        val head = firstBatch.first()
        // The hybrid pool starts the other engines' stations from the same seed: the head IS the
        // seed the player queued (an engine that only knows one seed starts from the first song —
        // the app's own convention), so one Song carries it.
        val seedForPool = RadioSeed.Song(head.artist, head.title, head.youtubeId)
        val opened = Session(
            id = sessionId,
            config = prefs,
            engineKey = engineKey,
            label = seedLabel,
            seedArtists = seedArtists.map { history.artistAffinityKey(it) }.toSet(),
            profile = RadioLearningManager.SessionProfile(),
            loader = loader,
            stationIds = HashSet(),
            reasons = HashMap(),
            seedForPool = seedForPool,
        )
        val ranked = score(firstBatch.drop(1), opened)
        // The station opens exactly where its engine opened it (the seed first, as the player's
        // start paths and the sheet's preview both expect); learning re-orders the FUTURE, from
        // the first grow on.
        val ordered = ArrayList<Track>(firstBatch.size)
        val reasons = HashMap<Long, SongReason>()
        ordered.add(head)
        reasons[head.id] = SongReason(SongReason.Kind.SEED, head.artist)
        ranked.forEach { (track, reason) ->
            ordered.add(track)
            reasons[track.id] = reason
        }
        firstBatch.forEach { opened.stationIds.add(it.id) }
        opened.reasons.putAll(reasons)
        session = opened
        return StationOpening(ordered, firstBatch.mapTo(HashSet()) { it.id }, reasons)
    }

    override fun stationEnded(nowMs: Long) {
        val ended = session ?: return
        session = null
        history.endSession(ended.id, nowMs)
    }

    override fun observed(interaction: RadioInteraction, nowMs: Long) {
        val s = session ?: return
        if (!s.config.learns) return
        learning.apply(s.profile, interaction)
        history.learn(s.id, interaction, nowMs)
        if (s.config.learningMode == RadioLearningMode.GLOBAL &&
            (interaction is RadioInteraction.Liked || interaction is RadioInteraction.Unliked)
        ) {
            analyzer.invalidateGlobal()
        }
    }

    override fun observedLike(trackId: Long, liked: Boolean) {
        if (session == null || !learns) return
        scope.launch {
            val row = trackDao.getById(trackId) ?: return@launch
            val artistKey = history.artistAffinityKey(row.artist)
            val songKey = history.songAffinityKey(row.artist, row.title)
            observed(
                if (liked) RadioInteraction.Liked(trackId, artistKey, songKey)
                else RadioInteraction.Unliked(trackId, artistKey, songKey),
                now(),
            )
        }
    }

    override fun observed(trackId: Long, artist: String, title: String, observation: RadioObservation, positionRatio: Float) {
        val artistKey = history.artistAffinityKey(artist)
        val songKey = history.songAffinityKey(artist, title)
        observed(
            when (observation) {
                RadioObservation.PLAYED -> RadioInteraction.Played(trackId, artistKey, songKey)
                RadioObservation.SKIPPED -> RadioInteraction.Skipped(trackId, artistKey, songKey, positionRatio)
                RadioObservation.REPEATED -> RadioInteraction.Repeated(trackId, artistKey, songKey)
                RadioObservation.RETURNED_TO -> RadioInteraction.ReturnedTo(trackId, artistKey, songKey)
            },
            now(),
        )
    }

    override suspend fun nextCandidates(want: Int): List<Track>? {
        val s = session ?: return null
        if (!s.config.learns || want <= 0) return null
        val loader = s.loader ?: return null
        val found = hybridOf(s, loader)?.take(want) ?: loader.take(want)
        if (found.isEmpty()) return found
        return score(found, s).map { it.first }
    }

    /**
     * The hybrid pool (the hybrid branch's design): every OTHER engine this build has joins the
     * station's own candidates, built lazily on the first grow so the station still opens at
     * once. An engine that can't serve this seed is skipped ([RadioHybridCandidates]); with no
     * other engine bound, or none in hand-built tests, the grow is exactly what it always was.
     */
    private suspend fun hybridOf(s: Session, loader: RadioContinuationLoader): RadioHybridCandidates? {
        s.hybrid?.let { return it }
        val bound = engines ?: return null
        val others = runCatching { bound.all() }.getOrDefault(emptyList())
            .filter { it.id.key != s.engineKey }
        if (others.isEmpty()) return null
        return RadioHybridCandidates(others, s.seedForPool, loader).also { s.hybrid = it }
    }

    override fun growWanted(futureRemaining: Int, unlimitedDefault: Int): Int {
        val s = session ?: return unlimitedDefault
        return when (s.config.queueSize) {
            RadioQueueSizeMode.UNLIMITED -> unlimitedDefault
            else -> (s.config.queueSize.initial - futureRemaining).coerceAtLeast(0)
        }
    }

    override fun queued(tracks: List<Track>, firstCopy: Int, nowMs: Long) {
        val s = session ?: return
        tracks.forEachIndexed { i, t ->
            s.stationIds.add(t.id)
            history.remember(s.id, t.id, firstCopy + i, s.reasons[t.id] ?: SongReason(SongReason.Kind.STATION_PICK, t.artist), nowMs)
        }
    }

    override suspend fun planQueue(movable: List<QueuedSong>, futureSizeTotal: Int): DynamicQueuePlan? {
        val s = session ?: return null
        if (!s.config.learns || movable.size < 2) return null
        val combined = analyzer.analyze(s.profile, s.config.learningMode) ?: return null
        refreshHeard(s)
        val scoring = RadioRecommendationEngine.Scoring(
            combined = combined,
            heardRecently = s.heardRecently,
            session = s.profile,
            seedArtists = s.seedArtists,
        )
        val movableSongs = movable.mapIndexed { i, q ->
            val candidate = RadioRecommendationEngine.Candidate(
                trackId = q.trackId,
                artist = q.artist,
                title = q.title,
                engineOrdinal = q.currentOrdinal,
                batchSize = q.regionSize,
            )
            val scored = recommender.score(history, scoring, candidate)
            RadioQueueManager.MovableSong(
                id = q.trackId,
                copy = q.copy,
                artistKey = history.artistAffinityKey(q.artist),
                songKey = history.songAffinityKey(q.artist, q.title),
                score = scored.score,
                known = scored.known,
            )
        }
        val plan = RadioQueueManager.plan(
            movable = movableSongs,
            knownTarget = s.config.discovery.knownTarget,
            targetFutureSize = s.config.queueSize.initial,
            currentFutureSize = futureSizeTotal,
            queueSizeMode = s.config.queueSize,
        )
        return DynamicQueuePlan(movableSongs, plan.newOrder, plan.refill, plan.isNoOp)
    }

    override suspend fun reason(trackId: Long): SongReason? = session?.reasons?.get(trackId)

    /** A batch scored: the tracks in ranked order, each with the reason the queue will show. */
    private suspend fun score(batch: List<Track>, s: Session): List<Pair<Track, SongReason>> {
        refreshHeard(s)
        val combined = analyzer.analyze(s.profile, s.config.learningMode)
            ?: return batch.map { it to SongReason(SongReason.Kind.STATION_PICK, it.artist) }
        val scoring = RadioRecommendationEngine.Scoring(
            combined = combined,
            heardRecently = s.heardRecently,
            session = s.profile,
            seedArtists = s.seedArtists,
        )
        val byId = HashMap<Long, Track>(batch.size * 2)
        batch.forEach { byId[it.id] = it }
        return recommender
            .rankBatch(history, scoring, batch.mapIndexed { i, t -> candidateOf(t, i, batch.size) })
            .mapNotNull { scored -> byId[scored.candidate.trackId]?.let { it to scored.reason } }
    }

    private fun candidateOf(t: Track, ordinal: Int, size: Int) = RadioRecommendationEngine.Candidate(
        trackId = t.id,
        artist = t.artist,
        title = t.title,
        engineOrdinal = ordinal,
        batchSize = size,
    )

    private suspend fun refreshHeard(s: Session) {
        if (now() - s.heardReadAt < HEARD_TTL_MS) return
        s.heardRecently = history.recentlyHeardSongKeys(Freshness.NO_REPEAT_DAYS)
        s.heardReadAt = now()
    }

    companion object {
        /** The freshness read happens at most this often (it reads the history tables). */
        const val HEARD_TTL_MS = 60_000L
    }
}
