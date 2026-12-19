package com.mymusic.player

import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val uri: Uri
) {
    fun toMediaItem(): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setArtist(artist).build()
        )
        .build()
}

/** একটাই প্লেয়ার, সার্ভিস আর স্ক্রিন দুজনেই এটা ব্যবহার করে। ইকুয়ালাইজার আর স্লিপ টাইমারও এখানে। */
object AppPlayer {
    private var player: ExoPlayer? = null
    private lateinit var appContext: Context
    private val handler = Handler(Looper.getMainLooper())
    private var equalizer: Equalizer? = null

    var sleepEndAt by mutableLongStateOf(0L)
    var eqEnabled by mutableStateOf(false)
    var eqLevels by mutableStateOf<List<Int>>(emptyList())
    var eqFreqs by mutableStateOf<List<Int>>(emptyList())
    var eqMin by mutableIntStateOf(-1500)
    var eqMax by mutableIntStateOf(1500)

    private val prefs get() = appContext.getSharedPreferences("eq", Context.MODE_PRIVATE)

    fun get(context: Context): ExoPlayer {
        player?.let { return it }
        appContext = context.applicationContext
        val p = ExoPlayer.Builder(appContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        p.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                setupEqualizer(audioSessionId)
            }
        })
        player = p
        setupEqualizer(p.audioSessionId)
        return p
    }

    private fun setupEqualizer(sessionId: Int) {
        try {
            equalizer?.release()
            equalizer = null
            if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
            val e = Equalizer(0, sessionId)
            val n = e.numberOfBands.toInt()
            eqMin = e.bandLevelRange[0].toInt()
            eqMax = e.bandLevelRange[1].toInt()
            eqFreqs = List(n) { e.getCenterFreq(it.toShort()) / 1000 }
            val saved = (prefs.getString("levels", "") ?: "")
                .split(",").mapNotNull { it.toIntOrNull() }
            eqLevels = List(n) { saved.getOrNull(it) ?: 0 }
            eqEnabled = prefs.getBoolean("enabled", false)
            for (i in 0 until n) {
                e.setBandLevel(i.toShort(), eqLevels[i].coerceIn(eqMin, eqMax).toShort())
            }
            e.enabled = eqEnabled
            equalizer = e
        } catch (t: Throwable) {
            equalizer = null
        }
    }

    fun setEqLevel(band: Int, level: Int) {
        eqLevels = eqLevels.toMutableList().also { it[band] = level }
        try {
            equalizer?.setBandLevel(band.toShort(), level.toShort())
        } catch (t: Throwable) {
        }
        prefs.edit().putString("levels", eqLevels.joinToString(",")).apply()
    }

    fun setEqEnabled(on: Boolean) {
        eqEnabled = on
        try {
            equalizer?.enabled = on
        } catch (t: Throwable) {
        }
        prefs.edit().putBoolean("enabled", on).apply()
    }

    fun resetEq() {
        eqLevels.indices.forEach { setEqLevel(it, 0) }
    }

    private val sleepRunnable = Runnable {
        player?.pause()
        sleepEndAt = 0L
    }

    fun startSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        val ms = minutes * 60_000L
        sleepEndAt = SystemClock.uptimeMillis() + ms
        handler.postDelayed(sleepRunnable, ms)
    }

    fun cancelSleepTimer() {
        handler.removeCallbacks(sleepRunnable)
        sleepEndAt = 0L
    }
}

/** ব্যাকগ্রাউন্ডে গান চালানো আর নোটিফিকেশন কন্ট্রোল। */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaSession.Builder(this, AppPlayer.get(this)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }
}

object MusicRepository {
    fun load(context: Context): List<Song> {
        val list = ArrayList<Song>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.DURATION} >= 30000 AND " +
            "${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND " +
            "${MediaStore.Audio.Media.IS_ALARM} = 0 AND " +
            "${MediaStore.Audio.Media.IS_NOTIFICATION} = 0"
        context.contentResolver.query(
            collection, projection, selection, null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val artist = c.getString(artistCol)?.takeIf { it != "<unknown>" } ?: "অজানা শিল্পী"
                list.add(
                    Song(
                        id,
                        c.getString(titleCol) ?: "Unknown",
                        artist,
                        c.getLong(durCol),
                        ContentUris.withAppendedId(collection, id)
                    )
                )
            }
        }
        return list
    }
}

class PlaylistStore(context: Context) {
    private val prefs = context.getSharedPreferences("playlists", Context.MODE_PRIVATE)

    fun load(): Map<String, List<Long>> {
        val obj = JSONObject(prefs.getString("data", "{}") ?: "{}")
        val out = linkedMapOf<String, List<Long>>()
        obj.keys().forEach { name ->
            val arr = obj.getJSONArray(name)
            out[name] = List(arr.length()) { arr.getLong(it) }
        }
        return out
    }

    fun save(map: Map<String, List<Long>>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, JSONArray(v)) }
        prefs.edit().putString("data", obj.toString()).apply()
    }
}

class MusicViewModel(app: Application) : AndroidViewModel(app) {
    val player: ExoPlayer = AppPlayer.get(app)
    private val store = PlaylistStore(app)

    var songs by mutableStateOf<List<Song>>(emptyList())
        private set
    var query by mutableStateOf("")
    var currentItem by mutableStateOf<MediaItem?>(player.currentMediaItem)
        private set
    var isPlaying by mutableStateOf(player.isPlaying)
        private set
    var shuffle by mutableStateOf(player.shuffleModeEnabled)
        private set
    var repeatMode by mutableIntStateOf(player.repeatMode)
        private set
    var playlists by mutableStateOf(store.load())
        private set

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            currentItem = mediaItem
        }

        override fun onShuffleModeEnabledChanged(enabled: Boolean) {
            shuffle = enabled
        }

        override fun onRepeatModeChanged(mode: Int) {
            repeatMode = mode
        }
    }

    init {
        player.addListener(listener)
    }

    override fun onCleared() {
        player.removeListener(listener)
    }

    fun loadSongs() {
        viewModelScope.launch {
            songs = withContext(Dispatchers.IO) {
                MusicRepository.load(getApplication<Application>())
            }
        }
    }

    fun filtered(): List<Song> {
        val q = query.trim()
        return if (q.isEmpty()) songs
        else songs.filter { it.title.contains(q, true) || it.artist.contains(q, true) }
    }

    fun play(list: List<Song>, index: Int) {
        player.setMediaItems(list.map { it.toMediaItem() }, index, 0L)
        player.prepare()
        player.play()
    }

    fun togglePlay() {
        if (player.isPlaying) player.pause() else player.play()
    }

    fun toggleShuffle() {
        player.shuffleModeEnabled = !player.shuffleModeEnabled
    }

    fun cycleRepeat() {
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    private fun commit(m: Map<String, List<Long>>) {
        playlists = m
        store.save(m)
    }

    fun createPlaylist(name: String) {
        val n = name.trim()
        if (n.isEmpty() || playlists.containsKey(n)) return
        commit(playlists + (n to emptyList<Long>()))
    }

    fun addToPlaylist(name: String, songId: Long) {
        val cur = playlists[name] ?: return
        if (songId in cur) return
        commit(playlists + (name to (cur + songId)))
    }

    fun removeFromPlaylist(name: String, songId: Long) {
        val cur = playlists[name] ?: return
        commit(playlists + (name to cur.filter { it != songId }))
    }

    fun deletePlaylist(name: String) {
        commit(playlists - name)
    }

    fun playlistSongs(name: String): List<Song> {
        val ids = playlists[name] ?: return emptyList()
        val byId = songs.associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }
}
