package com.aqualunatic.player

import android.Manifest
import android.content.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.*
import dev.chrisbanes.haze.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.provider.MediaStore.Audio.Media
import androidx.compose.foundation.text.selection.SelectionContainer

// ---------- data ----------
data class Song(val uri: Uri, val title: String, val artist: String, val album: String)

fun loadSongs(c: Context): List<Song> {
    val out = mutableListOf<Song>()
    val uri = Media.EXTERNAL_CONTENT_URI
    c.contentResolver.query(
        uri,
        arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.ALBUM),
        "${Media.IS_MUSIC}!=0", null, "${Media.TITLE} COLLATE NOCASE"
    )?.use { q ->
        while (q.moveToNext()) out += Song(
            ContentUris.withAppendedId(uri, q.getLong(0)),
            q.getString(1) ?: "", q.getString(2) ?: "", q.getString(3) ?: ""
        )
    }
    return out
}

fun Song.item(): MediaItem = MediaItem.Builder().setUri(uri).setMediaId(uri.toString())
    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(artist).setAlbumTitle(album).build()).build()

fun playAll(items: List<MediaItem>, i: Int) {
    val p = Audio.player
    p.setMediaItems(items, i, 0); p.prepare(); p.play()
}

class Cfg(private val sp: SharedPreferences) {
    var theme by mutableIntStateOf(sp.getInt("theme", 0))      // 0 system 1 light 2 dark
    var glass by mutableIntStateOf(sp.getInt("glass", 1))      // 0..2
    var accent by mutableIntStateOf(sp.getInt("accent", 0xFFFF2D55.toInt()))
    var repeat by mutableIntStateOf(sp.getInt("repeat", 0))    // 0 off 1 all 2 one
    var shuffle by mutableStateOf(sp.getBoolean("shuffle", false))
    fun save() {
        sp.edit().putInt("theme", theme).putInt("glass", glass).putInt("accent", accent)
            .putInt("repeat", repeat).putBoolean("shuffle", shuffle).apply()
        val p = Audio.player
        p.repeatMode = when (repeat) { 1 -> Player.REPEAT_MODE_ALL; 2 -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
        p.shuffleModeEnabled = shuffle
    }
}

class Lists(private val sp: SharedPreferences) {
    val m = mutableStateMapOf<String, List<Song>>()
    init {
        runCatching {
            val o = JSONObject(sp.getString("pl", "{}")!!)
            o.keys().forEach { k ->
                val a = o.getJSONArray(k)
                m[k] = List(a.length()) { val s = a.getString(it).split("\t"); Song(Uri.parse(s[0]), s[1], s.getOrElse(2) { "" }, "") }
            }
        }
    }
    fun add(name: String, l: List<Song>) {
        val old = m[name] ?: emptyList()
        m[name] = old + l.filter { x -> old.none { it.uri == x.uri } }
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k, JSONArray(v.map { "${it.uri}\t${it.title}\t${it.artist}" })) }
        sp.edit().putString("pl", o.toString()).apply()
    }
}

class PState {
    var item by mutableStateOf<MediaItem?>(null)
    var playing by mutableStateOf(false)
    var pos by mutableLongStateOf(0L)
    var dur by mutableLongStateOf(1L)
    var queue by mutableStateOf(listOf<MediaItem>())
}

enum class Screen { Queue, Playlists, Artists, Albums, Explorer, Settings }

// ---------- activity ----------
class MainActivity : ComponentActivity() {
    val songs = mutableStateOf(listOf<Song>())
    val folder = mutableStateOf(listOf<Song>())
    val folderName = mutableStateOf("")
    lateinit var cfg: Cfg
    lateinit var lists: Lists

    private val perm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        songs.value = loadSongs(this)
    }
    val pick = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        u ?: return@registerForActivityResult
        contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val d = DocumentFile.fromTreeUri(this, u)
        folderName.value = d?.name ?: "Folder"
        folder.value = d?.listFiles()?.filter { it.type?.startsWith("audio") == true }
            ?.map { Song(it.uri, it.name?.substringBeforeLast('.') ?: "", "", "") } ?: emptyList()
    }

    override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val sp = getSharedPreferences("aq", 0)
    val crash = sp.getString("crash", null)
    if (crash != null) {
        setContent {
            Column(Modifier.fillMaxSize().systemBarsPadding()
                .verticalScroll(rememberScrollState()).padding(16.dp)) {
                Button({ sp.edit().remove("crash").commit(); recreate() }) {
                    Text("Очистить и запустить снова")
                }
                SelectionContainer { Text(crash, fontSize = 11.sp) }
            }
        }
        return
    }
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
        sp.edit().putString("crash", android.util.Log.getStackTraceString(e)).commit()
        android.os.Process.killProcess(android.os.Process.myPid())
    }
    enableEdgeToEdge()
    Audio.init(applicationContext)
    startService(Intent(this, PlayerService::class.java))
    cfg = Cfg(sp); lists = Lists(sp); cfg.save()
    perm.launch(if (Build.VERSION.SDK_INT >= 33)
        arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
    setContent { App(this) }
}

