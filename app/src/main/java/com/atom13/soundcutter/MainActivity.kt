package com.atom13.soundcutter

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Ink = Color(0xFF101113)
private val Panel = Color(0xFF1B1D20)
private val Lime = Color(0xFFC1F17D)
private val Muted = Color(0xFF9A9DA4)
private val Palette = darkColorScheme(primary = Lime, onPrimary = Ink, background = Ink,
    surface = Panel, onSurface = Color(0xFFF4F4F2), onSurfaceVariant = Muted,
    secondary = Lime, outline = Color(0xFF3A3D43), error = Color(0xFFFFB4AB))

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("settings", 0) }
    private var source by mutableStateOf<Source?>(null)
    private var loading by mutableStateOf(false)
    private var tree by mutableStateOf<String?>(null)
    private var limit by mutableStateOf("80")
    private var overlap by mutableStateOf("5")
    private var playing by mutableStateOf<Uri?>(null)
    private var player: MediaPlayer? = null
    private var importGeneration = 0

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            import(it)
        }
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            try {
                contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                tree = it.toString()
                prefs.edit().putString("tree", tree).apply()
            } catch (_: SecurityException) { toast(getString(R.string.folder_permission)) }
        }
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val systemBars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = systemBars, navigationBarStyle = systemBars)
        tree = prefs.getString("tree", null)
        limit = prefs.getInt("limit", 80).toString()
        overlap = prefs.getInt("overlap", 5).toString()
        Jobs.restore(this)
        val restored = savedInstanceState?.getString("source")?.let(Uri::parse)
        if (restored != null) import(restored) else receive(intent)
        setContent { MaterialTheme(colorScheme = Palette) { App() } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); receive(intent) }
    override fun onSaveInstanceState(outState: Bundle) {
        source?.let { outState.putString("source", it.uri.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        if (Jobs.state.value.running) { toast(getString(R.string.busy)); return }
        (uri ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri)?.let(::import)
    }

    private fun import(uri: Uri) {
        val generation = ++importGeneration
        loading = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    require(uri.scheme == "content") { getString(R.string.use_picker) }
                    val info = sourceInfo(this@MainActivity, uri)
                    val retriever = MediaMetadataRetriever()
                    val duration = try {
                        retriever.setDataSource(this@MainActivity, uri)
                        (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) * 1000
                    } catch (_: Exception) { 0L } finally { retriever.release() }
                    info.copy(durationUs = duration)
                }
            }
            if (generation == importGeneration) {
                result.onSuccess { source = it }.onFailure { toast(getString(R.string.open_error)) }
                loading = false
            }
        }
    }

    private fun start() {
        val input = source ?: return
        val mb = limit.toIntOrNull()
        val seconds = overlap.toIntOrNull()
        if (mb == null || mb !in 1..2000) { toast(getString(R.string.invalid_size)); return }
        if (seconds == null || seconds !in 0..30) { toast(getString(R.string.invalid_overlap)); return }
        stopPlayback()
        prefs.edit().putInt("limit", mb).putInt("overlap", seconds).apply()
        Jobs.set(JobState(running = true, title = getString(R.string.starting)))
        val service = Intent(this, SplitService::class.java)
            .putExtra("uri", input.uri.toString()).putExtra("limit", mb).putExtra("overlap", seconds).putExtra("tree", tree)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(getString(R.string.recording), input.uri) }
        try {
            ContextCompat.startForegroundService(this, service)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } catch (_: Exception) { Jobs.set(JobState(error = getString(R.string.start_error))) }
    }

    private fun share(parts: List<Part>) {
        if (parts.isEmpty()) return
        stopPlayback()
        val intent = Intent(if (parts.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "audio/mp4"
            if (parts.size == 1) putExtra(Intent.EXTRA_STREAM, parts.first().uri)
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(parts.map { it.uri }))
            clipData = ClipData.newUri(contentResolver, parts.first().name, parts.first().uri).also { clip ->
                parts.drop(1).forEach { clip.addItem(ClipData.Item(it.uri)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(Intent.createChooser(intent, getString(R.string.share_parts))) }
        catch (_: Exception) { toast(getString(R.string.share_error)) }
    }

    private fun preview(part: Part) {
        if (playing == part.uri) { stopPlayback(); return }
        stopPlayback()
        val next = MediaPlayer()
        player = next
        playing = part.uri
        try {
            next.setDataSource(this, part.uri)
            next.setOnPreparedListener { if (player === it) it.start() }
            next.setOnCompletionListener { stopPlayback() }
            next.setOnErrorListener { _, _, _ -> stopPlayback(); toast(getString(R.string.playback_error)); true }
            next.prepareAsync()
        } catch (_: Exception) { stopPlayback(); toast(getString(R.string.access_error)) }
    }

    private fun stopPlayback() { player?.release(); player = null; playing = null }
    override fun onStop() { stopPlayback(); super.onStop() }
    override fun onDestroy() { stopPlayback(); super.onDestroy() }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    @Composable
    private fun App() {
        val job by Jobs.state.collectAsState()
        var showInfo by remember { mutableStateOf(false) }
        val busy = job.running || loading
        Surface(color = Ink, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp).padding(top = 18.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    WaveMark(Modifier.size(32.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.wordmark), fontWeight = FontWeight.SemiBold, fontSize = 23.sp, letterSpacing = (-.8).sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = { showInfo = true }) { Icon(Icons.Outlined.Info, stringResource(R.string.about_title), tint = Muted) }
                }
                if (!job.running && job.parts.isEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.headline), fontSize = 36.sp, lineHeight = 41.sp, letterSpacing = (-1.4).sp, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.subtitle), color = Muted, fontSize = 15.sp)
                    }
                }
                SourceCard(source, loading, !busy) { pickFile.launch(arrayOf("audio/*", "video/mp4", "application/ogg", "application/octet-stream")) }
                if (job.running) {
                    Surface(shape = RoundedCornerShape(24.dp), color = Panel) {
                        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(job.title, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                                Text(stringResource(R.string.percent, (job.progress * 100).toInt()), color = Lime)
                            }
                            LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth(), color = Lime, trackColor = Color(0xFF34382E))
                            Text(stringResource(R.string.background), color = Muted, fontSize = 13.sp)
                            OutlinedButton(onClick = { startService(Intent(this@MainActivity, SplitService::class.java).setAction("cancel")) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel_split)) }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Eyebrow(stringResource(R.string.settings))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            NumberSetting(stringResource(R.string.part_limit), limit, stringResource(R.string.megabytes), Modifier.weight(1f)) { limit = it; it.toIntOrNull()?.takeIf { n -> n in 1..2000 }?.let { n -> prefs.edit().putInt("limit", n).apply() } }
                            NumberSetting(stringResource(R.string.overlap), overlap, stringResource(R.string.seconds), Modifier.weight(1f)) { overlap = it; it.toIntOrNull()?.takeIf { n -> n in 0..30 }?.let { n -> prefs.edit().putInt("overlap", n).apply() } }
                        }
                        Text(stringResource(R.string.settings_hint), color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Eyebrow(stringResource(R.string.output))
                        Surface(shape = RoundedCornerShape(18.dp), color = Panel, modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { pickFolder.launch(tree?.let(Uri::parse)) }) {
                            Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Icon(Icons.Outlined.FolderOpen, null, tint = Lime)
                                Column(Modifier.weight(1f)) {
                                    Text(folderLabel(), maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                    Text(stringResource(R.string.change_folder), color = Muted, fontSize = 12.sp)
                                }
                                Icon(Icons.Outlined.ChevronRight, stringResource(R.string.choose_folder), tint = Muted)
                            }
                        }
                        if (tree != null) TextButton(onClick = { tree = null; prefs.edit().remove("tree").apply() }, enabled = !busy, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.reset_folder), fontSize = 12.sp) }
                        Text(source?.let { stringResource(R.string.subfolder, recordingFolderName(it.name)) } ?: stringResource(R.string.folder_hint), color = Muted, fontSize = 12.sp)
                    }
                    if (job.error != null) Surface(color = Color(0xFF342322), shape = RoundedCornerShape(16.dp)) {
                        Text(job.error!!, color = Palette.error, modifier = Modifier.padding(18.dp), fontSize = 14.sp)
                    }
                    Button(onClick = ::start, enabled = source != null && !busy, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(18.dp)) {
                        Icon(Icons.Outlined.ContentCut, null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(if (job.parts.isEmpty()) stringResource(R.string.split) else stringResource(R.string.split_again), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    }
                }
                if (!job.running && job.parts.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.done), fontSize = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.5).sp)
                                Text(pluralStringResource(R.plurals.parts, job.parts.size, job.parts.size, sizeLabel(job.parts.sumOf { it.bytes })), color = Muted, fontSize = 13.sp)
                            }
                            Icon(Icons.Outlined.CheckCircle, null, tint = Lime, modifier = Modifier.size(28.dp))
                        }
                        job.parts.forEachIndexed { i, part ->
                            Surface(color = Panel, shape = RoundedCornerShape(18.dp)) {
                                Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { preview(part) }) {
                                        Icon(if (playing == part.uri) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                                            if (playing == part.uri) stringResource(R.string.stop) else stringResource(R.string.play_part, i + 1), tint = Lime)
                                    }
                                    Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                                        Text(part.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(stringResource(R.string.part_details, timeLabel(part.startUs), timeLabel(part.endUs), sizeLabel(part.bytes)), color = Muted, fontSize = 12.sp)
                                    }
                                    IconButton(onClick = { share(listOf(part)) }) { Icon(Icons.Outlined.IosShare, stringResource(R.string.share_part, i + 1), tint = Muted) }
                                }
                            }
                        }
                        OutlinedButton(onClick = { share(job.parts) }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp)) {
                            Icon(Icons.Outlined.IosShare, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.share_all))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Lock, null, tint = Muted, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.private_audio), color = Muted, fontSize = 11.sp)
                }
            }
        }
        if (showInfo) AlertDialog(onDismissRequest = { showInfo = false },
            icon = { WaveMark(Modifier.size(42.dp)) }, title = { Text(stringResource(R.string.app_name)) },
            text = { Text(stringResource(R.string.about)) },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text(stringResource(R.string.ok)) } })
    }

    private fun folderLabel(): String = tree?.let { runCatching { android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(it)).substringAfter(':').ifBlank { getString(R.string.selected_folder) } }.getOrDefault(getString(R.string.selected_folder)) } ?: getString(R.string.default_folder)
}

