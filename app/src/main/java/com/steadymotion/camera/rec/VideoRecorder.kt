package com.steadymotion.camera.rec

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import android.view.Surface
import java.io.File

/**
 * HW AVC video encoder + optional AAC audio encoder muxed into an MP4.
 * Video frames arrive via GL into [prepare]'s input surface; EOS is signalled
 * from [stop]. Audio is captured from the mic on its own thread. If audio
 * fails for any reason the recording gracefully continues video-only.
 */
class VideoRecorder(
    private val width: Int,          // portrait, e.g. 1080
    private val height: Int,         // portrait, e.g. 1920
    private val fps: Int,
    private val bitRate: Int,
    private val withAudio: Boolean,
    private val outputPath: String
) {

    interface Listener {
        fun onRecordStarted()
        fun onRecordFinished(success: Boolean)
    }

    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null

    private var videoTrack = -1
    private var audioTrack = -1

    /** True while we still wait for the audio encoder's output format. */
    @Volatile
    private var audioExpected = withAudio

    @Volatile
    private var muxerStarted = false

    private val drainThread = Thread(::drainVideo, "VideoDrain")
    private var audioThread: AudioThread? = null

    @Volatile
    private var started = false

    @Volatile
    private var stopping = false

    private var listener: Listener? = null

    /** Creates the codec and its input surface. Call on any thread. */
    fun prepare(): Surface {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var mux: MediaMuxer? = null
        try {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            // Explicit SDR display colour metadata (BT.709 / SDR video /
            // limited range). Without it the encoder assumes arbitrary colour
            // space and the saved video can drift from the preview.
            // Adapted from PhotonCamera (github.com/bjzhou/PhotonCamera),
            // video/VideoEncoderColorConfig.kt — Apache License 2.0.
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            mux = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            videoCodec = codec
            inputSurface = surface
            muxer = mux
            return surface
        } catch (e: Exception) {
            // Release everything so a failed prepare never leaks codecs.
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                surface?.release()
            } catch (_: Exception) {
            }
            try {
                mux?.release()
            } catch (_: Exception) {
            }
            File(outputPath).delete()
            throw e
        }
    }

    /** Starts the drain thread and audio capture. */
    fun start(listener: Listener) {
        this.listener = listener
        started = true
        drainThread.start()
        if (withAudio) {
            audioThread = AudioThread().also { it.start() }
        }
        listener.onRecordStarted()
    }

    /** Signals EOS and waits until the MP4 is finalised. */
    fun stop() {
        if (!started || stopping) return
        stopping = true
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (_: IllegalStateException) {
        }
        drainThread.join(8000)
    }

    /**
     * Abort a recording whose encoder surface could not be wired up. Only
     * valid before [start] (the drain thread is not running yet): cleans up
     * codecs, muxer and the partial file without blocking the caller.
     */
    fun cancel() {
        if (started) return // use stop() once the drain thread runs
        stopping = true
        Thread {
            try {
                videoCodec?.signalEndOfInputStream()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            videoCodec = null
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            inputSurface = null
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
            File(outputPath).delete()
        }.start()
    }

    // ------------------------------------------------------------ muxer plumbing

    @Synchronized
    private fun onVideoFormat(format: MediaFormat) {
        if (muxerStarted) return
        videoTrack = muxer!!.addTrack(format)
        tryStartMuxer()
    }

    @Synchronized
    private fun onAudioFormat(format: MediaFormat) {
        if (muxerStarted) return
        audioTrack = muxer!!.addTrack(format)
        tryStartMuxer()
    }

    @Synchronized
    private fun audioUnavailable() {
        if (muxerStarted) return
        audioExpected = false
        Log.w(TAG, "audio unavailable; continuing video-only")
        tryStartMuxer()
    }

    @Synchronized
    private fun tryStartMuxer() {
        if (muxerStarted || muxer == null) return
        if (videoTrack < 0) return
        if (audioExpected && audioTrack < 0) return
        muxer!!.start()
        muxerStarted = true
    }

    // ------------------------------------------------------------ video drain

    /** An encoder failure must degrade the recording, never crash the app. */
    private fun drainVideo() {
        try {
            drainVideoInner()
        } catch (e: Exception) {
            Log.e(TAG, "video drain failed", e)
            try {
                audioThread?.stopAndJoin()
            } catch (_: Exception) {
            }
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            val file = File(outputPath)
            if (!file.delete() && file.exists()) Log.w(TAG, "failed to remove partial recording")
            listener?.onRecordFinished(false)
        }
    }

    private fun drainVideoInner() {
        val codec = videoCodec ?: return
        val mux = muxer ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var sawOutputEos = false
        val startNs = System.nanoTime()

        // Surface-input encoders produce output only; EOS arrives via
        // signalEndOfInputStream() from stop().
        while (!sawOutputEos) {
            // Watchdog: if the muxer cannot start (encoder produced no format,
            // or the session never fed frames), fail the recording instead of
            // hanging forever with a useless file.
            if (!muxerStarted && System.nanoTime() - startNs > MUXER_TIMEOUT_NS) {
                throw IllegalStateException("muxer did not start within 5 s")
            }
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onVideoFormat(codec.outputFormat)
                outIndex >= 0 -> {
                    val encoded = codec.getOutputBuffer(outIndex)!!
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size > 0 && muxerStarted) {
                        encoded.position(bufferInfo.offset)
                        encoded.limit(bufferInfo.offset + bufferInfo.size)
                        mux.writeSampleData(videoTrack, encoded, bufferInfo)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        sawOutputEos = true
                    }
                }
            }
        }

        // Let audio finish writing its remaining samples.
        audioThread?.stopAndJoin()

        var success = false
        val file = File(outputPath)
        try {
            if (muxerStarted) {
                mux.stop()
                success = file.exists() && file.length() > 4096
            }
        } catch (e: Exception) {
            Log.w(TAG, "muxer stop failed", e)
        }
        try {
            mux.release()
        } catch (_: Exception) {
        }
        try {
            videoCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            videoCodec?.release()
        } catch (_: Exception) {
        }
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }

        if (!success) file.delete()
        Log.d(TAG, "recording finished success=$success path=$outputPath")
        listener?.onRecordFinished(success)
    }

    // ------------------------------------------------------------ audio

    /**
     * Mic -> AAC encoder -> muxer, on its own thread. No pause support;
     * failures degrade the recording to video-only.
     */
    private inner class AudioThread {
        private var thread: Thread? = null

        @Volatile
        private var done = false

        fun start() {
            thread = Thread(::run, "AudioCapture").also { it.start() }
        }

        fun stopAndJoin() {
            done = true
            thread?.join(3000)
        }

        private fun run() {
            try {
                runInner()
            } catch (e: Exception) {
                Log.w(TAG, "audio capture failed; continuing video-only", e)
                audioUnavailable()
            }
        }

        private fun runInner() {
            val sampleRate = SAMPLE_RATE
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                audioUnavailable()
                return
            }
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 4
                )
            } catch (_: SecurityException) {
                audioUnavailable()
                return
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                audioUnavailable()
                return
            }

            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            }
            val codec = try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } catch (_: Exception) {
                record.release()
                audioUnavailable()
                return
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            record.startRecording()

            try {
                drainAudio(record, codec)
            } finally {
                try {
                    record.stop()
                } catch (_: Exception) {
                }
                record.release()
                try {
                    codec.stop()
                } catch (_: Exception) {
                }
                codec.release()
            }
        }

        private fun drainAudio(record: AudioRecord, codec: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            val chunk = ShortArray(4096)
            var eosQueued = false
            var eosDone = false
            var emptyReads = 0
            var samplesWritten = 0L

            while (!eosDone) {
                if (!eosQueued) {
                    val inIndex = codec.dequeueInputBuffer(20_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        buf.clear()
                        if (done) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0,
                                samplesWritten * 1_000_000L / SAMPLE_RATE,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            eosQueued = true
                        } else {
                            val n = record.read(chunk, 0, chunk.size)
                            if (n > 0) {
                                emptyReads = 0
                                buf.put(toBytes(chunk, n))
                                // PTS from the sample count: exactly
                                // samplesWritten / 48kHz seconds, on the
                                // same zero-based timeline as the video.
                                codec.queueInputBuffer(
                                    inIndex, 0, n * 2,
                                    samplesWritten * 1_000_000L / SAMPLE_RATE, 0
                                )
                                samplesWritten += n
                            } else if (++emptyReads > 150) {
                                // Mic silent or grabbed by another app (~3 s):
                                // give up audio so the muxer can go video-only.
                                audioUnavailable()
                                return
                            }
                        }
                    }
                }

                var outIndex = codec.dequeueOutputBuffer(info, 20_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    onAudioFormat(codec.outputFormat)
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER && eosQueued && !done) {
                    // keep looping until EOS flows through
                }
                while (outIndex >= 0) {
                    val out = codec.getOutputBuffer(outIndex)!!
                    if (info.size > 0 &&
                        muxerStarted &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        muxer?.writeSampleData(audioTrack, out, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        eosDone = true
                        break
                    }
                    outIndex = codec.dequeueOutputBuffer(info, 0)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onAudioFormat(codec.outputFormat)
                    }
                }
            }
        }

        private fun toBytes(samples: ShortArray, count: Int): ByteArray {
            val out = ByteArray(count * 2)
            var i = 0
            while (i < count) {
                val v = samples[i].toInt()
                out[i * 2] = (v and 0xff).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
                i++
            }
            return out
        }
    }

    companion object {
        private const val TAG = "VideoRecorder"
        private const val MUXER_TIMEOUT_NS = 5_000_000_000L // 5 s
        private const val SAMPLE_RATE = 48_000
    }
}