// ---------- helpers ----------
@Composable fun Modifier.tap(f: () -> Unit): Modifier =
    clickable(remember { MutableInteractionSource() }, null) { f() }

fun Modifier.glass(hz: HazeState, shape: Shape, cfg: Cfg, dark: Boolean): Modifier {
    val blur = listOf(10.dp, 22.dp, 40.dp)[cfg.glass]
    val a = listOf(.08f, .22f, .42f)[cfg.glass]
    val tint = if (dark) Color(0xFF1C1C1E).copy(a + .1f) else Color.White.copy((a + .25f).coerceAtMost(.9f))
    return this.clip(shape)
        .hazeEffect(hz) { blurRadius = blur; tints = listOf(HazeTint(tint)); noiseFactor = 0.02f }
        .border(.8.dp, Brush.linearGradient(listOf(
            Color.White.copy(if (dark) .35f else .9f), Color.White.copy(.04f),
            Color.White.copy(if (dark) .2f else .6f))), shape)
}

@Composable fun rememberArt(uri: Uri?, px: Int): Bitmap? {
    val c = LocalContext.current
    return produceState<Bitmap?>(null, uri, px) {
        value = withContext(Dispatchers.IO) {
            runCatching { c.contentResolver.loadThumbnail(uri!!, Size(px, px), null) }.getOrNull()
        }
    }.value
}

fun bottomColor(b: Bitmap): Color {
    var r = 0L; var g = 0L; var bl = 0L; var n = 0
    for (k in 0 until 4) for (x in 0 until b.width) {
        val p = b.getPixel(x, b.height - 1 - k)
        r += (p shr 16) and 255; g += (p shr 8) and 255; bl += p and 255; n++
    }
    val c = Color((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
    return if (c.luminance() > .6f) lerp(c, Color.Black, .35f) else c
}

fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

@Composable fun Art(uri: Uri?, size: Dp, radius: Dp = 10.dp) {
    val bmp = rememberArt(uri, 160)
    Box(Modifier.size(size).clip(RoundedCornerShape(radius)).background(LocalContentColor.current.copy(.1f)),
        Alignment.Center) {
        if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Rounded.MusicNote, null, Modifier.size(size / 2), tint = LocalContentColor.current.copy(.5f))
    }
}

@Composable fun Title(s: String) =
    Text(s, fontSize = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

@Composable fun Row2(title: String, sub: String, uri: Uri?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onClick() }.padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Art(uri, 52.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            if (sub.isNotBlank()) Text(sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = LocalContentColor.current.copy(.6f))
        }
    }
}

@Composable fun Seg(o: List<String>, sel: Int, acc: Color, f: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(LocalContentColor.current.copy(.08f)).padding(4.dp)) {
        o.forEachIndexed { i, s ->
            val on = i == sel
            Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .background(animateColorAsState(if (on) acc else Color.Transparent, tween(250)).value)
                .tap { f(i) }.padding(vertical = 10.dp), Alignment.Center) {
                Text(s, fontSize = 13.sp, color = if (on) Color.White else LocalContentColor.current)
            }
        }
    }
}

