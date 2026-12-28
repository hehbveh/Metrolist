package com.metrolist.shared.playback

import androidx.compose.runtime.snapshotFlow
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.automix.Automix
import com.metrolist.shared.playback.automix.AutomixTransition
import com.metrolist.shared.playback.automix.automixCanDownload
import com.metrolist.shared.settings.MixedPlaylists
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.storage.IosAudioDownloadManager
import com.metrolist.shared.storage.iosAudioFileExtension
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

private const val TAG = "Automix"

/** Rendering the bridge file and queueing it behind the playing song takes a few seconds. */
internal const val MIX_LEAD_MS = 8_000L
private const val KEPT_MIX_SONGS = 4

/** A blend for the change from one playback to the next song. */
internal class IosMixTransition(
    val playbackInstanceId: Long,
    val nextSongId: String,
    val transition: AutomixTransition,
)

/** Prepares the blends of a mixed playlist and hands them to [player]. */
internal class IosMixTransitions(
    scope: CoroutineScope,
    private val player: MusicPlayer,
    private val database: MusicDatabase,
    private val songs: IosMixSongs,
    private val resolve: suspend (SongItem) -> PlaybackResource?,
    private val isAllowed: () -> Boolean,
) {
    /** The playlist the queue started from when it was played in the playlist's own order. */
    val origin = MutableStateFlow<String?>(null)

    val analysis =
        Automix.analysisQueue(
            scope,
            database.dao(),
            player.queueState,
            // A mix that has to be known before its first song starts needs the song after the next one too.
            songsAhead = player.playsOnSinglePlayerRoute.map { if (it) 2 else 1 },
        ) { song, urgent ->
            songs.path(song) { if (urgent && automixCanDownload()) knownResource(song) ?: resolve(song) else null }
        }

    private class Plan(
        val pair: MixingPair,
        val startFrame: Long,
    )

    /** The mixes out of the playing and the next song, by song ids. */
    private var plans = emptyMap<Pair<String, String>, Plan>()

    private data class Target(
        val playbackInstanceId: Long,
        val from: SongItem,
        val next: SongItem,
        val resource: PlaybackResource,
        val origin: String,
    )

    init {
        player.isMixingPair = ::isMixing
        player.plannedMixStart = { outgoing, incoming -> plans[outgoing?.id to incoming.id]?.startFrame }
        scope.launch {
            combine(
                player.queueState,
                origin,
                snapshotFlow { Settings.shared.mixedPlaylistsJson },
            ) { queue, playlist, _ ->
                val upcoming = queue.entries.drop(queue.currentIndex.coerceAtLeast(0)).take(3)
                playlist to upcoming.map { it.song }.zipWithNext().filter { (outgoing, incoming) -> isMixing(outgoing, incoming) }
            }.distinctUntilChanged().collectLatest { (playlist, pairs) -> plan(playlist, pairs) }
        }
        scope.launch {
            combine(
                player.playbackInstance,
                player.preparedNext,
                origin,
                player.queueState.map { player.isShuffleEnabled },
                snapshotFlow { Settings.shared.mixedPlaylistsJson },
            ) { current, prepared, playlist, _, _ ->
                if (current == null || prepared == null || playlist == null || !isMixing(current.second, prepared.first)) {
                    null
                } else {
                    Target(current.first, current.second, prepared.first, prepared.second, playlist)
                }
            }.distinctUntilChanged { old, new ->
                old?.playbackInstanceId == new?.playbackInstanceId && old?.next?.id == new?.next?.id &&
                    old?.resource?.url == new?.resource?.url && old?.origin == new?.origin
            }.collectLatest { target ->
                player.armMix(null)
                if (target != null) prepare(target)
            }
        }
    }

    private fun isMixing(
        outgoing: SongItem?,
        incoming: SongItem,
    ): Boolean =
        Automix.isSupported && isAllowed() &&
            isMixingTransition(origin.value, player.isShuffleEnabled, outgoing, incoming, MixedPlaylists::isMixed)

    private fun knownResource(song: SongItem): PlaybackResource? =
        player.currentPlaybackResource.value?.takeIf { player.currentSong.value?.id == song.id }
            ?: player.preparedNext.value
                ?.takeIf { it.first.id == song.id }
                ?.second

    private suspend fun plan(
        playlist: String?,
        pairs: List<Pair<SongItem, SongItem>>,
    ) {
        val kept = plans.filterKeys { key -> pairs.any { (from, next) -> key == from.id to next.id } }
        if (kept.size != plans.size) {
            plans = kept
            player.onMixPlanned()
        }
        if (playlist == null) return
        coroutineScope {
            for ((from, next) in pairs) {
                launch {
                    MixingTransitionChanges.forPair(playlist, from.id, next.id, includeCurrent = true).collectLatest {
                        try {
                            plan(playlist, from, next)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            // The mix still plays. Its start is then set while the song before it plays.
                            Logger.w(TAG, "Planning ${from.id} -> ${next.id} failed", error)
                        }
                    }
                }
            }
        }
    }

    private suspend fun plan(
        playlist: String,
        from: SongItem,
        next: SongItem,
    ) {
        var pair = mixingPair(playlist, from, next)
        if (pair.outgoing == null || pair.incoming == null) {
            analysis.enqueueAndAwait(playlist, listOf(from, next))
            pair = mixingPair(playlist, from, next)
        }
        val startFrame = Automix.startFrame(pair, IOS_CROSSFADE_BRIDGE_SAMPLE_RATE)
        val key = from.id to next.id
        plans = if (startFrame == null) plans - key else plans + (key to Plan(pair, startFrame))
        player.onMixPlanned()
    }

    /** An automatic mix keeps the analyses it was planned from, as later ones could move the end of a song that is playing. */
    private suspend fun mixingPair(
        playlist: String,
        from: SongItem,
        next: SongItem,
    ): MixingPair {
        val saved = database.dao().mixingPair(playlist, from.id, next.id)
        return plans[from.id to next.id]?.pair?.takeIf { saved.spec == null && it.spec == null } ?: saved
    }

    private suspend fun prepare(target: Target) {
        val from = target.from
        val next = target.next
        analysis.enqueueAndAwait(target.origin, listOf(from, next))
        val gains =
            snapshotFlow { Settings.shared.audioNormalization to Settings.shared.loudnessLevel }
                .combine(player.currentPlaybackResource) { _, current ->
                    target.resource.normalizationGain() / current.normalizationGain()
                }.distinctUntilChanged()
        MixingTransitionChanges
            .forPair(
                target.origin,
                from.id,
                next.id,
                includeCurrent = true,
            ).combine(gains) { _, gain -> gain }
            .collectLatest { gain ->
                val transition =
                    Automix.renderForQueue(
                        current = player.currentPlaybackResource.value,
                        next = target.resource,
                        pair = { mixingPair(target.origin, from, next) },
                        outgoingFile = { current -> songs.path(from) { current } },
                        incomingFile = { songs.path(next) { target.resource } },
                        playbackPosition = player.currentPosition,
                        positionMs = player::currentPositionMs,
                        isCurrent = {
                            player.playbackInstance.value?.first == target.playbackInstanceId &&
                                player.preparedNext.value
                                    ?.first
                                    ?.id == next.id && isMixing(from, next)
                        },
                        lead = MIX_LEAD_MS,
                        outputSampleRate = { IOS_CROSSFADE_BRIDGE_SAMPLE_RATE },
                        incomingGain = gain,
                    )
                player.armMix(transition?.let { IosMixTransition(target.playbackInstanceId, next.id, it) })
                if (transition != null) Logger.d(TAG, "Armed ${from.id} -> ${next.id}, blend at ${transition.fadeStartMs}")
            }
    }
}

