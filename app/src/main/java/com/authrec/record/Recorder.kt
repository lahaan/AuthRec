package com.authrec.record

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.authrec.EventLog
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

enum class VideoCodec(val label: String, val mime: String, val profile: Int, val tenBit: Boolean) {
    HEVC_10("HEVC 10-bit", MediaFormat.MIMETYPE_VIDEO_HEVC, CodecProfileLevel.HEVCProfileMain10, true),
    HEVC_8("HEVC 8-bit", MediaFormat.MIMETYPE_VIDEO_HEVC, CodecProfileLevel.HEVCProfileMain, false),
    AVC_8("H.264 8-bit", MediaFormat.MIMETYPE_VIDEO_AVC, CodecProfileLevel.AVCProfileHigh, false),
}

data class RecordConfig(
    val codec: VideoCodec,
    val bitrateMbps: Int,
    val fps: Int,
    val audio: Boolean,
    /** Clock of the camera's frame timestamps, so audio can be put on the same timeline. */
    val timestampsAreBoottime: Boolean,
    /**
     * Degrees (0/90/180/270) players turn the picture clockwise: the frames are always the
     * landscape screen's image, so a clip filmed with the phone upright says so here.
     */
    val orientationHint: Int = 0,
    /** Ask the encoder for more speed than the frame rate needs ([Recorder.pace]): for a caller that tries a clip failing at its start again without. */
    val headroom: Boolean = false,
)

/**
 * Hardware video encoder fed through an input [Surface] (the GL thread draws frames into it),
 * plus optional AAC audio from the camcorder mic, muxed to an MP4 in Movies/AuthRec via
 * MediaStore so it shows up in the gallery.
 *
 * Timeline: video pts = frame timestamp − first frame timestamp (the renderer reports the
 * first one through [onFirstVideoFrame]); audio is timestamped on the same clock and anything
 * captured before the first video frame is dropped, so both tracks start together.
 *
 * Pre-roll: the renderer feeds the encoder from the moment REC is pressed, but nothing is kept
 * until [commit] (about a second later): the encoder's input buffers (~50 MB each at 4K) got
 * allocated on first use and froze the GL thread for 100+ ms at a time ([makeBuffers] has them
 * made beside it), and its rate control starts with oversized frames, which together cost some
 * clips 1–15 frames in their first seconds. All of that now happens before the clip begins.
 *
 * The file always starts on a key frame, and frames the encoder hands over in several pieces
 * (BUFFER_FLAG_PARTIAL_FRAME) are joined back into one sample. Clips from the Xiaomi 15 Ultra
 * started with up to a second of green blocks, the look of a decoder that never got a whole
 * first key frame; the X14's encoder delivers its 4.6 MB first frame in one buffer, so it never
 * showed there. If leading frames have to be dropped, both tracks are shifted to start at the
 * first key frame so sound stays in sync.
 */
class Recorder(context: Context, val config: RecordConfig, val width: Int, val height: Int) {

    val inputSurface: Surface
    val uri: Uri
    /** Frames a second the encoder was asked to keep up with; 0: it took no such setting. */
    val pace: Int

