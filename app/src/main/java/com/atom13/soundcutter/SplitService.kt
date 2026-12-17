package com.atom13.soundcutter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

class SplitService : Service() {
    private val cancelled = AtomicBoolean(false)
    private var worker: Thread? = null
    private var lastNotification = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("splitting", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") { cancelled.set(true); return START_NOT_STICKY }
        if (worker?.isAlive == true) return START_NOT_STICKY
        val uri = intent?.getStringExtra("uri")?.let(Uri::parse)
        if (uri == null) { stopSelf(); return START_NOT_STICKY }
        startForeground(1, notification(getString(R.string.preparing), 0f),
            if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        cancelled.set(false)
        Jobs.set(JobState(running = true, title = getString(R.string.preparing)))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SoundCutter:split").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
        val limit = intent.getIntExtra("limit", 80)
        val overlap = intent.getIntExtra("overlap", 5)
        val tree = intent.getStringExtra("tree")?.let(Uri::parse)
        worker = Thread({ process(uri, limit, overlap, tree) }, "soundcutter-audio").apply { start() }
        return START_NOT_STICKY
    }

    private fun process(uri: Uri, limit: Int, overlap: Int, tree: Uri?) {
        val directory = File(cacheDir, "processing")
        val written = mutableListOf<Part>()
        var store: OutputStore? = null
        try {
            if (limit !in 1..2000) throw SplitError(getString(R.string.invalid_size))
            if (overlap !in 0..30) throw SplitError(getString(R.string.invalid_overlap))
            directory.deleteRecursively()
            if (!directory.mkdirs()) throw SplitError(getString(R.string.temp_error))
            val source = sourceInfo(this, uri)
            val destination = OutputStore(this, tree, recordingFolderName(source.name))
            store = destination
            if (source.bytes == 0L) throw SplitError(getString(R.string.empty_audio))
            if (source.bytes > 0 && directory.usableSpace < source.bytes + 32_000_000) {
                throw SplitError(getString(R.string.space_required))
            }
            val input = File(directory, "source")
            contentResolver.openInputStream(uri)?.use { stream ->
                input.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        checkCancelled()
                        val n = stream.read(buffer)
                        if (n < 0) break
                        if (directory.usableSpace < n + 8_000_000) throw SplitError(getString(R.string.no_space))
                        output.write(buffer, 0, n)
                        copied += n
                        progress(getString(R.string.preparing), if (source.bytes > 0) copied.toFloat() / source.bytes * .12f else .05f)
                    }
                }
            } ?: throw SplitError(getString(R.string.lost_access))
            val splitter = AudioSplitter(this, ::checkCancelled)
            val needsConversion = splitter.inspect(input).format.getString(android.media.MediaFormat.KEY_MIME) != "audio/mp4a-latm"
            progress(if (needsConversion) getString(R.string.converting) else getString(R.string.splitting), .12f)
            val normalized = splitter.normalize(input, File(directory, "normalized.m4a")) {
                progress(getString(R.string.converting), .12f + it * .55f)
            }
            if (normalized != input) input.delete()
            val floor = if (needsConversion) .67f else .12f
            splitter.split(normalized, directory, limit * 1_000_000L, overlap * 1_000_000L) { slice, fraction ->
                checkCancelled()
                progress(getString(R.string.saving, written.size + 1), floor + fraction * (1f - floor))
                val name = rangeFileName(slice.startUs, slice.endUs)
                val output = destination.write(slice.file, name, ::checkCancelled)
                written += Part(output, name, slice.file.length(), slice.startUs, slice.endUs)
            }
            checkCancelled()
            if (written.isEmpty()) throw SplitError(getString(R.string.no_audio))
            Jobs.save(this, written)
            Jobs.set(JobState(title = resources.getQuantityString(R.plurals.ready, written.size, written.size), progress = 1f, parts = written.toList()))
        } catch (e: Exception) {
            val failedDeletes = written.count { runCatching { store!!.delete(it.uri) }.isFailure }
            val error = if (e is CancellationException) null else when (e) {
                is SecurityException -> getString(R.string.lost_permission)
                is SplitError -> e.message
                else -> getString(R.string.process_error)
            }
            Jobs.set(JobState(title = if (cancelled.get()) getString(R.string.cancelled) else getString(R.string.failed),
                error = if (failedDeletes > 0) resources.getQuantityString(R.plurals.cleanup, failedDeletes,
                    error ?: getString(R.string.cancelled), failedDeletes) else error))
        } finally {
            directory.deleteRecursively()
            if (wakeLock?.isHeld == true) wakeLock?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun checkCancelled() { if (cancelled.get()) throw CancellationException() }

    private fun progress(title: String, fraction: Float) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastNotification < 250) return
        lastNotification = now
        Jobs.update(title, fraction)
        getSystemService(NotificationManager::class.java).notify(1, notification(title, fraction))
    }

    private fun notification(title: String, fraction: Float): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 1, Intent(this, SplitService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "splitting").setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name)).setContentText(title).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).setProgress(100, (fraction * 100).toInt(), fraction == 0f)
            .addAction(0, getString(R.string.cancel), cancel).build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { cancelled.set(true); stopSelf() }
    override fun onDestroy() { cancelled.set(true); super.onDestroy() }
}
