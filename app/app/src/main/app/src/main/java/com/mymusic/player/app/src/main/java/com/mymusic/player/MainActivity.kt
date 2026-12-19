package com.mymusic.player

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: MusicViewModel by viewModels()
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var granted by mutableStateOf(false)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { checkAudioPermission() }

    private val audioPerm: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun has(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun checkAudioPermission() {
        granted = has(audioPerm)
        if (granted) vm.loadSongs()
    }

    private fun askPermissions() {
        val all = mutableListOf(audioPerm)
        if (Build.VERSION.SDK_INT >= 33) all.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = all.filter { !has(it) }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ---- ক্র্যাশ লগার: ক্র্যাশ হলে পরের বার এরর পর্দায় দেখাবে ----
        val crashPrefs = getSharedPreferences("crash", MODE_PRIVATE)
        val lastCrash = crashPrefs.getString("log", null)
        if (lastCrash != null) {
            crashPrefs.edit().remove("log").apply()
            val tv = android.widget.TextView(this)
            tv.text = lastCrash
            tv.textSize = 11f
            tv.setPadding(24, 48, 24, 24)
            val sv = android.widget.ScrollView(this)
            sv.addView(tv)
            setContentView(sv)
            return
        }
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            crashPrefs.edit().putString("log", android.util.Log.getStackTraceString(e)).commit()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        // ---- ক্র্যাশ লগার শেষ ----

        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        setContent { AppRoot(vm, granted) { askPermissions() } }
        checkAudioPermission()
        askPermissions()
    }

    override fun onDestroy() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

fun fmt(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun AppRoot(vm: MusicViewModel, granted: Boolean, onAsk: () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(Modifier.fillMaxSize()) { MainScreen(vm, granted, onAsk) }
    }
}

@Composable
fun MainScreen(vm: MusicViewModel, granted: Boolean, onAsk: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var openPlaylist by remember { mutableStateOf<String?>(null) }
    var addFor by remember { mutableStateOf<Song?>(null) }
    var showSleep by remember { mutableStateOf(false) }
    val labels = listOf("গান", "প্লেলিস্ট", "ইকুয়ালাইজার")
    val icons = listOf("🎵", "📃", "🎚")

    Scaffold(bottomBar = {
        Column {
            if (vm.currentItem != null) PlayerPanel(vm) { showSleep = true }
            NavigationBar {
                labels.forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i; openPlaylist = null },
                        icon = { Text(icons[i]) },
                        label = { Text(label) }
                    )
                }
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            if (!granted) {
                PermissionView(onAsk)
            } else {
                when (tab) {
                    0 -> SongsTab(vm) { addFor = it }
                    1 -> PlaylistsTab(vm, openPlaylist) { openPlaylist = it }
                    else -> EqualizerTab()
                }
            }
        }
    }
    addFor?.let { AddToPlaylistDialog(vm, it) { addFor = null } }
    if (showSleep) SleepDialog { showSleep = false }
}

@Composable
fun PermissionView(onAsk: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("ফোনের গান দেখাতে অডিও ফাইলে অ্যাক্সেসের অনুমতি লাগবে।", textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Button(onAsk) { Text("অনুমতি দিন") }
    }
}

@Composable
fun SongRow(
    song: Song,
    playing: Boolean,
    actionLabel: String,
    onClick: () -> Unit,
    onAction: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                song.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (playing) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (playing) FontWeight.Bold else FontWeight.Normal
            )
            Text(
                "${song.artist} • ${fmt(song.durationMs)}",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(onAction) { Text(actionLabel) }
    }
}

@Composable
fun SongsTab(vm: MusicViewModel, onAdd: (Song) -> Unit) {
    val list = vm.filtered()
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.query = it },
            singleLine = true,
            placeholder = { Text("গান খুঁজুন…") },
            modifier = Modifier.fillMaxWidth().padding(12.dp)
        )
        if (list.isEmpty()) Text("কোনো গান পাওয়া যায়নি", Modifier.padding(16.dp))
        LazyColumn {
            itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                SongRow(s, vm.currentItem?.mediaId == s.id.toString(), "⋮",
                    { vm.play(list, i) }) { onAdd(s) }
            }
        }
    }
}

@Composable
fun PlaylistsTab(vm: MusicViewModel, open: String?, onOpen: (String?) -> Unit) {
    var creating by remember { mutableStateOf(false) }
    if (open != null && vm.playlists.containsKey(open)) {
        val list = vm.playlistSongs(open)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ onOpen(null) }) { Text("← পেছনে") }
                Text(open, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                TextButton({ vm.deletePlaylist(open); onOpen(null) }) { Text("মুছুন") }
            }
            if (list.isEmpty()) {
                Text("এই প্লেলিস্টে এখনো গান নেই। গানের তালিকায় ⋮ চেপে যোগ করুন।", Modifier.padding(16.dp))
            }
            LazyColumn {
                itemsIndexed(list, key = { _, s -> s.id }) { i, s ->
                    SongRow(s, vm.currentItem?.mediaId == s.id.toString(), "✕",
                        { vm.play(list, i) }) { vm.removeFromPlaylist(open, s.id) }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Button({ creating = true }, Modifier.padding(12.dp)) { Text("＋ নতুন প্লেলিস্ট") }
            LazyColumn {
                items(vm.playlists.keys.toList()) { name ->
                    Row(Modifier.fillMaxWidth().clickable { onOpen(name) }.padding(16.dp)) {
                        Text(name, Modifier.weight(1f))
                        Text("${vm.playlists[name]?.size ?: 0} গান")
                    }
                }
            }
        }
    }
    if (creating) {
        NameDialog("নতুন প্লেলিস্ট", { creating = false }) {
            vm.createPlaylist(it)
            creating = false
        }
    }
}

