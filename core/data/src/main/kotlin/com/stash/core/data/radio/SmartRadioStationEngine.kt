package com.stash.core.data.radio

import com.stash.core.common.primaryArtist
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.recs.SongKey
import com.stash.core.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The Smart station (the fourth radio, design 2026-12-24): the INDEPENDENT radio — an engine
 * whose candidates come only from the listener's own library. It never asks another engine,
 * Last.fm or YouTube Music for anything: no network lookups at all, so with no account linked
 * and no connection the station still plays.
 *
 * The library is what the Library's Songs tab lists: every downloaded song, plus the streamed
 * library rows a synced playlist holds (2026-12-31 — a listener who streams everything through
 * a connected account is as much a library owner as one who downloads; the station serves both,
 * downloaded first). The seed's own songs open the station (its library row carrying the real id
 * the queue, the likes and the scrobbles all know), then the listener's most-present artists
 * ([TrackDao.getTopArtistsInLibrary] — the same proxy of "what they care about" the Discover
 * seeding uses), each artist's songs most-played first and rotated per draw, with the v2 engine's
 * spacing between artists and no song twice in a station. An artist with nothing left is passed
 * over and never blocks the station.
 *
 * Independence is the whole point; intelligence rides on top like on any engine: with the Smart
 * Radio's learning on, the layer scores, re-ranks and explains this station's future too — and
 * with learning off it is a plain, good library radio on its own.
 */
@Singleton
class SmartRadioStationEngine @Inject constructor(
    private val tracks: TrackDao,
) : RadioEngine {

    override val id: RadioEngineId = RadioEngineId.SMART

    /** The library has songs to serve; an empty library is Sin datos disponibles, never a crash. */
    override suspend fun available(): Boolean = try {
        tracks.getInLibraryCount() > 0
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
        val station = Station(seed, tracks)
        val first = station.next(FIRST_BATCH)
        return station to first
    }

    internal class Station(private val seed: RadioSeed, private val tracks: TrackDao) : RadioStation {

        /** The seed's artists first, then the listener's most-present artists: the whole plan, once. */
        private var plan: List<String>? = null

        private val emitted = HashSet<String>() // song keys already handed out: no repeat, ever
        private val drained = HashSet<String>() // artists with nothing left, passed over quietly
        private val recent = ArrayDeque<String>() // artist keys, newest last: the spacing
        private val uses = HashMap<String, Int>() // artist key -> songs drawn from it so far
        private var round = 1
        private var seedRow: Track? = null
        private var seedLoaded = false

        private suspend fun planOf(): List<String> {
            plan?.let { return it }
            val s = seed
            val seedArtists = when (s) {
                is RadioSeed.Song -> listOf(s.artist.primaryArtist())
                is RadioSeed.Artist -> listOf(s.name.primaryArtist())
                is RadioSeed.Many -> (s.songs.map { it.artist.primaryArtist() } + s.artists.map { it.name.primaryArtist() }).distinct()
            }.filter { it.isNotBlank() }.take(MAX_SEED_ARTISTS)
            val top = try {
                tracks.getTopArtistsInLibrary(TOP_ARTISTS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            val seedsLower = seedArtists.map { it.lowercase() }.toSet()
            return (seedArtists + top.filter { it.isNotBlank() && it.lowercase() !in seedsLower }).also { plan = it }
        }

        /** The seed song's own library row, once: the station opens with what the listener tapped. */
        private suspend fun loadSeedRow() {
            if (seedLoaded) return
            seedLoaded = true
            val s = seed as? RadioSeed.Song ?: return
            val rows = try {
                tracks.findAllByExactWords(s.title, s.artist)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            // Downloaded first (it plays without the network); a streamed row is just as good an opener.
            seedRow = (
                rows.firstOrNull { it.isDownloaded }
                    ?: rows.firstOrNull { it.isStreamable || !it.youtubeId.isNullOrBlank() }
                )?.let(::toTrack)
        }

        suspend fun next(size: Int): List<Track> {
            loadSeedRow()
            val artists = planOf()
            val out = ArrayList<Track>(size)
            seedRow?.takeIf { SongKey.of(it.artist, it.title) !in emitted }?.let { row ->
                out += row
                emitted += SongKey.of(row.artist, row.title)
                recent += row.artist.lowercase()
                while (recent.size > ARTIST_GAP) recent.removeFirst()
                seedRow = null
            }
            while (out.size < size) {
                var progressed = false
                for (name in artists) {
                    if (out.size >= size) break
                    val key = name.lowercase()
                    if (key in drained) continue
                    if (key in recent.takeLast(ARTIST_GAP) && (uses[key] ?: 0) >= round) continue
                    val song = songOf(name) ?: run { drained += key; continue }
                    progressed = true
                    uses[key] = (uses[key] ?: 0) + 1
                    emitted += SongKey.of(song.artist, song.title)
                    recent += key
                    while (recent.size > ARTIST_GAP) recent.removeFirst()
                    out += song
                }
                if (!progressed) {
                    if (round < MAX_ROUNDS) {
                        round++
                        recent.clear() // a new round lets every artist go again
                    } else {
                        break
                    }
                }
            }
            return out
        }

        /**
         * One of [name]'s songs, its most played first, rotated per draw; null when none is left.
         * The rows are the library's own (downloaded or streamed members a synced playlist holds),
         * and only ones the queue can actually play leave here.
         */
        private suspend fun songOf(name: String): Track? {
            val rows = try {
                tracks.getByArtist(name, includeNotDownloaded = true, libraryOnly = true).first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return null
            }
            val fresh = rows.filter { row ->
                row.title.isNotBlank() && row.artist.isNotBlank() &&
                    SongKey.of(row.artist, row.title) !in emitted &&
                    (row.isDownloaded || row.isStreamable || !row.youtubeId.isNullOrBlank())
            }
            if (fresh.isEmpty()) return null
            val ranked = fresh.sortedByDescending { it.playCount }
            val drawn = uses[name.lowercase()] ?: 0
            return toTrack(ranked[drawn % ranked.size])
        }

        /** The columns a queue row shows, from the library row itself: the song keeps its real id. */
        private fun toTrack(row: TrackEntity) = Track(
            id = row.id,
            title = row.title,
            artist = row.artist,
            album = row.album,
            durationMs = row.durationMs,
            albumArtUrl = row.albumArtUrl,
            albumArtPath = row.albumArtPath,
            youtubeId = row.youtubeId,
            source = row.source,
            isDownloaded = row.isDownloaded,
            isStreamable = row.isStreamable,
            playCount = row.playCount,
        )

        override suspend fun nextBatch(): List<Track> = next(GROW_BATCH)
    }

    companion object {
        const val FIRST_BATCH = 12
        const val GROW_BATCH = 12
        const val TOP_ARTISTS = 40
        const val MAX_SEED_ARTISTS = 8
        const val ARTIST_GAP = 3
        const val MAX_ROUNDS = 3
    }
}
