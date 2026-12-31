package com.authrec.record

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import com.authrec.EventLog
import java.nio.ByteBuffer

/**
 * "Compress": re-encodes a recording with a CPU encoder, the ones desktop tools like HandBrake use:
 * x265 (HEVC, the default), x264 (H.264, plays everywhere) or SVT-AV1 (AV1, smallest). The phone's
 * hardware decoder hands over each frame (P010 for our 10-bit recordings), the encoder works on
 * the CPU, the MP4 gets the result plus the original audio as it is. The original stays.
 *
 * Why software: the X14's hardware HEVC encoder needed 73 % of the size for the quality x265
 * reaches at ~10–16 % on grainy footage (VMAF against the original, owner's clips 2026-10-10).
 * The price is time and heat: the encoders keep every CPU core busy, so the job pauses itself while the
 * battery is at [HOT_C] or more and carries on at [COOL_C] (PowerKeeper kills apps at ~48 °C).
 *
 * And memory: the encoders look ahead over many frames, each some 75-115 MB at 4K, which froze the
 * phone until Android killed the app (X14, 2026-12-31: 4.2 GB). So they hold fewer above 2K (the
 * cpp files), a job that can't fit isn't started ([memoryNeeded]) and one that runs the phone out of
 * memory after all stops with a message.
 */
