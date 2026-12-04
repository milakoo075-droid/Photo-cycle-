package com.example.photocycler

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.request.ImageRequest
import coil.decode.VideoFrameDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Mode(val emoji: String, val title: String, val subtitle: String, val c1: Long, val c2: Long) {
    PHOTOS("🖼", "Фото", "Только фотографии, без GIF", 0xFF7F5AF0, 0xFF2D6CDF),
    VIDEOS("🎬", "Видео", "Видео и GIF · без таймера", 0xFFE5446D, 0xFFFF8E3C),
    MIX("✨", "Микс", "Фото, видео и GIF вперемешку", 0xFF12A594, 0xFF4CAF50)
}

enum class Fx(val label: String) { FADE("Плавное"), SLIDE("Сдвиг"), ZOOM("Зум"), CUT("Без эффекта") }
enum class Kind { PHOTO, GIF, VIDEO }
data class Media(val uri: Uri, val kind: Kind)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                CompositionLocalProvider(LocalContentColor provides Color.White) { App() }
            }
        }
    }
}

private val PERMS: Array<String> = when {
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
}

private fun hasPerms(c: Context) = PERMS.all {
    ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED
}

private fun loadMedia(c: Context, mode: Mode): List<Media> {
    val out = mutableListOf<Media>()
    val imgs = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    c.contentResolver.query(
        imgs, arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.MIME_TYPE), null, null, null
    )?.use { q ->
        while (q.moveToNext()) {
            val gif = q.getString(1) == "image/gif"
            val uri = ContentUris.withAppendedId(imgs, q.getLong(0))
            if (gif && mode != Mode.PHOTOS) {
                out.add(Media(uri, Kind.GIF))
            } else if (!gif && mode != Mode.VIDEOS) {
                out.add(Media(uri, Kind.PHOTO))
            }
        }
    }
    if (mode != Mode.PHOTOS) {
        val vids = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        c.contentResolver.query(vids, arrayOf(MediaStore.Video.Media._ID), null, null, null)?.use { q ->
            while (q.moveToNext()) out.add(Media(ContentUris.withAppendedId(vids, q.getLong(0)), Kind.VIDEO))
        }
    }
    return out
}

private fun spec(fx: Fx): ContentTransform = when (fx) {
    Fx.FADE -> fadeIn(tween(800)) togetherWith fadeOut(tween(800))
    Fx.SLIDE -> (slideInHorizontally(tween(600)) { it } + fadeIn(tween(600))) togetherWith
        (slideOutHorizontally(tween(600)) { -it / 3 } + fadeOut(tween(600)))
    Fx.ZOOM -> (scaleIn(tween(700), initialScale = 0.85f) + fadeIn(tween(700))) togetherWith
        (scaleOut(tween(700), targetScale = 1.12f) + fadeOut(tween(700)))
    Fx.CUT -> EnterTransition.None togetherWith ExitTransition.None
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var mode by remember { mutableStateOf(runCatching { Mode.valueOf(prefs.getString("mode", "MIX")!!) }.getOrDefault(Mode.MIX)) }
    var fx by remember { mutableStateOf(runCatching { Fx.valueOf(prefs.getString("fx", "FADE")!!) }.getOrDefault(Fx.FADE)) }
    var seconds by remember { mutableIntStateOf(prefs.getInt("seconds", 5)) }
    var playing by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var media by remember { mutableStateOf<List<Media>>(emptyList()) }

    val loader = remember {
        ImageLoader.Builder(ctx).components {
            if (Build.VERSION.SDK_INT >= 28) add(ImageDecoderDecoder.Factory()) else add(GifDecoder.Factory())
            add(VideoFrameDecoder.Factory())
        }.build()
    }

    fun load() {
        loading = true; message = null
        scope.launch {
            val list = withContext(Dispatchers.IO) { loadMedia(ctx, mode) }
            loading = false
            if (list.isEmpty()) message = "Подходящих файлов не найдено" else { media = list; playing = true }
        }
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPerms(ctx)) load() else message = "Нужен доступ к фото и видео"
    }
    fun start() { if (hasPerms(ctx)) load() else permLauncher.launch(PERMS) }

    BackHandler(enabled = playing) { playing = false }

    Crossfade(targetState = playing, label = "screen") { p ->
        if (p) Player(media, mode, seconds, fx, loader) { playing = false }
        else MenuScreen(
            mode, seconds, fx, loading, message,
            onMode = { mode = it; prefs.edit().putString("mode", it.name).apply() },
            onSeconds = { seconds = it; prefs.edit().putInt("seconds", it).apply() },
            onFx = { fx = it; prefs.edit().putString("fx", it.name).apply() },
            onStart = { start() }
        )
    }
}

