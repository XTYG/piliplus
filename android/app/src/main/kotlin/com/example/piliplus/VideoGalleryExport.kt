package com.example.piliplus

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

internal object VideoGalleryExport {
    private const val CHANNEL = "com.example.piliplus/video_gallery"
    private const val MIME_TYPE = "video/mp4"
    private const val ALBUM = "PiliPlus"

    fun register(context: Context, messenger: BinaryMessenger) {
        val queue = messenger.makeBackgroundTaskQueue()
        MethodChannel(messenger, CHANNEL, StandardMethodCodec.INSTANCE, queue)
            .setMethodCallHandler { call, result ->
                if (call.method != "saveVideo") {
                    result.notImplemented()
                    return@setMethodCallHandler
                }

                val videoPath = call.argument<String>("videoPath")
                val audioPath = call.argument<String>("audioPath")
                val isDash = call.argument<Boolean>("isDash") == true
                val fileName = call.argument<String>("fileName")
                if (videoPath == null || fileName == null || !fileName.endsWith(".mp4") || File(fileName).name != fileName) {
                    result.error("invalid_arguments", null, null)
                    return@setMethodCallHandler
                }

                try {
                    val video = File(videoPath)
                    val audio = audioPath?.let(::File)
                    if (!video.isFile || video.length() == 0L ||
                        (audio != null && (!audio.isFile || audio.length() == 0L))
                    ) {
                        throw FileNotFoundException("Cache files were removed")
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        saveWithMediaStore(context, fileName, video, audio, isDash)
                        result.success(null)
                    } else {
                        saveToLegacyAlbum(context, fileName, video, audio, isDash, result)
                    }
                } catch (error: Exception) {
                    val code = when (error) {
                        is SecurityException -> "permission_denied"
                        is IllegalArgumentException -> "unsupported_media"
                        is FileNotFoundException -> "missing_file"
                        else -> "save_failed"
                    }
                    result.error(code, error.message, null)
                }
            }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun saveWithMediaStore(
        context: Context,
        fileName: String,
        video: File,
        audio: File?,
        isDash: Boolean,
    ) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$ALBUM")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Could not create a gallery entry")

        try {
            if (isDash) {
                val output = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Could not open gallery entry")
                output.use {
                    mux(video, audio, MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
                }
            } else {
                val output = resolver.openOutputStream(uri) ?: throw IOException("Could not open gallery entry")
                output.use { stream -> video.inputStream().use { it.copyTo(stream) } }
            }

            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, published, null, null) == 0) {
                throw IOException("Could not publish gallery entry")
            }
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToLegacyAlbum(
        context: Context,
        fileName: String,
        video: File,
        audio: File?,
        isDash: Boolean,
        result: MethodChannel.Result,
    ) {
        val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), ALBUM)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Could not create gallery directory")
        }

        val temp = File.createTempFile(".piliplus-", ".tmp", directory)
        try {
            if (isDash) {
                mux(video, audio, MediaMuxer(temp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
            } else {
                video.inputStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
            }

            var output = File(directory, fileName)
            var suffix = 1
            while (!output.createNewFile()) {
                output = File(directory, "${fileName.substringBeforeLast('.')} ($suffix).mp4")
                suffix++
            }

            try {
                if (!temp.renameTo(output)) throw IOException("Could not publish the exported video")
                MediaScannerConnection.scanFile(context, arrayOf(output.path), arrayOf(MIME_TYPE)) { _, uri ->
                    if (uri == null) {
                        output.delete()
                        result.error("save_failed", "Could not index the exported video", null)
                    } else {
                        result.success(null)
                    }
                }
            } catch (error: Exception) {
                output.delete()
                throw error
            }
        } finally {
            temp.delete()
        }
    }

    private fun mux(video: File, audio: File?, muxer: MediaMuxer) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = audio?.let { MediaExtractor() }
        try {
            val videoTrack = addTrack(videoExtractor, video, "video/", muxer)
            val audioTrack = if (audio != null && audioExtractor != null) {
                addTrack(audioExtractor, audio, "audio/", muxer)
            } else {
                null
            }
            require(
                videoExtractor.sampleTrackIndex >= 0 &&
                    (audioExtractor == null || audioExtractor.sampleTrackIndex >= 0),
            ) { "Empty media track" }

            val info = MediaCodec.BufferInfo()
            val inputSize = maxOf(1024 * 1024, videoTrack.maxInputSize, audioTrack?.maxInputSize ?: 0)
            var buffer = ByteBuffer.allocateDirect(inputSize)
            muxer.start()
            while (true) {
                val track = when {
                    audioTrack == null || audioTrack.extractor.sampleTrackIndex < 0 -> videoTrack
                    videoExtractor.sampleTrackIndex < 0 -> audioTrack
                    videoExtractor.sampleTime <= audioTrack.extractor.sampleTime -> videoTrack
                    else -> audioTrack
                }
                val extractor = track.extractor
                if (extractor.sampleTrackIndex < 0) break
                val flags = extractor.sampleFlags
                require(flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) { "Encrypted media track" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val size = extractor.sampleSize
                    require(size in 1..Int.MAX_VALUE.toLong()) { "Invalid sample size" }
                    if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect(size.toInt())
                }
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                require(size in 1..buffer.capacity()) { "Could not read a media sample" }
                val keyFrame = if (flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, extractor.sampleTime, keyFrame)
                muxer.writeSampleData(track.outputIndex, buffer, info)
                extractor.advance()
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            audioExtractor?.release()
            videoExtractor.release()
        }
    }

    private fun addTrack(extractor: MediaExtractor, file: File, type: String, muxer: MediaMuxer): Track {
        extractor.setDataSource(file.path)
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith(type) != true) continue
            if (type == "video/" && format.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
            }
            val maxInputSize = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            extractor.selectTrack(index)
            return Track(extractor, muxer.addTrack(format), maxInputSize)
        }
        throw IllegalArgumentException("Missing $type track")
    }

    private data class Track(val extractor: MediaExtractor, val outputIndex: Int, val maxInputSize: Int)
}