/** Complete audio files of songs to analyze and blend. Songs the player only streams are copied here once they are loaded. */
@OptIn(ExperimentalForeignApi::class)
internal class IosMixSongs(
    private val storage: IosAudioDownloadManager?,
    private val allowOpusRemux: Boolean,
) {
    private val files = NSFileManager.defaultManager
    private val directory =
        "${NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first()}/metrolist/mix"
    private val lock = Mutex()

    // Newest last.
    private val kept = linkedMapOf<String, String>()

    /** [resource] is only asked for when the song isn't on the device yet. */
    suspend fun path(
        song: SongItem,
        resource: suspend () -> PlaybackResource?,
    ): String? {
        storage?.getCachedPlaybackResource(song, allowOpusRemux)?.let { return localPath(it) }
        return lock.withLock {
            kept.remove(song.id)?.let { path ->
                kept[song.id] = path
                return@withLock path
            }
            val stream = resource() ?: return@withLock null
            localPath(stream)?.let { return@withLock it }
            val cache = storage?.playbackCache ?: return@withLock null
            val capture = withContext(Dispatchers.Main) { cache.acquire(stream) } ?: return@withLock null
            try {
                withContext(Dispatchers.IO) {
                    if (kept.isEmpty()) {
                        val _ = files.removeItemAtPath(directory, error = null)
                        val _ = files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
                    }
                    // AVFoundation picks the container parser from the file extension.
                    val extension = iosAudioFileExtension(if (capture.isRemuxed) "audio/mp4" else stream.mimeType)
                    val path = "$directory/${song.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }}$extension"
                    val _ = files.removeItemAtPath(path, error = null)
                    val _ = capture.copyCompleted(path) { true }
                    kept[song.id] = path
                    while (kept.size > KEPT_MIX_SONGS) kept.remove(kept.keys.first())?.let { files.removeItemAtPath(it, error = null) }
                    path
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { cache.release(capture) }
            }
        }
    }

    private fun localPath(resource: PlaybackResource): String? = NSURL.URLWithString(resource.url)?.takeIf { it.isFileURL() }?.path
}