    private val resolver = context.contentResolver
    /** Video encoder callbacks and all muxer access run on this thread. */
    private val thread = HandlerThread("encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val videoCodec: MediaCodec
    private val pfd: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private val audio: AudioCapture?

    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    /** Samples that arrive before every track's format is known (the muxer can't start yet). */
    private val pending = ArrayList<Triple<Boolean, ByteBuffer, MediaCodec.BufferInfo>>()
    private var videoDone = false
    private var audioDone = false
    private var finished = false

    /**
     * Runs on the recorder's thread when the video encoder fails (the recording is over): until
     * then a failed clip kept "recording" nothing until the user stopped it.
     */
    @Volatile var onFailed: ((String) -> Unit)? = null
    /**
     * Why the recording broke (encoder error, muxer refusing a sample), set on the recorder's
     * thread. The codec and its input Surface stay until [stop]: releasing them at once pulled the
     * Surface from under the GL thread, which may still be drawing a frame into it.
     */
    private var failure: String? = null
    private var onFinished: ((Result) -> Unit)? = null
    private var result: Result? = null

    @Volatile private var firstVideoNs = -1L

    var bytesWritten = 0L
        private set
    var framesWritten = 0
        private set

    data class Result(val uri: Uri, val frames: Int, val bytes: Long, val audio: Boolean, val error: String?)

    private val codecName: String
    private val hevc = config.codec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC
    /** Pieces of a frame delivered in several buffers, joined on the encoder thread. */
    private var partial: ByteBuffer? = null
    private var partialFlags = 0
    private var partialPieces = 0
    /** Encoder pts of the first key frame written; both tracks are shifted so it lands at 0. */
    private var startUs = -1L
    /** What the encoder did, for the event log (Send diagnostics). */
    @Volatile private var outputsSeen = 0

    /** The video encoder has put out something (config or a frame) since it started. */
    val producedOutput get() = outputsSeen > 0
    /** The renderer has drawn at least one frame for the encoder. */
    val gotFrames get() = firstVideoNs >= 0
    private val firstOutputs = StringBuilder()
    private var outputCapacity = 0
    private var framesJoined = 0
    private var leadingDropped = 0
    private var configWithSlices = 0
    /** Encoder pts from which frames count (see [commit]); -1 while pre-rolling. */
    private var commitUs = -1L
    private var prerollFrames = 0

    private val videoCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // surface input

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            // A recording stopped at once (e.g. retried in 8-bit) has released the muxer by now.
            if (finished || failure != null) return
            videoTrack = muxer.addTrack(format)
            maybeStartMuxer()
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (finished) return
            if (failure != null) {
                runCatching { codec.releaseOutputBuffer(index, false) }
                return
            }
            val buf = codec.getOutputBuffer(index)
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) framesOut++
            if (outputsSeen++ < 4) {
                outputCapacity = maxOf(outputCapacity, buf?.capacity() ?: 0)
                firstOutputs.append(" [${flagNames(info.flags)} ${info.size / 1024} KB]")
            }
            if (buf != null && info.size > 0) onVideoData(buf, info)
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                videoDone = true
                maybeFinish()
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "video encoder error", e)
            fail("video encoder error: ${e.diagnosticInfo}")
        }
    }

    init {
        val name = "AuthRec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AuthRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }) ?: error("MediaStore refused to create $name")
        pfd = resolver.openFileDescriptor(uri, "rw") ?: error("can't open $uri")
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (config.orientationHint != 0) muxer.setOrientationHint(config.orientationHint)

        val info = hardwareEncoder(config.codec.mime) ?: error("no hardware ${config.codec.label} encoder")
        val maxBitrate = info.getCapabilitiesForType(config.codec.mime).videoCapabilities?.bitrateRange?.upper ?: Int.MAX_VALUE
        val format = videoFormat(config.codec.mime, config.codec.profile, width, height,
            (config.bitrateMbps * 1_000_000).coerceAtMost(maxBitrate), config.fps)
        codecName = info.name
        videoCodec = MediaCodec.createByCodecName(info.name)
        if (debugOptions.isNotEmpty()) {
            Log.i(TAG, "Encoder's own parameters: " + runCatching { videoCodec.supportedVendorParameters }.getOrElse { listOf(it.toString()) }.joinToString(" "))
            debugOptions.split(',').forEach { o ->
                val (key, value) = o.split('=', limit = 2).takeIf { it.size == 2 } ?: return@forEach
                value.toIntOrNull()?.let { format.setInteger(key, it) } ?: format.setString(key, value)
            }
            EventLog.log("Encoder options: $debugOptions")
        }
        videoCodec.setCallback(videoCallback, handler)
        // Before the encoder starts: its callbacks ask whether there will be a sound track.
        audio = if (config.audio) {
            runCatching { AudioCapture() }
                .onFailure { Log.w(TAG, "audio unavailable, recording video only", it) }
                .getOrNull()
        } else {
            null
        }
        if (audio == null) audioDone = true

        // Realtime, and at a pace: Qualcomm's encoders set their clocks from these, and without
        // them a heavy frame (4096×3072 10-bit with grain) could leave it behind the camera, the
        // GL thread blocked on its input and the camera's buffers running out (2026-10-15 crashes).
        // An encoder that doesn't take the pace, or doesn't start at it, gets the frame rate's own,
        // then the plain settings.
        var surface: Surface? = null
        var asked = 0
        for (rate in if (debugPace < 0) listOf(0) else listOf(paceFor(info, config, width, height), config.fps, 0).distinct()) {
            val f = if (rate == 0) format else MediaFormat(format).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
            }
            try {
                videoCodec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = videoCodec.createInputSurface()
                videoCodec.start()
                asked = rate
                break
            } catch (e: Exception) {
                if (rate == 0) { // not at all: nothing of it stays behind, the next clip may go another way
                    runCatching { videoCodec.release() }
                    audio?.release()
                    runCatching { muxer.release() }
                    pfd.close()
                    runCatching { resolver.delete(uri, null, null) }
                    thread.quitSafely()
                    throw e
                }
                EventLog.log("The encoder didn't start in realtime at $rate fps: trying with less", e)
                surface?.release()
                videoCodec.reset()
                videoCodec.setCallback(videoCallback, handler)
                handler.post { failure = null } // an error it reported on the way isn't the next try's
            }
        }
        pace = asked
        inputSurface = surface!!
        audio?.start()
        Log.i(TAG, "Recording ${config.codec.label} ${width}x$height @ ${config.fps} fps, ${config.bitrateMbps} Mbps " +
            "with ${info.name} paced for $pace fps, audio ${if (audio != null) "on" else "off"} → $name")
    }

    /**
     * Has all the encoder's input buffers made now, on a thread of their own: 8 to 10, at 4K of
     * 50 MB each. The first draws into [inputSurface] used to make them one by one, 80–110 ms each:
     * the viewfinder stood still for most of the pre-roll, and one more inside the clip cost frames
     * (X14, 2026-12-22; together they take half a second). For the renderer, once its GL surface is
     * on [inputSurface]: that says what kind of buffer. Android calls it a hint: where a phone
     * doesn't take it, they come with the draws as before.
     */
    fun makeBuffers() {
        if (!buffersAhead) return
        thread(name = "encoder buffers") {
            runCatching {
                System.loadLibrary("authrec_raw")
                allocate(inputSurface)
            }.onFailure { Log.w(TAG, "encoder buffers not made ahead", it) }
        }
    }

    private external fun allocate(surface: Surface)

    /** The renderer calls this with the sensor timestamp of the first frame it encodes. */
    fun onFirstVideoFrame(timestampNs: Long) {
        firstVideoNs = timestampNs
        countFromNow()
    }

    /** A frame has gone to the encoder (GL thread). */
    fun frameGiven() { framesIn++ }

    /** Frames the encoder was given and has put out, and how many and when as [crawls] began to count. */
    @Volatile private var framesIn = 0
    @Volatile private var framesOut = 0
    @Volatile private var countedOut = 0
    @Volatile private var countedMs = 0L

    /** [crawls] looks at what comes out from now on. */
    fun countFromNow() {
        countedOut = framesOut
        countedMs = SystemClock.elapsedRealtime()
    }

    /**
     * The encoder puts out less than a third of the frame rate, with a queue in front of it (so it isn't
     * the camera or the GPU that is slow): at 4096×3072 the Xiaomi 12's runs at full speed while the
     * phone is cool, and hot (from about 40 °C of battery) takes three or four frames a second or none at all (2026-12-25).
     */
    fun crawls(): Boolean {
        val s = (SystemClock.elapsedRealtime() - countedMs) / 1000.0
        if (debugCrawl > 0 && startUs >= 0 && framesIn > debugCrawl * config.fps) return true
        return gotFrames && s > 0.4 && framesIn - framesOut >= QUEUE && framesOut - countedOut < s * config.fps / 3
    }

    /**
     * The clip's pauses (see [pause]): the renderer and the audio drop what falls inside one and
     * move what comes after back by the time paused, so the file plays on without a gap.
     */
    val pauses = PauseTimeline()

    /** Now, on the clock the camera's frames (and the audio) are timestamped with. */
    private fun clockNs() = if (config.timestampsAreBoottime) SystemClock.elapsedRealtimeNanos() else System.nanoTime()

    /**
     * Pauses the clip: what the camera and the mic capture from now on isn't recorded until
     * [resume]. The encoder keeps running (no new start-up, no warm-up), it just gets nothing.
     */
    fun pause() = pauses.pause(clockNs())

    /** Records again; the first frame after the pause is a key frame (handy for cutting there). */
    fun resume() {
        pauses.resume(clockNs())
        handler.post {
            if (!finished) runCatching { videoCodec.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        }
    }

    /**
     * Ends the pre-roll: the clip starts at the first key frame from the frame with sensor time
     * [timestampNs] on (one is requested now). Called from the GL thread before that frame is drawn.
     */
    fun commit(timestampNs: Long) = handler.post {
        commitUs = ((timestampNs - firstVideoNs) / 1000).coerceAtLeast(0)
        requestKeyFrame()
        handler.postDelayed(askAgain, SYNC_RETRY_FRAMES * 1000L / config.fps)
    }

    private fun requestKeyFrame() {
        runCatching { videoCodec.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /**
     * No key frame a few frames after [commit]: asked for with every frame until one is out. A request
     * counts for the frame the encoder takes next, and one with a queue in front of it (the Xiaomi 12's at a clip's
     * start) spent it on a frame from before the clip: asked every fourth frame after that, its clips
     * began 8–16 frames late (2026-12-25). The X14's encoder sometimes lets a request pass, too.
     */
    private val askAgain = object : Runnable {
        override fun run() {
            if (finished || failure != null || startUs >= 0) return
            requestKeyFrame()
            handler.postDelayed(this, 1000L / config.fps)
        }
    }

    /** Call once the last frame has been drawn into [inputSurface]. [discard]: it was all pre-roll, and an encoder that fell behind needn't get through what waits in it (3 s on the Xiaomi 12). */
    fun stop(discard: Boolean = false, onFinished: (Result) -> Unit) = handler.post {
        result?.let { // already ended
            onFinished(it)
            thread.quitSafely()
            return@post
        }
        this.onFinished = onFinished
        failure?.let { // the GL thread has let go of the Surface by now: release everything
            finish(it)
            return@post
        }
        audio?.stop()
        if (discard) {
            finish("cancelled")
            return@post
        }
        runCatching { videoCodec.signalEndOfInputStream() }.onFailure { finish("signalEndOfInputStream: ${it.message}") }
        // Safety net in case an encoder never reports end of stream.
        handler.postDelayed({ finish("encoder didn't finish in time") }, 4000)
    }

    /**
     * One encoder output buffer with data (encoder thread). Joins partial frames, skips parameter
     * sets (the muxer has them from the output format) and anything before the first key frame.
     */
    private fun onVideoData(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        var flags = info.flags
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            // Normally just VPS/SPS/PPS; an encoder that tucks the first frame in with them would
            // otherwise lose it.
            if (!Nal.hasSlice(buf, info.offset, info.size, hevc)) return
            configWithSlices++
            flags = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG.inv()
        }
        if (debugSplitFrames && flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0 && info.size > 1) {
            // Debug: pretend the encoder delivered this frame in two pieces.
            val half = info.size / 2
            onVideoPiece(buf, info.offset, half, flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME, info.presentationTimeUs)
            onVideoPiece(buf, info.offset + half, info.size - half, flags, info.presentationTimeUs)
            return
        }
        onVideoPiece(buf, info.offset, info.size, flags, info.presentationTimeUs)
    }

    private fun onVideoPiece(buf: ByteBuffer, offset: Int, size: Int, pieceFlags: Int, ptsUs: Long) {
        var flags = pieceFlags
        var data = buf
        var dataOffset = offset
        var dataSize = size
        if (flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0 || partial != null) {
            partial = append(partial, buf, offset, size)
            partialFlags = partialFlags or flags
            partialPieces++
            if (flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0) return // more to come
            val whole = partial!!.also { it.flip() }
            flags = partialFlags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME.inv()
            if (partialPieces > 1) framesJoined++
            partial = null
            partialFlags = 0
            partialPieces = 0
            data = whole
            dataOffset = 0
            dataSize = whole.remaining()
        }
        if (startUs < 0) {
            if (commitUs < 0 || ptsUs < commitUs) {
                prerollFrames++ // encoded only to get the encoder (and GPU) going
                return
            }
            val key = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || Nal.isKeyFrame(data, dataOffset, dataSize, hevc)
            if (key) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME // the muxer marks sync samples by this flag
            if (debugDropFirstKey && key && leadingDropped == 0) {
                leadingDropped++ // debug: as if the first key frame had been lost
                return
            }
            // An encoder that never flags key frames shouldn't cost the whole recording.
            if (!key && leadingDropped < 3 * config.fps) {
                leadingDropped++
                return
            }
            startUs = ptsUs
            maybeStartMuxer()
        }
        writeSample(video = true, data, MediaCodec.BufferInfo().apply {
            set(dataOffset, dataSize, ptsUs, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        })
        framesWritten++
    }

    private fun maybeStartMuxer() {
        if (muxerStarted || videoTrack < 0 || (audio != null && audioTrack < 0) || startUs < 0) return
        muxer.start()
        muxerStarted = true
        pending.forEach { (video, buf, info) -> writeSample(video, buf, info) }
        pending.clear()
    }

    /** Samples carry encoder pts; the muxer gets them shifted so the first key frame is at 0. */
    private fun writeSample(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (!muxerStarted) {
            // Keep a copy; the codec reuses its buffer once released.
            pending += Triple(video, copyOf(buf, info), MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) })
            return
        }
        val pts = info.presentationTimeUs - startUs
        if (pts < 0) return // sound from before the first key frame
        if (failure != null) return
        // The muxer throws on what it won't take (a track it stopped, say); on this thread that
        // would take the app down mid-recording.
        runCatching {
            muxer.writeSampleData(if (video) videoTrack else audioTrack, buf,
                MediaCodec.BufferInfo().apply { set(info.offset, info.size, pts, info.flags) })
        }.onFailure { return fail("muxer refused a ${if (video) "video" else "audio"} sample: ${it.message}") }
        bytesWritten += info.size
    }

    /** The recording can't go on: say so once (event log, [onFailed]); [stop] then cleans up. */
    private fun fail(why: String) {
        if (finished || failure != null) return
        failure = why
        EventLog.log("Recording failed: $why")
        onFailed?.invoke(why)
    }

    private fun maybeFinish() {
        if (videoDone && audioDone) finish(null)
    }

    private fun finish(error: String?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        audio?.release()
        runCatching { videoCodec.stop() }
        videoCodec.release()
        inputSurface.release()
        val muxError = runCatching { if (muxerStarted) muxer.stop() }.exceptionOrNull()
        runCatching { muxer.release() }
        pfd.close()
        // Nothing usable was written (no frames, or no key frame): don't leave an empty clip in the gallery.
        if (muxerStarted) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } else {
            runCatching { resolver.delete(uri, null, null) }
        }
        val err = error ?: muxError?.let { "muxer: ${it.message}" } ?: if (!muxerStarted) "no video was recorded" else null
        Log.i(TAG, "Recording finished: $framesWritten frames, ${bytesWritten / 1_000_000} MB${err?.let { ", error: $it" } ?: ""}")
        EventLog.log("Encoder $codecName: first outputs$firstOutputs, output buffers ${outputCapacity / 1024} KB, " +
            "$prerollFrames pre-roll frames" +
            (if (framesJoined > 0) ", $framesJoined frames joined from pieces" else "") +
            (if (leadingDropped > 0) ", $leadingDropped frames before the first key frame dropped" else "") +
            (if (configWithSlices > 0) ", $configWithSlices config buffers held picture data" else "") +
            (if (startUs < 0) ", no key frame seen" else ""))
        val r = Result(uri, framesWritten, bytesWritten, audio != null, err)
        result = r
        onFinished?.let {
            it(r)
            thread.quitSafely() // otherwise stop() still needs this thread to deliver the result
        }
    }

    /** Mic → AAC on its own thread; encoded packets are copied over to the muxer thread. */
    private inner class AudioCapture {
        private val sampleRate = 48_000
        private val channels = 2
        private val record: AudioRecord
        private val codec: MediaCodec
        @Volatile private var running = false
        private var worker: Thread? = null

        init {
            val channelMask = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            @SuppressLint("MissingPermission") // CameraActivity only enables audio with RECORD_AUDIO granted
            val r = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
            check(r.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
            record = r
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        fun start() {
            running = true
            codec.start()
            record.startRecording()
            worker = thread(name = "audio") { loop() }
        }

        fun stop() {
            running = false
        }

        fun release() {
            running = false
            worker?.join(1000)
            runCatching { record.stop() }
            record.release()
            runCatching { codec.stop() }
            codec.release()
        }

        private fun loop() {
            val bytesPerFrame = 2 * channels
            val chunk = ByteArray(4096)
            val ts = AudioTimestamp()
            val timebase = if (config.timestampsAreBoottime) AudioTimestamp.TIMEBASE_BOOTTIME else AudioTimestamp.TIMEBASE_MONOTONIC
            var framesRead = 0L
            val info = MediaCodec.BufferInfo()
            var eosQueued = false
            var nextUs = 0L

            while (true) {
                if (!eosQueued) {
                    val n = record.read(chunk, 0, chunk.size)
                    if (n < 0) Thread.sleep(5) // a read error, not data: don't spin on it
                    if (n > 0) {
                        // Capture time of this chunk's first sample, on the camera's clock.
                        val startNs = if (record.getTimestamp(ts, timebase) == AudioRecord.SUCCESS) {
                            ts.nanoTime + (framesRead - ts.framePosition) * 1_000_000_000L / sampleRate
                        } else {
                            val now = if (config.timestampsAreBoottime) SystemClock.elapsedRealtimeNanos() else System.nanoTime()
                            now - (n / bytesPerFrame) * 1_000_000_000L / sampleRate
                        }
                        framesRead += n / bytesPerFrame
                        val first = firstVideoNs
                        val paused = if (first >= 0 && startNs >= first) pauses.shift(startNs) else null
                        if (paused != null) {
                            // The two clocks above can disagree by a chunk: never step back in
                            // time (the muxer stops a track whose timestamps go backwards).
                            val ptsUs = maxOf((startNs - first - paused) / 1000, nextUs)
                            if (queue(chunk, n, ptsUs, 0)) nextUs = ptsUs + (n / bytesPerFrame) * 1_000_000L / sampleRate
                        }
                    }
                    // Until it's taken: a lost end of stream left this loop waiting for good.
                    if (!running) eosQueued = queue(chunk, 0, nextUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                if (drain(info, if (eosQueued) 10_000 else 0)) break
            }
            handler.post {
                audioDone = true
                maybeFinish()
            }
        }

        /** False if the encoder had no room (backed up; dropping a chunk beats stalling the mic). */
        private fun queue(data: ByteArray, size: Int, ptsUs: Long, flags: Int): Boolean {
            val idx = codec.dequeueInputBuffer(20_000)
            if (idx < 0) return false
            codec.getInputBuffer(idx)!!.apply { clear(); put(data, 0, size) }
            codec.queueInputBuffer(idx, 0, size, ptsUs, flags)
            return true
        }

        /** Moves finished AAC packets to the muxer thread; returns true at end of stream. */
        private fun drain(info: MediaCodec.BufferInfo, timeoutUs: Long): Boolean {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        handler.post {
                            // Stopped within a moment of starting: the muxer is released, and adding
                            // a track to it crashed the app (Xiaomi 12, a 10-bit start retried in 8-bit).
                            if (finished) return@post
                            audioTrack = muxer.addTrack(format)
                            maybeStartMuxer()
                        }
                    }
                    idx < 0 -> return false
                    else -> {
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0) {
                            val copy = copyOf(codec.getOutputBuffer(idx)!!, info)
                            val ci = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
                            handler.post { if (!finished) writeSample(video = false, copy, ci) }
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                    }
                }
            }
        }
    }

    companion object {
        @Volatile private var capsLogged = false

        /**
         * [w]×[h] scaled down (same shape, multiples of 16) to fit inside [maxW]×[maxH]: the size
         * nearly every phone's encoder takes (3840/4096×2160), for when one silently fails on more.
         */
        fun fitInside(w: Int, h: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
            if (w <= maxW && h <= maxH) return w to h
            val s = minOf(maxW.toFloat() / w, maxH.toFloat() / h)
            return (Math.floor(w * s / 16.0).toInt() * 16) to (Math.floor(h * s / 16.0).toInt() * 16)
        }

        /** The encoder settings every recording uses (and RecordingCheck tests). */
        fun videoFormat(mime: String, profile: Int, width: Int, height: Int, bitrate: Int, fps: Int): MediaFormat =
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, profile)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                // Tag as plain SDR Rec.709 so players don't apply HDR tone mapping to log footage.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }

        /**
         * The pace a clip asks its encoder for: twice the frame rate, to 60 at most and as far as
         * the encoder is declared for that at this size. What comes out is the same to the byte
         * (X14, the same frames encoded at both paces), it only gets through a frame sooner. At the
         * frame rate itself the X14's took 32–33 ms for each of the 0.6x's and 2.6x's grainier
         * frames on a warm phone, so what piled up at a clip's start (frames of 3–4 MB) never went
         * away: all its input buffers stayed inside, and the GL thread waited ~20 ms a frame for
         * one to come back, for the whole clip (30–35 ms a frame, up to 10 lost in 7 s; at twice
         * the pace 11–14 ms). Only Qualcomm's, where that is known.
         */
        private fun paceFor(info: MediaCodecInfo, config: RecordConfig, w: Int, h: Int): Int {
            if (!config.headroom) return config.fps
            if (debugPace > 0) return debugPace
            if (!info.name.startsWith("c2.qti.") && !info.name.startsWith("OMX.qcom.")) return config.fps
            val most = runCatching {
                info.getCapabilitiesForType(config.codec.mime).videoCapabilities.getSupportedFrameRatesFor(w, h).upper.toInt()
            }.getOrDefault(config.fps)
            return minOf(config.fps * 2, 60, most).coerceAtLeast(config.fps)
        }

        /** The phone's hardware encoder for [mime] (the one recordings use). */
        fun hardwareEncoder(mime: String): MediaCodecInfo? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            it.isEncoder && it.isHardwareAccelerated && !it.isAlias && mime in it.supportedTypes
        }

        /**
         * [w]×[h] scaled down (same shape, multiples of 16) until the hardware encoder for [mime]
         * takes it at [fps]. The Xiaomi 12's HEVC encoder is declared for at most 4096×2176: it
         * accepted 4096×3072 and then put out nothing (2026-10-11). Unchanged if the phone doesn't say.
         */
        fun fitToEncoder(mime: String, w: Int, h: Int, fps: Int): Pair<Int, Int> {
            val caps = runCatching { hardwareEncoder(mime)?.getCapabilitiesForType(mime)?.videoCapabilities }.getOrNull()
                ?: return w to h
            if (!capsLogged) {
                capsLogged = true
                EventLog.log("Encoder for $mime: widths ${caps.supportedWidths}, heights ${caps.supportedHeights}, " +
                    "${w}x$h supported: ${runCatching { caps.areSizeAndRateSupported(w, h, fps.toDouble()) }.getOrNull()}")
            }
            fun ok(cw: Int, ch: Int) = runCatching { caps.areSizeAndRateSupported(cw, ch, fps.toDouble()) }.getOrDefault(true)
            if (ok(w, h)) return w to h
            var ch = h - h % 16
            while (ch >= 144) {
                val cw = (Math.round(ch.toFloat() * w / h / 16f) * 16)
                if (ok(cw, ch)) return cw to ch
                ch -= 16
            }
            return w to h
        }

        private const val TAG = "AuthRec"
        /** So many frames inside the encoder are a queue ([crawls]); 1–4 is what one that keeps up has. */
        private const val QUEUE = 6
        /** So many frames after the clip's start its key frame should be out ([askAgain]). */
        private const val SYNC_RETRY_FRAMES = 3
        /** Debug (adb enccrawl=seconds): once, as if the encoder fell behind that far into a clip. */
        @Volatile var debugCrawl = 0
        /** Debug (adb recdebug=split): deliver every encoded frame to the muxer path in two pieces. */
        @Volatile var debugSplitFrames = false
        /** Debug (adb recdebug=dropkey): lose the first key frame, as a broken encoder start would. */
        @Volatile var debugDropFirstKey = false
        /** Debug (adb encpace=fps): the pace asked of the encoder; 30 = the frame rate's, as before 2026-12-22; 0 = [paceFor]'s; -1 = none, nor realtime. */
        @Volatile var debugPace = 0

        /** Debug (adb encopts="key=value,…"): more settings for the encoder's format, and its own ones listed in logcat. */
        @Volatile var debugOptions = ""

        /** Debug (adb encbuffers=false): the encoder's buffers come with the first draws, as before 2026-12-22 ([makeBuffers]). */
        @Volatile var buffersAhead = true
        /**
         * Debug (adb recdebug=bars): pure red, green, blue, white and a mid grey drawn over the top
         * of every recorded frame, to read back which RGB → Y'CbCr matrix the encoder input applies.
         */
        @Volatile var debugBars = false

        private fun copyOf(buf: ByteBuffer, info: MediaCodec.BufferInfo): ByteBuffer {
            val src = buf.duplicate()
            src.clear()
            src.position(info.offset)
            src.limit(info.offset + info.size)
            return ByteBuffer.allocateDirect(info.size).put(src).also { it.flip() }
        }

        /** [acc] (written up to its position) plus [size] bytes of [src] from [offset]; grows as needed. */
        private fun append(acc: ByteBuffer?, src: ByteBuffer, offset: Int, size: Int): ByteBuffer {
            val needed = (acc?.position() ?: 0) + size
            val out = if (acc != null && acc.capacity() >= needed) acc else {
                ByteBuffer.allocateDirect(maxOf(needed, (acc?.capacity() ?: 0) * 2)).also { n -> acc?.let { it.flip(); n.put(it) } }
            }
            val s = src.duplicate()
            s.clear()
            s.position(offset)
            s.limit(offset + size)
            out.put(s)
            return out
        }

        private fun flagNames(flags: Int) = buildList {
            if (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) add("key")
            if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) add("config")
            if (flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0) add("partial")
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) add("eos")
        }.ifEmpty { listOf("frame") }.joinToString("+")
    }
}

