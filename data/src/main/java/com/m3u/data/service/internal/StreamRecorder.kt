package com.m3u.data.service.internal

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TeeDataSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import kotlinx.coroutines.flow.MutableStateFlow
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference

private const val OUTPUT_BUFFER_BYTES = 64 * 1024
private const val TS_PACKET_BYTES = 188

// HLS segments are a few MB; anything larger is streamed straight to the file instead of buffered.
private const val MAX_BUFFERED_SEGMENT_BYTES = 32 * 1024 * 1024

/**
 * Saves the raw bytes of the stream the player is already downloading.
 * There is no second download and no re-encoding, so recording costs no extra data.
 */
internal class StreamRecorder(private val context: Context) {
    private val timber = Timber.tag("StreamRecorder")
    private val lock = Any()
    private var output: OutputStream? = null
    private var outputUri: Uri? = null
    private var bytesWritten = 0L

    // Sinks that are buffering a segment right now; guarded by [lock].
    private val bufferingSinks = mutableSetOf<RecordingDataSink>()

    val isRecording = MutableStateFlow(false)

    fun start(): Boolean {
        stop()
        // Android 10+ supports writing directly to the public Downloads folder
        // through MediaStore, without a storage permission or folder picker.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            timber.w("Recording needs Android 10 or newer")
            return false
        }
        var uri: Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "recording-${System.currentTimeMillis()}.ts")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp2t")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/m3u"
                )
            }
            val created = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: error("MediaStore refused to create the recording file")
            uri = created
            val stream = context.contentResolver.openOutputStream(created, "w")
                ?: error("Unable to open $created for writing")
            synchronized(lock) {
                output = BufferedOutputStream(stream, OUTPUT_BUFFER_BYTES)
                outputUri = created
                bytesWritten = 0L
            }
            isRecording.value = true
            true
        } catch (e: Exception) {
            timber.e(e, "Failed to start recording")
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            false
        }
    }

    fun stop() {
        val (finishedUri, written) = synchronized(lock) {
            // Keep what a still-downloading segment has received so far. It ends up at the very
            // end of the file, so a cut-off tail (trimmed to whole packets) cannot break playback.
            bufferingSinks.toList().forEach { it.flushPartial() }
            bufferingSinks.clear()
            val stream = output
            val result = outputUri to bytesWritten
            output = null
            outputUri = null
            bytesWritten = 0L
            try {
                stream?.flush()
                stream?.close()
            } catch (e: IOException) {
                timber.w(e, "Failed to close the recording file")
            }
            result
        }
        isRecording.value = false
        // Never leave an empty file behind (recording stopped before a single byte arrived).
        if (finishedUri != null && written == 0L) {
            runCatching { context.contentResolver.delete(finishedUri, null, null) }
        }
    }

    internal fun registerBuffering(sink: RecordingDataSink) {
        synchronized(lock) { bufferingSinks += sink }
    }

    internal fun unregisterBuffering(sink: RecordingDataSink) {
        synchronized(lock) { bufferingSinks -= sink }
    }

    /** Appends bytes as they arrive (continuous, non-segmented streams). */
    fun write(buffer: ByteArray, offset: Int, length: Int) {
        synchronized(lock) {
            val stream = output ?: return
            try {
                stream.write(buffer, offset, length)
                bytesWritten += length
            } catch (e: IOException) {
                abort(e)
            }
        }
    }

    /** Appends one complete segment; segments from different loaders never interleave. */
    fun commit(segment: ByteArrayOutputStream) {
        synchronized(lock) {
            val stream = output ?: return
            try {
                segment.writeTo(stream)
                bytesWritten += segment.size()
            } catch (e: IOException) {
                abort(e)
            }
        }
    }

    // Disk full or file gone: stop quietly instead of breaking playback. Caller holds [lock].
    private fun abort(e: IOException) {
        timber.e(e, "Recording stopped because writing failed")
        try {
            output?.close()
        } catch (_: IOException) {
        }
        output = null
        isRecording.value = false
    }
}

/**
 * [segmentAtomic] = true (HLS): every segment is buffered and only written once it was
 * downloaded completely. A segment that is cut short (quality switch, seek, channel change,
 * network error) is dropped instead of leaving half a segment in the middle of the file,
 * which is what made recordings unplayable after the first glitch. A segment that was already
 * downloading when recording started is skipped as a whole.
 *
 * [segmentAtomic] = false: one continuous connection, bytes are written as they arrive.
 */
internal class RecordingDataSink(
    private val recorder: StreamRecorder,
    private val segmentAtomic: Boolean,
) : DataSink {
    // close() and flushPartial() may run on different threads; whoever takes the buffer first
    // owns it, so a segment is never written twice.
    private val segment = AtomicReference<ByteArrayOutputStream?>(null)
    private var expectedLength = C.LENGTH_UNSET.toLong()
    private var passThrough = !segmentAtomic

    override fun open(dataSpec: DataSpec) {
        expectedLength = dataSpec.length
        passThrough = !segmentAtomic
        if (segmentAtomic && recorder.isRecording.value) {
            segment.set(ByteArrayOutputStream())
            recorder.registerBuffering(this)
        } else {
            segment.set(null)
        }
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (passThrough) {
            recorder.write(buffer, offset, length)
            return
        }
        val buffered = segment.get() ?: return
        if (buffered.size() + length > MAX_BUFFERED_SEGMENT_BYTES) {
            // Unusually large segment: write what we have and stream the rest directly.
            if (segment.compareAndSet(buffered, null)) {
                recorder.unregisterBuffering(this)
                recorder.commit(buffered)
                passThrough = true
                recorder.write(buffer, offset, length)
            }
            return
        }
        buffered.write(buffer, offset, length)
    }

    override fun close() {
        recorder.unregisterBuffering(this)
        val buffered = segment.getAndSet(null) ?: return
        val size = buffered.size()
        if (size == 0) return
        val complete = if (expectedLength != C.LENGTH_UNSET.toLong()) {
            size.toLong() == expectedLength
        } else {
            // Unknown length: a whole transport stream segment is a multiple of 188 bytes.
            size % TS_PACKET_BYTES == 0
        }
        if (complete) {
            recorder.commit(buffered)
        } else {
            Timber.tag("StreamRecorder")
                .w("Dropped an incomplete segment ($size of $expectedLength bytes)")
        }
    }

    /** Called when recording stops: saves the whole packets received so far. */
    fun flushPartial() {
        val buffered = segment.getAndSet(null) ?: return
        val bytes = buffered.toByteArray()
        val usable = bytes.size - bytes.size % TS_PACKET_BYTES
        if (usable > 0) recorder.write(bytes, 0, usable)
    }
}

/** For plain (non-HLS) streams such as a direct .ts link. */
internal class RecordingDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val recorder: StreamRecorder,
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        TeeDataSource(upstream.createDataSource(), RecordingDataSink(recorder, segmentAtomic = false))
}

/** For HLS: only the video segments are recorded, not playlists or keys. */
internal class RecordingHlsDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val recorder: StreamRecorder,
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource {
        val source = upstream.createDataSource()
        return if (dataType == C.DATA_TYPE_MEDIA) {
            TeeDataSource(source, RecordingDataSink(recorder, segmentAtomic = true))
        } else {
            source
        }
    }
}