// ---------- app ----------
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun App(a: MainActivity) {
    val cfg = a.cfg
    val dark = when (cfg.theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val acc = Color(cfg.accent)
    val fg = if (dark) Color.White else Color.Black
    val base = if (dark) Color(0xFF0B0B0F) else Color(0xFFF2F2F7)
    val st = remember { PState() }
    val hz = remember { HazeState() }
    val p = Audio.player
    val songs by a.songs

    DisposableEffect(Unit) {
        val l = object : Player.Listener {
            override fun onEvents(pl: Player, e: Player.Events) {
                st.item = pl.currentMediaItem; st.playing = pl.isPlaying
                st.dur = pl.duration.coerceAtLeast(1)
                st.queue = List(pl.mediaItemCount) { pl.getMediaItemAt(it) }
            }
        }
        p.addListener(l); onDispose { p.removeListener(l) }
    }
    LaunchedEffect(Unit) { while (true) { st.pos = p.currentPosition; delay(500) } }

    var screen by remember { mutableStateOf(Screen.Queue) }
    var search by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var prog by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    var last by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val npVisible by remember { derivedStateOf { prog > 0f } }

    fun settle(t: Float) {
        job?.cancel()
        job = scope.launch {
            animate(initialValue = prog, targetValue = t,
                animationSpec = spring(dampingRatio = .85f, stiffness = 320f)) { v, _ -> prog = v }
        }
    }
    BackHandler(prog > .5f || screen != Screen.Queue || search) {
        when { prog > .5f -> settle(0f); search -> { search = false; q = "" }; else -> screen = Screen.Queue }
    }

    MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = acc) else lightColorScheme(primary = acc)) {
        CompositionLocalProvider(LocalContentColor provides fg) {
            BoxWithConstraints(Modifier.fillMaxSize().background(base)) {
                val H = constraints.maxHeight.toFloat()
                val dragMod = Modifier.pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { job?.cancel() },
                        onDragEnd = { settle(if (last < -3f) 1f else if (last > 3f) 0f else Math.round(prog).toFloat()) },
                        onDragCancel = { settle(Math.round(prog).toFloat()) }
                    ) { c, dy -> prog = (prog - dy / H).coerceIn(0f, 1f); last = dy; c.consume() }
                }
                val play: (List<Song>, Int) -> Unit = { l, i -> playAll(l.map { it.item() }, i) }

                // ----- content (blur source) -----
                Box(Modifier.fillMaxSize().hazeSource(hz)
                    .drawBehind {
                        drawRect(Brush.radialGradient(listOf(acc.copy(.38f), Color.Transparent),
                            Offset(size.width * .9f, size.height * .12f), size.width))
                        drawRect(Brush.radialGradient(listOf(acc.copy(.22f), Color.Transparent),
                            Offset(size.width * .05f, size.height * .6f), size.width * .8f))
                    }) {
                    AnimatedContent(screen, transitionSpec = {
                        (fadeIn(tween(300)) + slideInVertically(tween(300)) { it / 24 }) togetherWith fadeOut(tween(180))
                    }, label = "screen") { s ->
                        val pad = PaddingValues(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 12.dp,
                            bottom = 270.dp)
                        when (s) {
                            Screen.Queue -> {
                                val libMode = st.queue.isEmpty()
                                val rows = if (libMode) songs.mapIndexed { i, x -> IndexedValue(i, x.item()) }
                                else st.queue.withIndex().toList()
                                val f = rows.filter { q.isBlank() ||
                                    it.value.mediaMetadata.title.toString().contains(q, true) ||
                                    it.value.mediaMetadata.artist.toString().contains(q, true) }
                                LazyColumn(contentPadding = pad) {
                                    item { Title(if (libMode) "Библиотека" else "Очередь") }
                                    items(f, key = { it.index }) { r ->
                                        val m = r.value
                                        val dis = rememberSwipeToDismissBoxState(confirmValueChange = {
                                            if (it == SwipeToDismissBoxValue.EndToStart && !libMode) {
                                                p.removeMediaItem(r.index); true
                                            } else false
                                        })
                                        SwipeToDismissBox(dis, backgroundContent = {},
                                            enableDismissFromStartToEnd = false, enableDismissFromEndToStart = !libMode) {
                                            Box(Modifier.background(base.copy(.001f))) {
                                                Row2(m.mediaMetadata.title.toString(), m.mediaMetadata.artist.toString(),
                                                    Uri.parse(m.mediaId)) {
                                                    if (libMode) play(songs, r.index) else { p.seekTo(r.index, 0); p.play() }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Screen.Playlists -> LazyColumn(contentPadding = pad) {
                                item { Title("Плейлисты") }
                                if (a.lists.m.isEmpty()) item {
                                    Text("Пока пусто. Добавьте песни через Проводник.",
                                        Modifier.padding(20.dp), color = fg.copy(.6f))
                                }
                                items(a.lists.m.keys.toList()) { n ->
                                    val l = a.lists.m[n].orEmpty()
                                    Row2(n, "${l.size} треков", null) { play(l, 0) }
                                }
                            }
                            Screen.Artists, Screen.Albums -> {
                                val g = songs.groupBy { if (s == Screen.Artists) it.artist else it.album }
                                LazyColumn(contentPadding = pad) {
                                    item { Title(if (s == Screen.Artists) "Артисты" else "Альбомы") }
                                    items(g.keys.toList()) { k ->
                                        Row2(k.ifBlank { "—" }, "${g[k]!!.size} треков", g[k]!!.first().uri) { play(g[k]!!, 0) }
                                    }
                                }
                            }
                            Screen.Explorer -> {
                                val fl by a.folder
                                LazyColumn(contentPadding = pad) {
                                    item { Title("Проводник") }
                                    item {
                                        Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Button({ a.pick.launch(null) }, colors = ButtonDefaults.buttonColors(containerColor = acc),
                                                shape = CircleShape) { Text("Выбрать папку") }
                                            if (fl.isNotEmpty()) OutlinedButton({ a.lists.add(a.folderName.value, fl) },
                                                shape = CircleShape) { Text("В плейлист «${a.folderName.value}»") }
                                        }
                                    }
                                    itemsIndexed(fl) { i, x -> Row2(x.title, "", x.uri) { play(fl, i) } }
                                }
                            }
                            Screen.Settings -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                .padding(top = pad.calculateTopPadding(), bottom = 270.dp)
                                .padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                Text("Настройки", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                                Text("Тема"); Seg(listOf("Системная", "Светлая", "Тёмная"), cfg.theme, acc) { cfg.theme = it; cfg.save() }
                                Text("Liquid Glass"); Seg(listOf("Прозрачное", "Среднее", "Плотное"), cfg.glass, acc) { cfg.glass = it; cfg.save() }
                                Text("Цвет акцента")
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    listOf(0xFFFF2D55, 0xFFFF9500, 0xFF34C759, 0xFF0A84FF, 0xFFBF5AF2, 0xFF64D2FF).forEach { c ->
                                        val on = cfg.accent == c.toInt()
                                        Box(Modifier.size(40.dp).clip(CircleShape).background(Color(c))
                                            .border(if (on) 3.dp else 0.dp, fg, CircleShape)
                                            .tap { cfg.accent = c.toInt(); cfg.save() })
                                    }
                                }
                                Text("Повтор"); Seg(listOf("Выкл", "Все", "Один"), cfg.repeat, acc) { cfg.repeat = it; cfg.save() }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Перемешивание", Modifier.weight(1f))
                                    Switch(cfg.shuffle, { cfg.shuffle = it; cfg.save() },
                                        colors = SwitchDefaults.colors(checkedTrackColor = acc))
                                }
                            }
                        }
                    }
                }

                // ----- bottom panels -----
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                    .imePadding().padding(horizontal = 14.dp).padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {

                    AnimatedVisibility(search && screen == Screen.Queue,
                        enter = slideInVertically(spring(.8f, 400f)) { it } + fadeIn() + expandVertically(),
                        exit = slideOutVertically { it } + fadeOut() + shrinkVertically()) {
                        val fr = remember { FocusRequester() }
                        LaunchedEffect(Unit) { delay(120); runCatching { fr.requestFocus() } }
                        TextField(q, { q = it }, Modifier.fillMaxWidth().height(56.dp)
                            .glass(hz, CircleShape, cfg, dark).focusRequester(fr),
                            placeholder = { Text("Поиск в очереди") }, singleLine = true,
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent, cursorColor = acc))
                    }

                    st.item?.let { m ->
                        Row(Modifier.fillMaxWidth().height(72.dp)
                            .graphicsLayer { alpha = 1f - prog * 1.5f; translationY = -prog * 40f }
                            .then(dragMod)
                            .glass(hz, RoundedCornerShape(36.dp), cfg, dark)
                            .tap { settle(1f) }.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Art(Uri.parse(m.mediaId), 52.dp, 26.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(m.mediaMetadata.title.toString(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold)
                                Text(m.mediaMetadata.artist.toString(), fontSize = 12.sp, maxLines = 1,
                                    color = fg.copy(.6f), overflow = TextOverflow.Ellipsis)
                            }
                            Icon(if (st.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null,
                                Modifier.size(44.dp).tap { if (st.playing) p.pause() else p.play() })
                            Icon(Icons.Rounded.SkipNext, null, Modifier.size(44.dp).tap { p.seekToNextMediaItem() })
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).height(60.dp).glass(hz, CircleShape, cfg, dark),
                            horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                            AnimatedContent(screen == Screen.Queue, label = "i1", transitionSpec = {
                                (fadeIn(tween(250)) + scaleIn(initialScale = .6f)) togetherWith (fadeOut(tween(150)) + scaleOut(targetScale = .6f))
                            }) { isQ ->
                                Icon(if (isQ) Icons.Rounded.Search else Icons.Rounded.MusicNote, null,
                                    Modifier.size(30.dp).tap {
                                        if (isQ) { search = !search; if (!search) q = "" } else if (st.item != null) settle(1f)
                                    }, tint = if (isQ && search) acc else fg)
                            }
                            Icon(Icons.Rounded.QueueMusic, null, Modifier.size(30.dp).tap {
                                search = false; q = ""
                                screen = if (screen == Screen.Playlists) Screen.Queue else Screen.Playlists
                            }, tint = if (screen == Screen.Playlists) acc else fg)
                        }
                        Box(Modifier.size(60.dp).glass(hz, CircleShape, cfg, dark).tap { menu = true }, Alignment.Center) {
                            Icon(Icons.Rounded.Menu, null, Modifier.size(28.dp))
                            DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(20.dp)) {
                                listOf("Настройки" to Screen.Settings, "Артисты" to Screen.Artists,
                                    "Альбомы" to Screen.Albums, "Проводник" to Screen.Explorer).forEach { (n, s) ->
                                    DropdownMenuItem({ Text(n) }, { screen = s; search = false; q = ""; menu = false })
                                }
                            }
                        }
                    }
                }

                // ----- now playing -----
                if (npVisible) NowPlaying(st, Modifier.fillMaxSize()
                    .graphicsLayer { translationY = (1f - prog) * H; alpha = (prog * 4f).coerceAtMost(1f) }
                    .then(dragMod))
            }
        }
    }
}