@Composable
fun NameDialog(title: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("নাম") })
        },
        confirmButton = { TextButton({ onOk(text) }) { Text("ঠিক আছে") } },
        dismissButton = { TextButton(onDismiss) { Text("বাতিল") } }
    )
}

@Composable
fun AddToPlaylistDialog(vm: MusicViewModel, song: Song, onDismiss: () -> Unit) {
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("প্লেলিস্টে যোগ করুন") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.playlists.keys.forEach { name ->
                    TextButton({ vm.addToPlaylist(name, song.id); onDismiss() }) { Text(name) }
                }
                OutlinedTextField(
                    newName, { newName = it }, singleLine = true,
                    placeholder = { Text("নতুন প্লেলিস্টের নাম") }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    vm.createPlaylist(newName)
                    vm.addToPlaylist(newName.trim(), song.id)
                    onDismiss()
                },
                enabled = newName.isNotBlank()
            ) { Text("তৈরি করে যোগ করুন") }
        },
        dismissButton = { TextButton(onDismiss) { Text("বাতিল") } }
    )
}

@Composable
fun EqualizerTab() {
    val freqs = AppPlayer.eqFreqs
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ইকুয়ালাইজার", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Switch(AppPlayer.eqEnabled, { AppPlayer.setEqEnabled(it) })
        }
        Spacer(Modifier.height(8.dp))
        if (freqs.isEmpty()) {
            Text("এই ফোনে ইকুয়ালাইজার চালু করা যায়নি। একটা গান চালিয়ে আবার দেখুন।")
        } else {
            freqs.forEachIndexed { i, hz ->
                val level = AppPlayer.eqLevels.getOrElse(i) { 0 }
                val name = if (hz >= 1000) "%.1f kHz".format(hz / 1000f) else "$hz Hz"
                Text("$name   (${level / 100} dB)")
                Slider(
                    value = level.toFloat(),
                    onValueChange = { AppPlayer.setEqLevel(i, it.toInt()) },
                    valueRange = AppPlayer.eqMin.toFloat()..AppPlayer.eqMax.toFloat()
                )
            }
            OutlinedButton({ AppPlayer.resetEq() }) { Text("রিসেট") }
        }
    }
}

@Composable
fun CtrlButton(label: String, active: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick,
        Modifier.background(
            if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            CircleShape
        )
    ) { Text(label, fontSize = 20.sp) }
}

@Composable
fun PlayerPanel(vm: MusicViewModel, onSleep: () -> Unit) {
    val player = vm.player
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var remaining by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            if (!dragging) {
                pos = player.currentPosition
                dur = player.duration.coerceAtLeast(0L)
            }
            delay(500)
        }
    }

    val end = AppPlayer.sleepEndAt
    LaunchedEffect(end) {
        while (end > 0L) {
            remaining = (end - SystemClock.uptimeMillis()).coerceAtLeast(0L)
            delay(1000)
        }
        remaining = 0L
    }

    val maxDur = maxOf(dur, 1L).toFloat()
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                vm.currentItem?.mediaMetadata?.title?.toString() ?: "",
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold
            )
            Text(
                vm.currentItem?.mediaMetadata?.artist?.toString() ?: "",
                style = MaterialTheme.typography.bodySmall, maxLines = 1
            )
            Slider(
                value = pos.toFloat().coerceIn(0f, maxDur),
                onValueChange = { pos = it.toLong(); dragging = true },
                onValueChangeFinished = { player.seekTo(pos); dragging = false },
                valueRange = 0f..maxDur
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmt(pos), style = MaterialTheme.typography.bodySmall)
                Text(fmt(dur), style = MaterialTheme.typography.bodySmall)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CtrlButton("🔀", vm.shuffle) { vm.toggleShuffle() }
                CtrlButton("⏮", false) { player.seekToPrevious() }
                FilledIconButton(onClick = { vm.togglePlay() }) {
                    Text(if (vm.isPlaying) "⏸" else "▶", fontSize = 20.sp)
                }
                CtrlButton("⏭", false) { player.seekToNext() }
                CtrlButton(
                    if (vm.repeatMode == Player.REPEAT_MODE_ONE) "🔂" else "🔁",
                    vm.repeatMode != Player.REPEAT_MODE_OFF
                ) { vm.cycleRepeat() }
            }
            TextButton(onSleep) {
                Text(if (remaining > 0L) "😴 ${fmt(remaining)}" else "😴 স্লিপ টাইমার")
            }
        }
    }
}

@Composable
fun SleepDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("স্লিপ টাইমার") },
        text = {
            Column {
                listOf(10, 15, 30, 45, 60, 90).forEach { m ->
                    TextButton({ AppPlayer.startSleepTimer(m); onDismiss() }) { Text("$m মিনিট") }
                }
            }
        },
        confirmButton = {
            if (AppPlayer.sleepEndAt > 0L) {
                TextButton({ AppPlayer.cancelSleepTimer(); onDismiss() }) { Text("টাইমার বন্ধ করুন") }
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("বাতিল") } }
    )
}