/**
 * Just enough Annex-B parsing (H.264 / HEVC, start-code delimited NAL units as encoders output
 * them) to tell picture data from parameter sets and key frames from the rest, for encoders that
 * don't flag their buffers the way the docs say.
 */
internal object Nal {

    /** Calls [visit] with each NAL unit type until it returns true; true if one did. */
    private inline fun scan(buf: ByteBuffer, offset: Int, size: Int, hevc: Boolean, visit: (Int) -> Boolean): Boolean {
        val end = offset + size
        var zeros = 0
        var i = offset
        while (i < end - 1) {
            val b = buf.get(i).toInt() and 0xFF
            if (b == 1 && zeros >= 2) {
                val h = buf.get(i + 1).toInt() and 0xFF
                if (visit(if (hevc) (h shr 1) and 0x3F else h and 0x1F)) return true
            }
            zeros = if (b == 0) zeros + 1 else 0
            i++
        }
        return false
    }

    private fun isSlice(type: Int, hevc: Boolean) = if (hevc) type <= 31 else type in 1..5

    fun hasSlice(buf: ByteBuffer, offset: Int, size: Int, hevc: Boolean) = scan(buf, offset, size, hevc) { isSlice(it, hevc) }

    /** Judged by the first slice: IDR/CRA/BLA (HEVC 16–23) or IDR (H.264 5). */
    fun isKeyFrame(buf: ByteBuffer, offset: Int, size: Int, hevc: Boolean): Boolean {
        var key = false
        scan(buf, offset, size, hevc) { type ->
            if (isSlice(type, hevc)) {
                key = if (hevc) type in 16..23 else type == 5
                true
            } else {
                false
            }
        }
        return key
    }
}

/**
 * A recording's pauses on the camera's clock (ns): when each began and ended. Written from the
 * UI thread, read by the GL thread (video) and the audio thread, so both drop the same span and
 * shift what follows by the same amount: sound stays in sync with the picture.
 */
class PauseTimeline {
    private val starts = ArrayList<Long>()
    private val ends = ArrayList<Long>()

    @Volatile var paused = false
        private set

    @Synchronized fun pause(atNs: Long) {
        if (paused) return
        starts += atNs
        paused = true
    }

    @Synchronized fun resume(atNs: Long) {
        if (!paused) return
        ends += maxOf(atNs, starts.last())
        paused = false
    }

    /** null while [ns] falls inside a pause (drop it), else the time paused before it (subtract it). */
    @Synchronized fun shift(ns: Long): Long? {
        var total = 0L
        for (i in starts.indices) {
            if (ns < starts[i]) break
            val end = ends.getOrNull(i) ?: return null
            if (ns < end) return null
            total += end - starts[i]
        }
        return total
    }

    /** How many pauses so far. */
    @Synchronized fun count() = starts.size
}

