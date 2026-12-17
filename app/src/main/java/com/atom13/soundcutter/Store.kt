package com.atom13.soundcutter

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

data class Source(val uri: Uri, val name: String, val bytes: Long, val durationUs: Long = 0)
data class Part(val uri: Uri, val name: String, val bytes: Long, val startUs: Long, val endUs: Long)
data class JobState(
    val running: Boolean = false,
    val title: String = "",
    val progress: Float = 0f,
    val error: String? = null,
    val parts: List<Part> = emptyList(),
)

object Jobs {
    private val mutable = MutableStateFlow(JobState())
    val state = mutable.asStateFlow()
    fun set(state: JobState) { mutable.value = state }
    fun update(title: String, progress: Float) {
        mutable.value = mutable.value.copy(title = title, progress = progress.coerceIn(0f, 1f))
    }
    fun restore(context: Context) {
        if (mutable.value.running || mutable.value.parts.isNotEmpty()) return
        val raw = context.getSharedPreferences("settings", 0).getString("parts", "[]")
        val parts = runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val p = array.getJSONObject(i)
                Part(Uri.parse(p.getString("uri")), p.getString("name"), p.getLong("bytes"), p.getLong("start"), p.getLong("end"))
            }
        }.getOrDefault(emptyList())
        mutable.value = JobState(parts = parts)
    }
    fun save(context: Context, parts: List<Part>) {
        val array = JSONArray()
        parts.forEach { p -> array.put(JSONObject().put("uri", p.uri.toString()).put("name", p.name)
            .put("bytes", p.bytes).put("start", p.startUs).put("end", p.endUs)) }
        context.getSharedPreferences("settings", 0).edit().putString("parts", array.toString()).apply()
    }
}

fun sourceInfo(context: Context, uri: Uri): Source {
    var name = uri.lastPathSegment ?: context.getString(R.string.recording)
    var bytes = -1L
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            if (!c.isNull(0)) name = c.getString(0)
            if (!c.isNull(1)) bytes = c.getLong(1)
        }
    }
    return Source(uri, name, bytes)
}

internal class SplitError(message: String) : IOException(message)
fun timeLabel(us: Long): String {
    val s = (us / 1_000_000).coerceAtLeast(0)
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
}

fun Context.recordingFolderName(name: String): String = name.substringBeforeLast('.', name)
    .replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]"), "_").trim().trim('.').take(90).ifBlank { getString(R.string.recording) }

fun rangeFileName(startUs: Long, endUs: Long): String {
    fun stamp(us: Long): String {
        val seconds = (us / 1_000_000).coerceAtLeast(0)
        return String.format(Locale.ROOT, "%d.%02d", seconds / 60, seconds % 60)
    }
    return "${stamp(startUs)}-${stamp(endUs)}.m4a"
}

class OutputStore(private val context: Context, private val tree: Uri?, private val recordingName: String) {
    private val resolver = context.contentResolver
    init { require(recordingName.isNotBlank() && recordingName != "." && recordingName != ".." && '/' !in recordingName && '\\' !in recordingName) }
    private val folder: Uri? by lazy {
        tree?.let { root ->
            val parentId = DocumentsContract.getTreeDocumentId(root)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(root, parentId)
            var found: Uri? = null
            resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == recordingName && cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        found = DocumentsContract.buildDocumentUriUsingTree(root, cursor.getString(0))
                        break
                    }
                }
            }
            found ?: DocumentsContract.createDocument(resolver,
                DocumentsContract.buildDocumentUriUsingTree(root, parentId), DocumentsContract.Document.MIME_TYPE_DIR, recordingName)
                ?: throw SplitError(context.getString(R.string.subfolder_error))
        }
    }

    fun write(file: File, name: String, checkCancelled: () -> Unit): Uri {
        val uri = if (tree != null) {
            DocumentsContract.createDocument(resolver, folder!!, "audio/mp4", name)
                ?: throw SplitError(context.getString(R.string.folder_write_error))
        } else {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/SoundCutter/$recordingName")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }) ?: throw SplitError(context.getString(R.string.create_error))
        }
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        checkCancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                }
            } ?: throw SplitError(context.getString(R.string.write_error))
            resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                if (descriptor.length >= 0 && descriptor.length != file.length()) throw SplitError(context.getString(R.string.verify_error))
            } ?: throw SplitError(context.getString(R.string.saved_open_error))
            if (tree == null) resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { delete(uri) }
            throw e
        }
    }

    fun delete(uri: Uri) {
        val removed = if (tree != null) DocumentsContract.deleteDocument(resolver, uri)
        else resolver.delete(uri, null, null) > 0
        if (!removed) throw SplitError(context.getString(R.string.delete_error))
    }
}
