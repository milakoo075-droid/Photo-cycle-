package com.example.photocycler

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

enum class Mode(val label: String) {
    IMAGES("Images only"), VIDEOS("Videos & GIFs only"), MIX("Mix of everything")
}

data class Media(val uri: Uri, val isVideo: Boolean)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { App() } }
    }
}

private val PERMS: Array<String> =
    if (Build.VERSION.SDK_INT >= 33)
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

private fun hasPerms(c: Context) = PERMS.all {
    ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED
}

/** Queries MediaStore. GIFs are images by MIME type but count as "videos" in VIDEOS mode. */
private fun loadMedia(c: Context, mode: Mode): List<Media> {
    val out = mutableListOf<Media>()
    c.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.MIME_TYPE),
        null, null, null
    )?.use { q ->
        while (q.moveToNext()) {
            val gif = q.getString(1) == "image/gif"
            if (mode == Mode.MIX || (mode == Mode.IMAGES && !gif) || (mode == Mode.VIDEOS && gif))
                out += Media(
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, q.getLong(0)),
                    false
                )
        }
    }
    if (mode != Mode.IMAGES) {
        c.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Video.Media._ID), null, null, null
        )?.use { q ->
            while (q.moveToNext())
                out += Media(
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, q.getLong(0)),
                    true
                )
        }
    }
    return out
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var seconds by remember { mutableIntStateOf(prefs.getInt("seconds", 5)) }
    var mode by remember { mutableStateOf(Mode.valueOf(prefs.getString("mode", "MIX")!!)) }
    var showSettings by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(hasPerms(ctx)) }
    var media by remember { mutableStateOf<List<Media>>(emptyList()) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasPerms(ctx)
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(PERMS) }
    LaunchedEffect(granted, mode) {
        if (granted) media = withContext(Dispatchers.IO) { loadMedia(ctx, mode) }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            showSettings -> SettingsScreen(
                seconds, mode,
                onSeconds = { seconds = it; prefs.edit().putInt("seconds", it).apply() },
                onMode = { mode = it; prefs.edit().putString("mode", it.name).apply() },
                onBack = { showSettings = false }
            )
            !granted -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Media access is needed to show your content.")
                Button(onClick = { launcher.launch(PERMS) }) { Text("Grant access") }
            }
            media.isEmpty() -> Text("No matching media found.", Modifier.align(Alignment.Center))
            else -> Slideshow(media, seconds)
        }
        if (!showSettings) IconButton(
            onClick = { showSettings = true },
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding()
        ) { Icon(Icons.Default.Settings, "Settings", tint = Color.White.copy(alpha = 0.7f)) }
    }
}

@Composable
fun Slideshow(source: List<Media>, seconds: Int) {
    // Random order on every launch; reshuffled again after each full pass.
    var list by remember(source) { mutableStateOf(source.shuffled()) }
    var index by remember(source) { mutableIntStateOf(0) }

    LaunchedEffect(source, seconds) {
        while (true) {
            delay(seconds * 1000L)
            if (index + 1 >= list.size) { list = list.shuffled(); index = 0 } else index++
        }
    }

    val item = list[index]
    if (item.isVideo) VideoPlayer(item.uri)
    else {
        val ctx = LocalContext.current
        val loader = remember {
            ImageLoader.Builder(ctx).components {
                if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory()) else add(GifDecoder.Factory())
            }.build()
        }
        // Coil decodes to the size of the view, i.e. the device's screen resolution.
        AsyncImage(
            model = item.uri, imageLoader = loader, contentDescription = null,
            contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
fun VideoPlayer(uri: Uri) {
    val ctx = LocalContext.current
    val player = remember(uri) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            prepare(); playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        factory = { PlayerView(it).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            this.player = player
        } },
        update = { it.player = player },
        modifier = Modifier.fillMaxSize()
    )
}

@Composable
fun SettingsScreen(
    seconds: Int, mode: Mode,
    onSeconds: (Int) -> Unit, onMode: (Mode) -> Unit, onBack: () -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Text("Time per item: $seconds s")
        Slider(seconds.toFloat(), { onSeconds(it.toInt()) }, valueRange = 1f..60f)
        Text("Viewing mode")
        Mode.values().forEach { m ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = m == mode, onClick = { onMode(m) })
                Text(m.label)
            }
        }
        Button(onClick = onBack) { Text("Done") }
    }
}