@Composable
private fun Eyebrow(text: String) { Text(text, color = Muted, fontSize = 10.sp, letterSpacing = 1.7.sp, fontWeight = FontWeight.SemiBold) }

@Composable
private fun NumberSetting(label: String, value: String, unit: String, modifier: Modifier, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) change(it) },
        modifier = modifier, label = { Text(label, fontSize = 12.sp) }, suffix = { Text(unit, color = Muted) },
        textStyle = LocalTextStyle.current.copy(fontSize = 26.sp, fontWeight = FontWeight.Medium),
        shape = RoundedCornerShape(18.dp), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = Panel, focusedContainerColor = Panel, unfocusedBorderColor = Color(0xFF303339)))
}

@Composable
private fun SourceCard(source: Source?, loading: Boolean, enabled: Boolean, choose: () -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = choose)) {
        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Canvas(Modifier.fillMaxWidth().height(54.dp)) {
                val heights = listOf(.16f, .28f, .46f, .3f, .68f, .92f, .48f, .7f, 1f, .56f, .34f, .82f, .6f, .36f, .5f, .22f, .12f)
                val step = size.width / (heights.size + 4)
                heights.forEachIndexed { i, h ->
                    val x = step * (i + 2.5f)
                    drawLine(Lime.copy(alpha = if (source == null) .55f else .9f), Offset(x, size.height * (.5f - h * .46f)), Offset(x, size.height * (.5f + h * .46f)), strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
                }
            }
            if (loading) {
                Text(stringResource(R.string.opening), fontWeight = FontWeight.Medium)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (source == null) {
                Text(stringResource(R.string.choose_recording), fontWeight = FontWeight.Medium, fontSize = 17.sp)
                Text(stringResource(R.string.source_hint), color = Muted, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, lineHeight = 20.sp)
                Surface(color = Lime.copy(alpha = .12f), shape = RoundedCornerShape(50)) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Add, null, tint = Lime, modifier = Modifier.size(17.dp))
                        Text(stringResource(R.string.choose_file), color = Lime, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            } else {
                Text(source.name, fontWeight = FontWeight.Medium, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Text(listOfNotNull(sizeLabel(source.bytes), source.durationUs.takeIf { it > 0 }?.let(::timeLabel)).joinToString(" · "), color = Muted, fontSize = 13.sp)
                if (enabled) Text(stringResource(R.string.change_recording), color = Lime, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun WaveMark(modifier: Modifier) {
    Canvas(modifier) {
        val heights = listOf(.3f, .75f, .46f, 1f, .35f)
        heights.forEachIndexed { i, h ->
            val x = size.width * (.1f + i * .2f)
            drawLine(Lime, Offset(x, size.height * (.5f - h * .43f)), Offset(x, size.height * (.5f + h * .43f)), strokeWidth = size.width * .105f, cap = StrokeCap.Round)
        }
        drawLine(Ink, Offset(size.width * .28f, size.height), Offset(size.width * .72f, 0f), strokeWidth = size.width * .09f)
    }
}

@Composable
private fun sizeLabel(bytes: Long): String = if (bytes < 0) stringResource(R.string.size_unknown)
    else stringResource(R.string.size_mb, bytes / 1_000_000.0)
