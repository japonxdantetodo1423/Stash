package com.stash.core.data.radio.intelligence

import com.stash.core.data.radio.RadioEngine
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.recs.SongKey
import com.stash.core.model.Track
import kotlinx.coroutines.CancellationException

/**
 * The hybrid candidate pool (the hybrid branch's design): the station's candidates come from EVERY
 * engine this build has, and the Smart Radio's layer — learning, scoring, filtering, re-ranking,
 * the reasons — works on the MERGED pool, not on one engine's. The station the listener's queue
 * actually follows stays the chosen engine's ([primary]); the other engines join it behind, so the
 * station opens exactly where its engine opened it and the future draws from all of them.
 *
 * The other engines' stations are opened LAZILY, on the first take (the first grow): a station
 * must open at once, and the design's "the station loads more when it needs to" is when the other
 * engines are asked. An engine that can't serve this seed — no linked account, a cookie that has
 * since died — is skipped, exactly as [com.stash.core.data.radio.RadioEngines.start]'s fallback
 * reads the same failure; it is never a crash and never an empty station.
 *
 * A song two engines both found is queued ONCE: the keys are the app's own [SongKey]s, so the
 * same song under two spellings or two ids still folds to one. The dedupe is session-wide, so a
 * grow never hands out a song an earlier grow already queued.
 *
 * Single-threaded by contract: the player's grow is mutex-guarded, and only it pulls here.
 */
class RadioHybridCandidates(
    /** The engines BEYOND the station's own; each is asked for its own station on the same seed. */
    private val others: List<RadioEngine>,
    /** The seed the other engines' stations start from (the one-song seed, the app's own convention). */
    private val seed: RadioSeed,
    /** The station's own loader: its candidates keep their engine's order, ahead of the others'. */
    private val primary: RadioContinuationLoader,
) {
    private val aux = ArrayList<RadioContinuationLoader>()
    private var opened = false
    private val seen = HashSet<String>()

    /**
     * Up to [want] candidates: the primary's first, then the others' round-robin, deduped by
     * [SongKey]. Fewer when everyone is dry — the loaders retry transient failures on the next
     * grow, exactly as the station's own loader always did.
     */
    suspend fun take(want: Int): List<Track> {
        openOthers()
        val out = ArrayList<Track>(want)
        takeFrom(primary, want, out)
        var i = 0
        while (out.size < want && aux.isNotEmpty() && i < MAX_ROUND_TRIPS * aux.size) {
            takeFrom(aux[i % aux.size], want - out.size, out)
            i++
        }
        return out
    }

    private suspend fun takeFrom(loader: RadioContinuationLoader, want: Int, out: MutableList<Track>) {
        if (want <= 0) return
        for (track in loader.take(want)) {
            if (seen.add(SongKey.of(track.artist, track.title))) out += track
        }
    }

    /** Opens each other engine's station once; a failure is an engine this session does without. */
    private suspend fun openOthers() {
        if (opened) return
        opened = true
        for (engine in others) {
            if (aux.size >= MAX_AUX_ENGINES) break
            try {
                val (station, _) = engine.start(seed)
                aux += RadioContinuationLoader(station)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An engine that can't serve is skipped: the primary's own candidates are the
                // station's floor, and the next grow must not pay for this again.
            }
        }
    }

    companion object {
        /** At most this many other engines join one station (the build's engines, in practice). */
        const val MAX_AUX_ENGINES = 2

        /** How many round-robin passes a take makes before it returns what it has. */
        const val MAX_ROUND_TRIPS = 4
    }
}
