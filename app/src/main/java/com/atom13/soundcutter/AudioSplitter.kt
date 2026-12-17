package com.atom13.soundcutter

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** All work is streamed. M4A/AAC samples are copied without decoding. */
class AudioSplitter(private val context: Context, private val checkCancelled: () -> Unit) {
    data class Audio(val format: MediaFormat, val track: Int, val durationUs: Long)
    data class Slice(val file: File, val startUs: Long, val endUs: Long)

    fun inspect(file: File): Audio {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
                    return Audio(format, i, duration)
                }
            }
            throw SplitError(context.getString(R.string.no_track))
        } finally { extractor.release() }
    }

    fun normalize(source: File, output: File, progress: (Float) -> Unit): File {
        val audio = inspect(source)
        if (audio.format.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm") return source
        transcode(source, output, audio, progress)
        return output
    }

    fun split(source: File, directory: File, maxBytes: Long, overlapUs: Long, onSlice: (Slice, Float) -> Unit) {
        require(maxBytes >= 1_000_000) { context.getString(R.string.min_size) }
        require(overlapUs in 0..30_000_000) { context.getString(R.string.invalid_overlap) }
        val audio = inspect(source)
        check(audio.format.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm")
        val extractor = MediaExtractor()
        var activeFile: File? = null
        try {
            extractor.setDataSource(source.path)
            extractor.selectTrack(audio.track)
            // FFmpeg MP4 files may begin with a negative timestamp for AAC encoder priming.
            while (extractor.sampleTrackIndex >= 0 && extractor.sampleTime < 0) extractor.advance()
            var index = 1
            var previousStart = -1L
            var buffer = ByteBuffer.allocateDirect(256 * 1024)
            while (extractor.sampleTime >= 0) {
                checkCancelled()
                val startUs = extractor.sampleTime
                if (startUs <= previousStart) throw SplitError(context.getString(R.string.size_overlap))
                previousStart = startUs
                val file = File(directory, "part-${index++}.m4a")
                activeFile = file
                val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                var endUs = startUs
                var count = 0
                var estimatedBytes = 65_536L
                var lastTime = startUs
                var frameDuration = 23_220L
                try {
                    val track = muxer.addTrack(audio.format)
                    muxer.start()
                    val info = MediaCodec.BufferInfo()
                    while (extractor.sampleTime >= 0) {
                        checkCancelled()
                        val size = extractor.sampleSize
                        if (size > Int.MAX_VALUE || size < 0) throw SplitError(context.getString(R.string.invalid_frame))
                        if (estimatedBytes + size + 32 > maxBytes) break
                        if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size.toInt())
                        buffer.clear()
                        val read = extractor.readSampleData(buffer, 0)
                        if (read < 0) break
                        val time = extractor.sampleTime
                        if (count > 0) frameDuration = (time - lastTime).coerceAtLeast(1)
                        lastTime = time
                        info.set(0, read, time - startUs, if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        buffer.position(0)
                        buffer.limit(read)
                        muxer.writeSampleData(track, buffer, info)
                        estimatedBytes += read + 32L
                        count++
                        extractor.advance()
                    }
                    if (count == 0) throw SplitError(context.getString(R.string.large_frame))
                    endUs = if (extractor.sampleTime >= 0) extractor.sampleTime else max(audio.durationUs, lastTime + frameDuration)
                    muxer.stop()
                } finally { muxer.release() }
                if (file.length() > maxBytes) throw SplitError(context.getString(R.string.too_large))
                val eof = extractor.sampleTime < 0
                if (!eof && endUs - startUs <= overlapUs + frameDuration) {
                    throw SplitError(context.getString(R.string.size_overlap))
                }
                onSlice(Slice(file, startUs, endUs), if (eof) 1f else (endUs.toDouble() / max(audio.durationUs, endUs)).toFloat())
                file.delete()
                activeFile = null
                if (eof) break
                val nextStart = endUs - overlapUs
                extractor.seekTo(nextStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (extractor.sampleTime in 0 until nextStart) { checkCancelled(); extractor.advance() }
            }
        } finally {
            extractor.release()
            activeFile?.delete()
        }
    }

    private fun transcode(source: File, output: File, audio: Audio, progress: (Float) -> Unit) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.path)
            extractor.selectTrack(audio.track)
            val inputFormat = audio.format
            inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            val decodeInfo = MediaCodec.BufferInfo()
            val encodeInfo = MediaCodec.BufferInfo()
            var inputEnded = false
            var decodeEnded = false
            var encodeEnded = false
            var muxerTrack = -1
            var muxerStarted = false
            var pendingIndex = -1
            var pendingBuffer: ByteBuffer? = null
            var pendingTime = 0L
            var pendingFlags = 0
            var sampleRate = 0
            var channels = 0
            var samplesSent = 0L
            var lastActivity = System.nanoTime()
            while (!encodeEnded) {
                checkCancelled()
                var activity = false
                if (!inputEnded) {
                    val index = decoder.dequeueInputBuffer(0)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        buffer.clear()
                        val n = extractor.readSampleData(buffer, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(index, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        activity = true
                    }
                }
                if (!decodeEnded && pendingIndex < 0) {
                    val index = decoder.dequeueOutputBuffer(decodeInfo, 1000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (encoder != null) throw SplitError(context.getString(R.string.changed_format))
                        val pcm = decoder.outputFormat
                        sampleRate = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (channels !in 1..2) throw SplitError(context.getString(R.string.channels))
                        if (pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) && pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
                            throw SplitError(context.getString(R.string.pcm_format))
                        }
                        val format = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 1) 96_000 else 128_000)
                        }
                        encoder = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                            start()
                        }
                        muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        activity = true
                    } else if (index >= 0) {
                        pendingIndex = index
                        pendingFlags = decodeInfo.flags
                        pendingBuffer = decoder.getOutputBuffer(index)!!.apply {
                            position(decodeInfo.offset)
                            limit(decodeInfo.offset + decodeInfo.size)
                        }
                        pendingTime = decodeInfo.presentationTimeUs
                        activity = true
                    }
                }
                val enc = encoder
                if (pendingIndex >= 0 && enc != null) {
                    val index = enc.dequeueInputBuffer(1000)
                    if (index >= 0) {
                        val destination = enc.getInputBuffer(index)!!
                        destination.clear()
                        val pcm = pendingBuffer!!
                        val n = min(destination.remaining(), pcm.remaining()) / (channels * 2) * (channels * 2)
                        if (pcm.hasRemaining() && n == 0) throw SplitError(context.getString(R.string.pcm_frame))
                        val oldLimit = pcm.limit()
                        pcm.limit(pcm.position() + n)
                        destination.put(pcm)
                        pcm.limit(oldLimit)
                        val finished = !pcm.hasRemaining()
                        val eos = finished && pendingFlags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val time = samplesSent * 1_000_000 / sampleRate
                        enc.queueInputBuffer(index, 0, n, time, if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        samplesSent += n / (channels * 2)
                        if (finished) {
                            decoder.releaseOutputBuffer(pendingIndex, false)
                            pendingIndex = -1
                            pendingBuffer = null
                            if (eos) decodeEnded = true
                        }
                        progress((pendingTime.toDouble() / max(audio.durationUs, 1)).toFloat().coerceIn(0f, 1f))
                        activity = true
                    }
                }
                if (enc != null) {
                    val index = enc.dequeueOutputBuffer(encodeInfo, 1000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxerTrack = muxer!!.addTrack(enc.outputFormat)
                        muxer.start()
                        muxerStarted = true
                        activity = true
                    } else if (index >= 0) {
                        if (encodeInfo.size > 0 && encodeInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(muxerStarted)
                            val data = enc.getOutputBuffer(index)!!.apply {
                                position(encodeInfo.offset)
                                limit(encodeInfo.offset + encodeInfo.size)
                            }
                            muxer!!.writeSampleData(muxerTrack, data, encodeInfo)
                        }
                        encodeEnded = encodeInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        enc.releaseOutputBuffer(index, false)
                        activity = true
                    }
                }
                if (activity) lastActivity = System.nanoTime()
                else if (System.nanoTime() - lastActivity > 30_000_000_000L) throw SplitError(context.getString(R.string.timeout))
            }
            if (!muxerStarted) throw SplitError(context.getString(R.string.conversion_error))
            muxer!!.stop()
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            runCatching { decoder?.stop() }
            decoder?.release()
            runCatching { encoder?.stop() }
            encoder?.release()
            muxer?.release()
            extractor.release()
        }
    }
}
