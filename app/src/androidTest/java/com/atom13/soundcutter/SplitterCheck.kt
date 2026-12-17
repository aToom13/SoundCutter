package com.atom13.soundcutter

import android.app.Instrumentation
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Bundle
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.math.abs

/** Run: adb shell am instrument -w com.atom13.soundcutter.test/com.atom13.soundcutter.SplitterCheck */
class SplitterCheck : Instrumentation() {
    private lateinit var directory: File
    private val splitter by lazy { AudioSplitter(targetContext) { } }
    private var folderOnly = false
    override fun onCreate(arguments: Bundle?) {
        folderOnly = arguments?.getString("folderOnly") == "true"
        super.onCreate(arguments)
        start()
    }
    override fun onStart() {
        val report = Bundle()
        try {
            directory = File(targetContext.cacheDir, "self-check").apply { mkdirs() }
            check(targetContext.recordingFolderName("Lecture.m4a") == "Lecture")
            check(targetContext.recordingFolderName("../../.m4a").contains('/').not())
            check(targetContext.recordingFolderName(".m4a") == "Recording")
            check(targetContext.getString(R.string.choose_file) == "Choose file")
            check(rangeFileName(0, 1_420_000_000) == "0.00-23.40.m4a")
            check(rangeFileName(1_415_000_000, 1_620_000_000) == "23.35-27.00.m4a")
            check(rangeFileName(3_600_000_000, 3_605_000_000) == "60.00-60.05.m4a")
            val reference = fixture("reference.m4a")
            if (folderOnly) {
                verifyFolder(reference)
                verifyService(reference)
                report.putString("stream", "PASS: chosen SAF folder; recording subfolder; range filenames; exact exported bytes; cancelled export cleanup; incoming share; background split service.\n")
                finishCheck(-1, report)
                return
            }
            val source = File(directory, "long.m4a")
            repeatRecording(reference, source, 310_000_000)
            val audio = splitter.inspect(source)
            check(source.length() >= 300_000_000)
            check(audio.durationUs >= 2L * 3600 * 1_000_000) { "Long fixture must cover at least two hours: ${audio.durationUs}" }
            check(splitter.normalize(source, File(directory, "unused")) { } == source)
            verifySplit(source, 80_000_000, 5_000_000, "long-80MB")
            verifySplit(reference, 1_000_000, 5_000_000, "small-overlap")
            verifySplit(reference, 1_000_000, 0, "small-contiguous")
            for (name in listOf("voice.mp3", "voice.wav", "voice.ogg")) {
                val input = fixture(name)
                val normalized = splitter.normalize(input, File(directory, "$name.m4a")) { }
                val info = splitter.inspect(normalized)
                check(info.format.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm")
                check(abs(info.durationUs - 12_000_000) < 250_000) { "$name duration: ${info.durationUs}" }
                verifySplit(normalized, 1_000_000, 5_000_000, name)
            }
            var emitted = false
            var cancelled = false
            try {
                AudioSplitter(targetContext) { throw CancellationException() }.split(reference, directory, 1_000_000, 0) { _, _ -> emitted = true }
            } catch (_: CancellationException) { cancelled = true }
            check(cancelled && !emitted)
            check(directory.listFiles()!!.none { it.name.startsWith("part-") })
            val store = OutputStore(targetContext, null, "SoundCutter-self-check")
            val uri = store.write(reference, rangeFileName(0, 80_000_000)) { }
            try {
                val saved = sourceInfo(targetContext, uri)
                check(saved.bytes == reference.length())
                check(saved.name == "0.00-1.20.m4a")
                targetContext.contentResolver.query(uri, arrayOf(android.provider.MediaStore.Audio.Media.RELATIVE_PATH), null, null, null)!!.use { c ->
                    check(c.moveToFirst() && c.getString(0) == "Music/SoundCutter/SoundCutter-self-check/")
                }
            } finally { store.delete(uri) }
            report.putString("stream", "PASS: 300+ MB / 2+ hours; 80 MB cap; AAC sample identity; 5s overlap; zero overlap; MP3/WAV/OGG conversion; cancellation; MediaStore export.\n")
            finishCheck(-1, report)
        } catch (e: Throwable) {
            Log.e("SoundCutterCheck", "FAIL", e)
            report.putString("stream", "FAIL: ${Log.getStackTraceString(e)}\n")
            finishCheck(0, report)
        }
    }

    private fun finishCheck(code: Int, report: Bundle) {
        if (::directory.isInitialized) directory.deleteRecursively()
        finish(code, report)
    }

    private fun fixture(name: String): File = File(directory, name).also { file ->
        context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
    }

    private fun verifyFolder(reference: File) {
        val raw = targetContext.getSharedPreferences("settings", 0).getString("tree", null)
            ?: error("Choose an output folder in the app first")
        val tree = android.net.Uri.parse(raw)
        check(targetContext.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
        val parentId = android.provider.DocumentsContract.getTreeDocumentId(tree)
        val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        fun childIds(): Set<String> {
            val ids = mutableSetOf<String>()
            targetContext.contentResolver.query(children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)!!.use { c ->
                while (c.moveToNext()) ids += c.getString(0)
            }
            return ids
        }
        val before = childIds()
        val folderName = "SoundCutter-check-${System.nanoTime()}"
        val store = OutputStore(targetContext, tree, folderName)
        val filename = rangeFileName(0, 80_000_000)
        val uri = store.write(reference, filename) { }
        val added = childIds() - before
        check(added.size == 1) { "One recording folder must be created" }
        val folderId = added.single()
        val folderUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, folderId)
        val folderChildren = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
        fun assertFolderEmpty() {
            targetContext.contentResolver.query(folderChildren, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)!!.use { c -> check(!c.moveToFirst()) }
        }
        try {
            val info = sourceInfo(targetContext, uri)
            check(info.bytes == reference.length() && info.name == filename)
            check(android.provider.DocumentsContract.getDocumentId(uri).endsWith("/$folderName/$filename"))
            val saved = targetContext.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            check(saved.contentEquals(reference.readBytes()))
        } finally { store.delete(uri) }
        assertFolderEmpty()
        var calls = 0
        var cancelled = false
        try {
            store.write(reference, "1.15-2.30.m4a") { if (++calls == 2) throw CancellationException() }
        } catch (_: CancellationException) { cancelled = true }
        check(cancelled)
        assertFolderEmpty()
        check(android.provider.DocumentsContract.deleteDocument(targetContext.contentResolver, folderUri))
        check(childIds() == before) { "Test folder was not removed" }
    }

    private fun verifyService(reference: File) {
        val prefs = targetContext.getSharedPreferences("settings", 0)
        val previousParts = prefs.getString("parts", "[]")
        val tree = android.net.Uri.parse(prefs.getString("tree", null)!!)
        val name = "SoundCutter-service-check-${System.nanoTime()}"
        val inputStore = OutputStore(targetContext, null, "SoundCutter-self-check")
        val input = inputStore.write(reference, "$name.m4a") { }
        val outputStore = OutputStore(targetContext, tree, name)
        var activity: android.app.Activity? = null
        var outputs = emptyList<Part>()
        try {
            activity = startActivitySync(android.content.Intent(targetContext, MainActivity::class.java)
                .setAction(android.content.Intent.ACTION_SEND).setType("audio/mp4")
                .putExtra(android.content.Intent.EXTRA_STREAM, input)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
            runOnMainSync {
                Jobs.set(JobState())
                targetContext.startForegroundService(android.content.Intent(targetContext, SplitService::class.java)
                    .putExtra("uri", input.toString()).putExtra("limit", 1).putExtra("overlap", 5).putExtra("tree", tree.toString()))
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + 60_000
            while (!Jobs.state.value.running && Jobs.state.value.parts.isEmpty() && Jobs.state.value.error == null) {
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Service did not start" }
                Thread.sleep(10)
            }
            runOnMainSync { activity.moveTaskToBack(true) }
            while (Jobs.state.value.running) {
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Service did not complete" }
                Thread.sleep(20)
            }
            val job = Jobs.state.value
            outputs = job.parts
            check(job.error == null && outputs.size == 2) { "Background service failed: $job" }
            outputs.forEach { part ->
                check(part.name == rangeFileName(part.startUs, part.endUs))
                check(part.bytes <= 1_000_000)
                check(android.provider.DocumentsContract.getDocumentId(part.uri).endsWith("/$name/${part.name}"))
                check(sourceInfo(targetContext, part.uri).bytes == part.bytes)
            }
        } finally {
            if (Jobs.state.value.running) {
                runOnMainSync { targetContext.startService(android.content.Intent(targetContext, SplitService::class.java).setAction("cancel")) }
                val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
                while (Jobs.state.value.running && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(20)
            }
            outputs.forEach { outputStore.delete(it.uri) }
            if (outputs.isNotEmpty()) {
                val folderId = android.provider.DocumentsContract.getDocumentId(outputs.first().uri).substringBeforeLast('/')
                check(android.provider.DocumentsContract.deleteDocument(targetContext.contentResolver,
                    android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, folderId)))
            }
            inputStore.delete(input)
            prefs.edit().putString("parts", previousParts).commit()
            Jobs.set(JobState())
            Jobs.restore(targetContext)
            runOnMainSync { activity?.finish() }
        }
    }

    private fun repeatRecording(reference: File, destination: File, minimumBytes: Long) {
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            extractor.setDataSource(reference.path)
            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            val track = muxer.addTrack(format)
            val frames = mutableListOf<ByteArray>()
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (extractor.sampleTrackIndex >= 0 && extractor.sampleTime < 0) extractor.advance()
            while (extractor.sampleTime >= 0) {
                buffer.clear()
                val n = extractor.readSampleData(buffer, 0)
                if (n < 0) break
                frames += ByteArray(n).also { buffer.position(0); buffer.get(it) }
                extractor.advance()
            }
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            check(frames.isNotEmpty()) { "Fixture contains no audio frames" }
            muxer.start()
            val info = MediaCodec.BufferInfo()
            var frame = 0L
            var payload = 0L
            while (payload < minimumBytes) {
                val data = frames[(frame % frames.size).toInt()]
                info.set(0, data.size, frame * 1024 * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, ByteBuffer.wrap(data), info)
                payload += data.size
                frame++
            }
            muxer.stop()
            Log.i("SoundCutterCheck", "Long source: ${destination.length()} bytes, ${frame * 1024 / rate}s")
        } finally { extractor.release(); muxer.release() }
    }

    private fun verifySplit(source: File, maxBytes: Long, overlapUs: Long, label: String) {
        var previousEnd = -1L
        var parts = 0
        val original = MediaExtractor()
        original.setDataSource(source.path)
        original.selectTrack(0)
        try {
            splitter.split(source, directory, maxBytes, overlapUs) { slice, _ ->
                check(slice.file.length() in 1..maxBytes) { "$label exceeded limit: ${slice.file.length()}" }
                if (parts == 0) check(slice.startUs == 0L)
                else check(abs(previousEnd - slice.startUs - overlapUs) <= 50_000) { "$label overlap: ${previousEnd - slice.startUs}" }
                check(slice.endUs > slice.startUs)
                original.seekTo(slice.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (original.sampleTime in 0 until slice.startUs) original.advance()
                val cut = MediaExtractor()
                try {
                    cut.setDataSource(slice.file.path)
                    cut.selectTrack(0)
                    val a = ByteBuffer.allocate(64 * 1024)
                    val b = ByteBuffer.allocate(64 * 1024)
                    var samples = 0
                    while (cut.sampleTime >= 0) {
                        a.clear(); b.clear()
                        val n = original.readSampleData(a, 0)
                        val m = cut.readSampleData(b, 0)
                        check(n == m && n > 0) { "$label sample size mismatch" }
                        a.position(0); a.limit(n); b.position(0); b.limit(m)
                        check(a == b) { "$label changed audio sample $samples" }
                        check(abs(original.sampleTime - slice.startUs - cut.sampleTime) < 100) { "$label timestamp mismatch" }
                        samples++
                        original.advance(); cut.advance()
                    }
                    check(samples > 0)
                    if (original.sampleTime >= 0) check(abs(original.sampleTime - slice.endUs) < 100)
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(slice.file.path)
                        check((retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) > 0)
                    } finally { retriever.release() }
                } finally { cut.release() }
                previousEnd = slice.endUs
                parts++
            }
            check(parts > 0)
            check(abs(previousEnd - splitter.inspect(source).durationUs) < 50_000) { "$label lost ending" }
            if (source.length() > maxBytes) check(parts > 1)
            Log.i("SoundCutterCheck", "$label PASS: $parts parts, end=$previousEnd")
        } finally { original.release() }
    }
}