@Composable
fun MenuScreen(
    mode: Mode, seconds: Int, fx: Fx, loading: Boolean, message: String?,
    onMode: (Mode) -> Unit, onSeconds: (Int) -> Unit, onFx: (Fx) -> Unit, onStart: () -> Unit
) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF1B1035), Color(0xFF0B0B14))))) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .statusBarsPadding().navigationBarsPadding().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Photo Cycler", fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text("Что смотрим сейчас?", color = Color.White.copy(alpha = 0.7f))
            Mode.values().forEach { m -> ModeCard(m, m == mode) { onMode(m) } }
            Spacer(Modifier.height(4.dp))
            Text(
                if (mode == Mode.VIDEOS) "Таймер выключен: видео играют до конца" else "Время на один кадр: $seconds с",
                fontWeight = FontWeight.SemiBold
            )
            Slider(seconds.toFloat(), { onSeconds(it.toInt()) }, enabled = mode != Mode.VIDEOS, valueRange = 1f..60f)
            Text("Переход между файлами", fontWeight = FontWeight.SemiBold)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Fx.values().forEach { f ->
                    FilterChip(selected = f == fx, onClick = { onFx(f) }, label = { Text(f.label) })
                }
            }
            message?.let { Text(it, color = Color(0xFFFF8A80)) }
            Button(
                onClick = onStart, enabled = !loading,
                modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(18.dp)
            ) {
                if (loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Text("Старт", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun ModeCard(m: Mode, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier.fillMaxWidth().alpha(if (selected) 1f else 0.5f).clip(shape)
            .background(Brush.linearGradient(listOf(Color(m.c1), Color(m.c2))))
            .then(if (selected) Modifier.border(3.dp, Color.White, shape) else Modifier)
            .clickable(onClick = onClick).padding(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(m.emoji, fontSize = 36.sp)
        Spacer(Modifier.width(16.dp))
        Column {
            Text(m.title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(m.subtitle, fontSize = 14.sp, color = Color.White.copy(alpha = 0.85f))
        }
    }
}

@Composable
fun Player(source: List<Media>, mode: Mode, seconds: Int, fx: Fx, loader: ImageLoader, onExit: () -> Unit) {
    val ctx = LocalContext.current
    var list by remember { mutableStateOf(source.shuffled()) }
    var index by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var sound by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Media?>(null) }
    val item = list.getOrNull(index)

    fun advance() {
        tick++
        if (index + 1 >= list.size) { list = list.shuffled(); index = 0 } else index++
    }
    fun remove(m: Media) {
        val rest = list.filterNot { it.uri == m.uri }
        if (rest.isEmpty()) { onExit(); return }
        list = rest
        if (index >= rest.size) index = 0
        tick++
    }

    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val m = pending; pending = null
        if (r.resultCode == Activity.RESULT_OK && m != null) {
            if (Build.VERSION.SDK_INT == 29) runCatching { ctx.contentResolver.delete(m.uri, null, null) }
            remove(m)
        }
    }
    fun delete(m: Media) {
        pending = m
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val pi = MediaStore.createDeleteRequest(ctx.contentResolver, listOf(m.uri))
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } else {
                ctx.contentResolver.delete(m.uri, null, null)
                pending = null
                remove(m)
            }
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) {
                deleteLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
            } else pending = null
        }
    }

    // Фото и GIF листаются по таймеру. Видео играет до конца. В режиме «Видео» GIF показывается 8 с.
    LaunchedEffect(item, tick, seconds, mode) {
        when {
            item == null || item.kind == Kind.VIDEO -> Unit
            mode == Mode.VIDEOS -> { delay(8000); advance() }
            else -> { delay(seconds * 1000L); advance() }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { advance() } }
    ) {
        if (item != null) {
            AnimatedContent(
                targetState = item, modifier = Modifier.fillMaxSize(),
                transitionSpec = { spec(fx) }, label = "media"
            ) { m ->
                MediaView(m, loader, sound) { if (list.getOrNull(index) == m) advance() }
            }
        }
        IconButton(
            onClick = onExit,
            modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp)
        ) { Icon(Icons.Default.Close, "Выйти", tint = Color.White) }
        if (item?.kind == Kind.VIDEO) {
            IconButton(
                onClick = { sound = !sound },
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp)
            ) { Text(if (sound) "🔊" else "🔇", fontSize = 22.sp) }
        }
        Button(
            onClick = { item?.let { delete(it) } },
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 20.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xCCB3261E), contentColor = Color.White),
            shape = RoundedCornerShape(50)
        ) {
            Icon(Icons.Default.Delete, null)
            Spacer(Modifier.width(8.dp))
            Text("Удалить")
        }
    }
}

@Composable
fun MediaView(m: Media, loader: ImageLoader, sound: Boolean, onEnded: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        // Размытая подложка: крошечная копия кадра, растянутая на весь экран.
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).data(m.uri).size(96).build(),
            imageLoader = loader, contentDescription = null, contentScale = ContentScale.Crop,
            alpha = 0.6f,
            modifier = Modifier.fillMaxSize().blur(32.dp, BlurredEdgeTreatment.Unbounded)
        )
        if (m.kind == Kind.VIDEO) VideoPlayer(m.uri, sound, onEnded)
        else AsyncImage(
            model = m.uri, imageLoader = loader, contentDescription = null,
            contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
fun VideoPlayer(uri: Uri, sound: Boolean, onEnded: () -> Unit) {
    val ctx = LocalContext.current
    val onEndedNow by rememberUpdatedState(onEnded)
    val exo = remember(uri) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) onEndedNow()
                }
                override fun onPlayerError(error: PlaybackException) { onEndedNow() }
            })
            prepare(); playWhenReady = true
        }
    }
    LaunchedEffect(sound, exo) { exo.volume = if (sound) 1f else 0f }
    DisposableEffect(exo) { onDispose { exo.release() } }
    AndroidView(
        factory = { PlayerView(it).apply { useController = false; this.player = exo } },
        update = { it.player = exo },
        modifier = Modifier.fillMaxSize()
    )
}
