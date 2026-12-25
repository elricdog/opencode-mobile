package ai.opencode.feature.composer

import ai.opencode.feature.voice.ServerIAVoiceClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dictation through ServerIA's whisper: the recording accumulates as 16 kHz mono PCM, and the whole
 * clip is re-transcribed as it grows, so each result replaces the last (the stream's contract) and
 * no chunk boundary ever splits a word. The final pass runs once the mic ends.
 */
object ServerIaDictation {
    private const val TARGET_RATE = 16_000
    private val TARGET = DictationAudioFormat(sampleRate = TARGET_RATE, channelCount = 1)

    /** How often the loop checks for new audio. */
    private const val POLL_MS = 400L

    /** New audio (frames) that triggers another whole-clip transcription. */
    private const val RECHUNK_FRAMES = 24_000

    fun model(client: ServerIAVoiceClient): DictationModel {
        val accumulator = Accumulator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var channel: Channel<DictationResult>? = null
        return DictationModel(
            start = { input, format ->
                val results = Channel<DictationResult>(Channel.UNLIMITED)
                channel = results
                val sink = object : DictationInputSink {
                    override fun yield(samples: ShortArray) = accumulator.append(samples)
                    override fun finish() = accumulator.markEnded()
                }
                input.connect(BufferConverter(format, TARGET), sink)
                scope.launch { transcribeLoop(client, accumulator, results) }
                results
            },
            finish = {},
            cancel = {
                scope.cancel()
                channel?.close()
            },
        )
    }

    private suspend fun transcribeLoop(client: ServerIAVoiceClient, accumulator: Accumulator, channel: Channel<DictationResult>) {
        var transcribedFrames = 0L
        var hasWords = false
        var lastError: Throwable? = null
        try {
            while (currentCoroutineContext().isActive) {
                delay(POLL_MS)
                val ended = accumulator.isEnded
                if (!ended && accumulator.frames - transcribedFrames < RECHUNK_FRAMES) continue
                val pcm = accumulator.snapshotPcm()
                if (pcm == null) {
                    if (ended) break
                    continue
                }
                val text = try {
                    client.transcribe(wav16kMono(pcm))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    lastError = error
                    if (ended) break
                    continue
                }
                transcribedFrames = accumulator.frames
                if (text.isNotBlank()) {
                    channel.trySend(DictationResult(text, isFinal = ended))
                    hasWords = true
                }
                if (ended) break
            }
        } finally {
            // A failure with no words surfaces; words already landed swallow it.
            channel.close(lastError.takeUnless { hasWords })
        }
    }

    /** 44-byte WAV header over 16 kHz mono PCM16 little-endian, as the voice prompt audio builds it. */
    private fun wav16kMono(pcm: ByteArray): ByteArray {
        val size = pcm.size
        val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
        wav.putInt(16).putShort(1).putShort(1)
        wav.putInt(TARGET_RATE).putInt(TARGET_RATE * 2).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(size)
        wav.put(pcm)
        return wav.array()
    }

    /** The recording's PCM, appended on the capture thread and read by the transcription loop. */
    private class Accumulator {
        private val lock = Any()
        private val chunks = ArrayList<ShortArray>()
        private var stored = 0L

        @Volatile
        var frames: Long = 0L
            private set

        @Volatile
        var isEnded: Boolean = false
            private set

        fun append(samples: ShortArray) = synchronized(lock) {
            if (isEnded || samples.isEmpty()) return@synchronized
            chunks += samples
            frames += samples.size
        }

        fun markEnded() = synchronized(lock) { isEnded = true }

        fun snapshotPcm(): ByteArray? = synchronized(lock) {
            if (frames == 0L) return@synchronized null
            val pcm = ByteArray((frames * 2).toInt())
            val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (chunk in chunks) buffer.put(chunk)
            pcm
        }
    }
}