@Composable fun NowPlaying(st: PState, modifier: Modifier) {
    val p = Audio.player
    val m = st.item
    val art = rememberArt(m?.mediaId?.let(Uri::parse), 900)
    val c by animateColorAsState(art?.let { bottomColor(it) } ?: Color(0xFF2C2C2E), tween(700), label = "c")
    val sc by animateFloatAsState(if (st.playing) 1f else .86f, spring(.6f, 300f), label = "sc")
    var dx by remember { mutableFloatStateOf(0f) }
    var drag by remember { mutableStateOf<Float?>(null) }
    val white = Color.White

    Box(modifier.background(Brush.verticalGradient(listOf(c, lerp(c, Color.Black, .6f))))) {
        CompositionLocalProvider(LocalContentColor provides white) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.padding(top = 10.dp).size(40.dp, 5.dp).clip(CircleShape).background(white.copy(.4f)))
                Spacer(Modifier.height(32.dp))
                Box(Modifier.fillMaxWidth().aspectRatio(1f)
                    .graphicsLayer { scaleX = sc; scaleY = sc; translationX = dx }
                    .shadow(30.dp, RoundedCornerShape(22.dp)).clip(RoundedCornerShape(22.dp))
                    .background(white.copy(.1f))
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(onDragEnd = {
                            if (dx > 150) p.seekToPreviousMediaItem() else if (dx < -150) p.seekToNextMediaItem()
                            dx = 0f
                        }, onDragCancel = { dx = 0f }) { ch, d -> dx += d; ch.consume() }
                    }, Alignment.Center) {
                    if (art != null) Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Icon(Icons.Rounded.MusicNote, null, Modifier.size(80.dp), tint = white.copy(.5f))
                }
                Spacer(Modifier.weight(.5f))
                Column(Modifier.fillMaxWidth()) {
                    Text(m?.mediaMetadata?.title?.toString() ?: "", fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(m?.mediaMetadata?.artist?.toString() ?: "", fontSize = 19.sp, color = white.copy(.7f), maxLines = 1)
                }
                Slider(drag ?: (st.pos.toFloat() / st.dur), { drag = it },
                    onValueChangeFinished = { drag?.let { p.seekTo((it * st.dur).toLong()) }; drag = null },
                    colors = SliderDefaults.colors(thumbColor = white, activeTrackColor = white,
                        inactiveTrackColor = white.copy(.3f)))
                Row(Modifier.fillMaxWidth()) {
                    Text(fmt(st.pos), fontSize = 12.sp, color = white.copy(.6f))
                    Spacer(Modifier.weight(1f))
                    Text("-" + fmt((st.dur - st.pos).coerceAtLeast(0)), fontSize = 12.sp, color = white.copy(.6f))
                }
                Spacer(Modifier.weight(.9f))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SkipPrevious, null, Modifier.size(72.dp).tap { p.seekToPreviousMediaItem() })
                    Icon(if (st.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null,
                        Modifier.size(104.dp).tap { if (st.playing) p.pause() else p.play() })
                    Icon(Icons.Rounded.SkipNext, null, Modifier.size(72.dp).tap { p.seekToNextMediaItem() })
                }
                Spacer(Modifier.weight(1.5f))
            }
        }
    }
}
