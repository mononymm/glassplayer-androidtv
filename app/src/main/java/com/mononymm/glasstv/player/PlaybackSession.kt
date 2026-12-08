package com.mononymm.glasstv.player

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mononymm.glasstv.plex.EngineChoice
import com.mononymm.glasstv.plex.Item
import com.mononymm.glasstv.plex.MediaInfo
import com.mononymm.glasstv.plex.Plex
import com.mononymm.glasstv.plex.SubResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One playback: loads Plex metadata, picks the engine, reports progress back to Plex,
 * and finds the next episode. Can switch engines mid-file, keeping the position.
 */
class PlaybackSession(
    private val ctx: Context,
    private val plex: Plex,
    startItem: Item,
    private val fromStart: Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var item by mutableStateOf(startItem)
        private set
    var info by mutableStateOf<MediaInfo?>(null)
        private set
    var engine by mutableStateOf<Engine?>(null)
        private set
    var reason by mutableStateOf("")
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var next by mutableStateOf<Item?>(null)
        private set
    /** Episodes of the current season (empty for movies and single files). */
    var playlist by mutableStateOf<List<Item>>(emptyList())
        private set
    /** Bumps whenever the engine (and so the video view) is replaced. */
    var generation by mutableStateOf(0)
        private set

    private var scrobbled = false
    private var reporter: Job? = null
    private var lastPaused: Boolean? = null
    private var startedAt = 0L

    init {
        open(startItem, if (fromStart) 0L else -1L, null)
    }

    /** startMs = -1 resumes from Plex's saved position. */
    private fun open(target: Item, startMs: Long, force: EngineChoice?) {
        scope.launch {
            loadError = null
            next = null
            scrobbled = false
            val mi = runCatching { plex.mediaInfo(target.ratingKey) }.getOrNull()
            if (mi == null) {
                loadError = "Couldn't load this file from Plex."
                return@launch
            }
            item = mi.item
            info = mi
            val pick = if (force != null) EnginePicker.Pick(force, "Chosen in player")
            else EnginePicker.pick(mi, plex.prefs, mi.item.showKey, mi.item.sectionId)
            reason = pick.reason
            val start = if (startMs >= 0) startMs else resumePoint(mi.item)
            startEngine(pick.engine, mi, start)
            if (mi.item.isEpisode) {
                next = runCatching { plex.nextEpisode(mi.item) }.getOrNull()
                val season = mi.item.seasonKey
                playlist = if (season == null) emptyList()
                else runCatching { plex.children(season) }.getOrNull()?.filter { it.isEpisode } ?: emptyList()
            } else {
                playlist = emptyList()
            }
        }
    }

    private fun resumePoint(it: Item): Long {
        val off = it.viewOffset
        // Plex keeps a position for nearly-finished files; start those over.
        return if (off > 0 && (it.duration == 0L || off < it.duration * 0.95)) off else 0L
    }

    private fun startEngine(choice: EngineChoice, mi: MediaInfo, startMs: Long) {
        engine?.release()
        val e = Engines.create(choice, ctx, plex.prefs)
        engine = e
        generation++
        val subs = mi.subs.filter { it.external && it.key != null }.map {
            ExternalSub(plex.subtitleUrl(it.key!!), it.codec, it.title, it.language)
        }
        startedAt = startMs
        e.load(LoadRequest(plex.mediaUrl(mi.partKey), startMs, plex.mediaHeaders(), mi, subs, plexPick(mi)))
        startReporting(e)
    }

    /** The tracks Plex picks for this file and account: the choice made in any Plex app, else its language settings. */
    private fun plexPick(mi: MediaInfo): TrackPick {
        val embedded = mi.subs.filter { !it.external }
        val chosen = mi.subs.firstOrNull { it.selected }
        val sub = when {
            chosen == null -> if (mi.subs.isEmpty()) SubPick.Leave else SubPick.Off
            chosen.external -> SubPick.Sidecar(chosen.title)
            chosen.index != null -> SubPick.Embedded(chosen.index, embedded.indexOf(chosen))
            else -> SubPick.Leave
        }
        return TrackPick(mi.audioIndex, mi.audioOrdinal, sub)
    }

    private fun startReporting(e: Engine) {
        reporter?.cancel()
        lastPaused = null
        reporter = scope.launch {
            var ticks = 0
            while (isActive) {
                delay(1000)
                val s = e.state
                if (s.durationMs <= 0) continue
                // Don't tell Plex anything until the player has actually reached the resume
                // point, or an early "0:00" report would wipe the saved position.
                if (s.buffering && s.positionMs == 0L) continue
                if (startedAt > 5000 && s.positionMs < 1000) continue
                ticks++
                val pausedChanged = lastPaused != s.paused
                if (pausedChanged || ticks % 10 == 0) {
                    lastPaused = s.paused
                    report(if (s.paused) "paused" else "playing", s.positionMs, s.durationMs)
                }
                if (!scrobbled && s.positionMs > s.durationMs * 0.9) {
                    scrobbled = true
                    val k = item.ratingKey
                    // The other episodes in this file were watched too.
                    val file = playlist.firstOrNull { it.ratingKey == k }?.filePath ?: item.filePath
                    val same = if (file == null) emptyList() else playlist.filter { it.filePath == file && it.ratingKey != k }.map { it.ratingKey }
                    scope.launch { plex.markWatched(k); same.forEach { plex.markWatched(it) } }
                }
            }
        }
    }

    private suspend fun report(state: String, pos: Long, dur: Long) {
        val it = item
        withContext(Dispatchers.IO) { runCatching { plex.timeline(it, state, pos, dur) } }
    }

    /**
     * Searches with the file name (as Plex's own apps do), then drops results that name a
     * different episode. Results with no episode number in their name are kept.
     */
    suspend fun searchSubtitles(lang: String): List<SubResult> {
        val cur = item
        val all = plex.searchSubtitles(cur.ratingKey, lang, info?.fileName)
        val season = cur.seasonIndex
        val episode = cur.index
        if (!cur.isEpisode || season == null || episode == null) return all
        return all.filter { r ->
            val tag = episodeIn(r.name) ?: return@filter true
            tag.first == season && tag.second == episode
        }
    }

    private val sxe = Regex("""(?i)(?:^|[^a-z0-9])s(\d{1,2})[ ._-]*e(\d{1,3})(?![0-9])""")
    private val nxn = Regex("""(?:^|[^0-9])(\d{1,2})x(\d{2,3})(?![0-9])""")

    private fun episodeIn(name: String): Pair<Int, Int>? {
        sxe.find(name)?.let { return it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        nxn.find(name)?.let { return it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        return null
    }

    /** Has Plex download [r], then adds it to the player and switches to it. */
    suspend fun downloadSubtitle(r: SubResult): Boolean {
        val key = item.ratingKey
        val before = info?.subs?.map { it.id }?.toSet() ?: emptySet()
        if (!plex.addSubtitle(key, r)) return false
        // The server attaches it a moment later; check a few times.
        repeat(8) {
            val mi = runCatching { plex.mediaInfo(key) }.getOrNull()
            val added = mi?.subs?.firstOrNull { it.external && it.key != null && it.id !in before }
            if (mi != null && added != null) {
                info = mi
                engine?.addSub(ExternalSub(plex.subtitleUrl(added.key!!), added.codec, added.title, added.language))
                return true
            }
            delay(750)
        }
        return false
    }

    fun switchEngine() {
        val e = engine ?: return
        val mi = info ?: return
        val other = if (e.choice == EngineChoice.MPV) EngineChoice.EXO else EngineChoice.MPV
        val pos = e.state.positionMs
        reason = "Chosen in player"
        startEngine(other, mi, pos)
    }

    /** Stops the current file (reporting its position) and plays [target]. */
    fun play(target: Item, fromStart: Boolean = false) {
        stopReporting()
        open(target, if (fromStart) 0L else -1L, null)
    }

    private fun stopReporting() {
        reporter?.cancel()
        val e = engine ?: return
        val s = e.state
        val it = item
        if (s.durationMs > 0 && !(startedAt > 5000 && s.positionMs < 1000)) {
            CoroutineScope(Dispatchers.IO).launch {
                withContext(NonCancellable) { runCatching { plex.timeline(it, "stopped", s.positionMs, s.durationMs) } }
            }
        }
    }

    fun close() {
        stopReporting()
        engine?.release()
        engine = null
        scope.cancel()
    }
}