class SoftwareTranscoder(
    private val context: Context,
    private val source: Uri,
    private val sourceName: String,
    private val settings: Settings,
    private val onProgress: (Progress) -> Unit,
) {
    /** The formats Compress offers, with the encoder each uses. */
    enum class Format(val label: String) { HEVC("x265"), AVC("x264"), AV1("SVT-AV1") }

    /**
     * [format]: which encoder; [preset]: its effort (x265/x264 "veryfast" … "medium", SVT-AV1
     * "13" … "0"); [crf]: its quality target (lower = better, bigger; each encoder has its own
     * scale); [maxShare]: the most the video may take of the source's bitrate (0 = no limit), so
     * the copy is always clearly smaller: at high ISO the grain is noise the quality target would
     * keep at any cost (the owner's ISO 3200 night clip came out 110 % of its size at Balanced);
     * [tag]: for the file name; [bframes]: x265 only, -1 = the preset's.
     */
    data class Settings(val preset: String, val crf: Float, val tag: String, val bframes: Int = -1,
                        val format: Format = Format.HEVC, val maxShare: Float = 0f)

    /** [celsius]: the battery's temperature while it waits for the phone to cool down. */
    data class Progress(val fraction: Float, val cooling: Boolean, val celsius: Float = 0f)

    class Result(val uri: Uri?, val bytes: Long, val seconds: Float, val error: String?)

    @Volatile var cancelled = false

    fun run(): Result {
        val started = SystemClock.elapsedRealtime()
        val resolver = context.contentResolver
        var video: MediaExtractor? = null
        var audio: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: SoftwareEncoder? = null
        var outUri: Uri? = null
        var pfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        var muxing = false
        var bytes = 0L
        var frames = 0
        var error: String? = null
        val prefs = context.getSharedPreferences("authrec", Context.MODE_PRIVATE)
        running = true
        try {
            video = MediaExtractor().apply { setDataSource(context, source, null) }
            val vTrack = (0 until video.trackCount).first { video.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            video.selectTrack(vTrack)
            val inFormat = video.getTrackFormat(vTrack)
            audio = MediaExtractor().apply { setDataSource(context, source, null) }
            val aTrack = (0 until audio.trackCount).firstOrNull { audio.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            aTrack?.let { audio.selectTrack(it) }
            val audioFormat = aTrack?.let { audio.getTrackFormat(it) }

            val width = inFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = inFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 1L
            val fps = if (inFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) inFormat.getInteger(MediaFormat.KEY_FRAME_RATE) else 30

            // Decoded frames as YUV we can read: P010 for 10-bit sources where the decoder offers it.
            decoder = MediaCodec.createDecoderByType(inFormat.getString(MediaFormat.KEY_MIME)!!)
            val tenBit = Transcoder.isTenBit(inFormat)
            val p010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            val canP010 = tenBit && decoder.codecInfo.getCapabilitiesForType(inFormat.getString(MediaFormat.KEY_MIME)!!).colorFormats.contains(p010)
            inFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, if (canP010) p010 else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            decoder.configure(inFormat, null, null, 0)
            decoder.start()

            // SVT-AV1 holds its cap loosely (night clip 000637: 35 % → 36–43 % from run to run, 50 % →
            // 60 %; x265 ~10 % over), so it's aimed lower.
            val capScale = if (settings.format == Format.AV1) 0.85f else 1f
            val maxKbps = if (settings.maxShare > 0f) (sourceBitrate(durationUs) * settings.maxShare * capScale / 1000).toInt() else 0
            encoder = when (settings.format) {
                Format.HEVC -> X265Encoder(width, height, fps, 1, settings.preset, settings.crf, maxKbps, keyint = fps * 2, bframes = settings.bframes)
                Format.AVC -> X264Encoder(width, height, fps, settings.preset, settings.crf, maxKbps, keyint = fps * 2)
                Format.AV1 -> SvtAv1Encoder(width, height, fps, settings.preset, settings.crf, maxKbps, keyint = fps * 2)
            }

            val name = sourceName.removeSuffix(".mp4") + "_" + settings.tag + ".mp4"
            outUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AuthRec")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }) ?: error("MediaStore refused to create $name")
            // Stays only if Android ends the app before the job is done ([takeInterrupted]).
            prefs.edit().putString(PREF_PENDING, outUri.toString()).putString(PREF_PENDING_NAME, sourceName).commit()
            pfd = resolver.openFileDescriptor(outUri, "rw") ?: error("can't open $outUri")
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // A clip filmed with the phone upright carries a rotation; the copy must too.
            if (inFormat.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(inFormat.getInteger(MediaFormat.KEY_ROTATION))
            val videoTrack = muxer.addTrack(encoder.trackFormat)
            val audioTrack = audioFormat?.let { muxer.addTrack(it) } ?: -1
            muxer.start()
            muxing = true

            val out = ByteBuffer.allocateDirect(width * height * 3) // an I-frame never comes near raw size
            val info = MediaCodec.BufferInfo()
            val sample = MediaCodec.BufferInfo()
            val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
            var writtenUs = 0L
            var audioDone = audioTrack < 0

            fun writeVideo(size: Int) {
                if (size <= 0) return
                out.position(0)
                out.limit(size)
                sample.set(0, size, encoder.meta[0], if (encoder.meta[2] == 1L) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(videoTrack, out, sample)
                out.clear()
                bytes += size
                frames++
                writtenUs = maxOf(writtenUs, encoder.meta[0])
            }

            fun copyAudio(upToUs: Long) {
                while (!audioDone && audio.sampleTime in 0..upToUs) {
                    audioBuf.clear()
                    val n = audio.readSampleData(audioBuf, 0)
                    if (n < 0) break
                    sample.set(0, n, audio.sampleTime, if (audio.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(audioTrack, audioBuf, sample)
                    bytes += n
                    if (!audio.advance()) break
                }
                if (audio.sampleTime < 0) audioDone = true
            }

            // By what's written, mostly: the encoder takes in many frames before the first comes out, and
            // still has as many to do after the last went in (counted by input, a short clip "hung" at 99 %).
            var readUs = 0L
            fun report() = onProgress(Progress(((0.1f * readUs + 0.9f * writtenUs) / durationUs).coerceIn(0f, 1f), false))

            var inputDone = false
            var decodeDone = false
            var lastHeatCheck = 0L
            var fed = 0
            var lastDecoded = SystemClock.elapsedRealtime()
            while (!decodeDone) {
                if (cancelled) throw CancelledException()
                val now = SystemClock.elapsedRealtime()
                if (now - lastHeatCheck > 2000) {
                    lastHeatCheck = now
                    if (coolDownIfHot((0.1f * readUs + 0.9f * writtenUs) / durationUs)) lastDecoded = SystemClock.elapsedRealtime()
                }
                checkMemory(now)
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = video.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, video.sampleTime, 0)
                            video.advance()
                        }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        decodeDone = true
                    } else {
                        val image = decoder.getOutputImage(o) ?: error("the phone's decoder gave no picture")
                        image.use { writeVideo(encoder.encode(it, info.presentationTimeUs, out)) }
                        fed++
                        readUs = maxOf(readUs, info.presentationTimeUs)
                        report()
                    }
                    decoder.releaseOutputBuffer(o, false)
                    if (audioTrack >= 0) copyAudio(writtenUs)
                    lastDecoded = SystemClock.elapsedRealtime() // (after the encoder's share of the time)
                } else if (now - lastDecoded > DECODER_STALL_MS) {
                    error("the phone's decoder stopped after $fed frames")
                }
            }
            // The frames the encoder still holds for its look-ahead.
            while (true) {
                if (cancelled) throw CancelledException()
                checkMemory(SystemClock.elapsedRealtime())
                val size = encoder.drain(out)
                if (size == 0) break
                writeVideo(size)
                report()
            }
            // Never "saved" with frames missing: the copy might replace the original.
            check(frames == fed && fed > 0) { "only $frames of $fed frames came out" }
            if (audioTrack >= 0) copyAudio(Long.MAX_VALUE)
            onProgress(Progress(1f, false))
        } catch (e: CancelledException) {
            error = "cancelled"
        } catch (e: Exception) {
            Log.w(TAG, "compress failed", e)
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.close() }
            video?.release()
            audio?.release()
            val muxError = runCatching { if (muxing) muxer?.stop() }.exceptionOrNull()
            runCatching { muxer?.release() }
            runCatching { pfd?.close() }
            if (error == null && muxError != null) error = "muxer: ${muxError.message}"
            outUri?.let { uri ->
                if (error == null) resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                else runCatching { resolver.delete(uri, null, null) }
            }
            prefs.edit().remove(PREF_PENDING).remove(PREF_PENDING_NAME).apply()
            running = false
        }
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000f
        EventLog.log("Compress $sourceName → ${settings.format.label} ${settings.preset} crf ${settings.crf}" +
            (if (settings.maxShare > 0f) " max ${(settings.maxShare * 100).toInt()} %" else "") + ": " +
            (error ?: "${bytes / 1_000_000} MB, $frames frames in ${"%.1f".format(seconds)} s") +
            (if (leastFree < Long.MAX_VALUE) ", at least ${leastFree / 1_000_000} MB of memory left" else ""))
        return Result(if (error == null) outUri else null, bytes, seconds, error)
    }

    /**
     * Stops the job when the phone has had next to no memory left for [LOW_MEMORY_MS]: from there it only gets
     * slower until Android kills the app, and other apps before it. (Checked between frames.)
     */
    private fun checkMemory(now: Long) {
        if (now - lastMemoryCheck < 1000) return
        lastMemoryCheck = now
        val free = freeMemory(context)
        leastFree = minOf(leastFree, free)
        if (free > LOW_MEMORY_BYTES) lowSince = 0L
        else if (lowSince == 0L) lowSince = now
        else if (now - lowSince > LOW_MEMORY_MS) error("stopped, the phone ran out of memory. Close other apps, or try H.264 (it needs the least)")
    }
    private var lastMemoryCheck = 0L
    private var lowSince = 0L
    private var leastFree = Long.MAX_VALUE

    /** Waits while the battery is hot (the encoder can't be slowed, only paused); cancelling still works. True if it had to. */
    private fun coolDownIfHot(fraction: Float): Boolean {
        if (batteryC() < HOT_C) return false
        EventLog.log("Compress paused: battery ${"%.1f".format(batteryC())} °C")
        while (batteryC() > COOL_C) {
            onProgress(Progress(fraction, true, batteryC()))
            for (i in 0 until 8) {
                if (cancelled) throw CancelledException()
                Thread.sleep(250)
            }
        }
        onProgress(Progress(fraction, false))
        return true
    }

    /** The source's bitrate: its file size over its length (the audio is a rounding error). */
    private fun sourceBitrate(durationUs: Long): Long {
        val bytes = context.contentResolver.openFileDescriptor(source, "r")?.use { it.statSize } ?: 0L
        return bytes * 8 * 1_000_000 / durationUs.coerceAtLeast(1)
    }

    private fun batteryC(): Float =
        (context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f

    private class CancelledException : Exception()

    companion object {
        private const val TAG = "AuthRec"
        /**
         * Battery °C at which compressing pauses, and at which it carries on. (44 and 40 until 2026-12-31: a phone
         * on its charger takes a quarter of an hour from one to the other, or never gets there.)
         */
        const val HOT_C = 45f
        const val COOL_C = 42.5f

        /** Under this much free for this long, the job stops ([checkMemory]); at 0.6-0.8 GB the X14 began to stand still. */
        private const val LOW_MEMORY_BYTES = 450_000_000L
        private const val LOW_MEMORY_MS = 4000L
        /** The decoder has given nothing for this long though it was asked: it won't any more. */
        private const val DECODER_STALL_MS = 20_000L

        private const val PREF_PENDING = "compressPending"
        private const val PREF_PENDING_NAME = "compressPendingName"
        /** A job is at work in this process, also one whose screen is gone and that's just stopping. */
        @Volatile private var running = false

        /** What Android could give an app now without killing anything the user sees. */
        fun freeMemory(context: Context): Long = ActivityManager.MemoryInfo()
            .also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.availMem

        /**
         * About how much memory a job takes, by bytes per pixel as measured on the X14 (2026-12-31) with each
         * encoder's settings for the frame's size (the limit is LEAN_ABOVE_PIXELS in cpp/codec_util.h).
         */
        fun memoryNeeded(format: Format, width: Int, height: Int): Long {
            val pixels = width.toLong() * height
            val lean = pixels > 5_000_000
            return 200_000_000L + pixels * when (format) {
                Format.HEVC -> if (lean) 205 else 330
                Format.AVC -> if (lean) 130 else 255
                Format.AV1 -> if (lean) 170 else 760
            }
        }

        /**
         * The clip whose compression Android ended together with the app, or null; asked for once. Its unfinished
         * copy, which nothing lists, is deleted.
         */
        fun takeInterrupted(context: Context): String? {
            if (running) return null
            val prefs = context.getSharedPreferences("authrec", Context.MODE_PRIVATE)
            val uri = prefs.getString(PREF_PENDING, null) ?: return null
            val name = prefs.getString(PREF_PENDING_NAME, null)
            prefs.edit().remove(PREF_PENDING).remove(PREF_PENDING_NAME).apply()
            runCatching { context.contentResolver.delete(Uri.parse(uri), MediaStore.Video.Media.IS_PENDING + "=1", null) } // (never a finished one)
            return name
        }
    }
}
