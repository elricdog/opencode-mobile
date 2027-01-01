package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

/**
 * ServerIA's OpenAI-compatible audio API, called straight from the phone with the ServerIA key:
 * STT (`/audio/transcriptions`, whisper) for dictation and TTS (`/audio/speech`, omnivoice) for
 * reading replies aloud. It is not a realtime call provider, so it never brokers a voice call.
 */
object ServerIAVoice {
    const val baseURL = "https://serveria.smi2000.net:9090/v1"
    const val sttModel = "whisper-large-v3-turbo"
    const val ttsModel = "omnivoice"

    /** Applied by the client that sends it; long enough for a full dictation clip and a reply. */
    const val timeoutSeconds = 30L
}

/** Why a ServerIA audio call failed, in the plain sentence the person reads. */
sealed class ServerIAVoiceError : Exception("ServerIA voice") {
    data object MissingKey : ServerIAVoiceError()
    data object Failed : ServerIAVoiceError()

    val errorDescription: String
        get() = when (this) {
            MissingKey -> localized(R.string.voice_serveria_error_missing_key)
            Failed -> localized(R.string.voice_serveria_error_failed)
        }

    override fun fillInStackTrace(): Throwable = this
}

/**
 * ServerIA's STT and TTS, plus the read-aloud playback. [transcribe] and [speak] throw
 * [ServerIAVoiceError]; [readAloud] synthesizes then plays, and [stopReading] cuts playback.
 */
class ServerIAVoiceClient(
    val transcribe: suspend (audio: ByteArray) -> String,
    val speak: suspend (text: String) -> ByteArray,
    val readAloud: suspend (text: String) -> Unit,
    val stopReading: suspend () -> Unit,
) {
    /** Whether a ServerIA key is stored; dictation and reading both need one. */
    val hasKey: Boolean get() = key().isNotEmpty()

    companion object Key : DependencyKey<ServerIAVoiceClient> {
        override val liveValue: ServerIAVoiceClient by lazy {
            val send: suspend (Request) -> VoiceHttpResponse = { request ->
                dependency(OpenCodeTransport).request.withVoiceTimeout(ServerIAVoice.timeoutSeconds).voiceSend(request)
            }
            ServerIAVoiceClient(
                transcribe = { audio -> transcribe(audio, send) },
                speak = { text -> speak(text, send) },
                readAloud = { text ->
                    // Stop the previous clip on the main thread before fetching, so a tap cuts it at once.
                    ServerIAVoicePlayer.stop()
                    ServerIAVoicePlayer.play(speak(text, send))
                },
                stopReading = { ServerIAVoicePlayer.stop() },
            )
        }

        override val testValue: ServerIAVoiceClient = ServerIAVoiceClient(
            transcribe = { "" },
            speak = { ByteArray(0) },
            readAloud = {},
            stopReading = {},
        )

        private fun key(): String = shared(SharedKeys.serverAIAPIKey).value.orEmpty().trim()

        private suspend fun transcribe(audio: ByteArray, send: suspend (Request) -> VoiceHttpResponse): String {
            val apiKey = key()
            if (apiKey.isEmpty()) throw ServerIAVoiceError.MissingKey
            if (audio.isEmpty()) throw ServerIAVoiceError.Failed
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "audio.wav", audio.toRequestBody("audio/wav".toMediaType()))
                .addFormDataPart("model", ServerIAVoice.sttModel)
                .build()
            val request = Request.Builder()
                .url("${ServerIAVoice.baseURL}/audio/transcriptions")
                .header("Authorization", "Bearer $apiKey")
                .post(body)
                .build()
            val response = send(request)
            if (response.statusCode !in 200..<300 || response.body.isEmpty()) throw ServerIAVoiceError.Failed
            val json = try {
                VoiceWireJson.parseToJsonElement(response.body.decodeToString()) as? JsonObject
            } catch (_: Exception) {
                throw ServerIAVoiceError.Failed
            } ?: throw ServerIAVoiceError.Failed
            return (json["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }

        private suspend fun speak(text: String, send: suspend (Request) -> VoiceHttpResponse): ByteArray {
            val apiKey = key()
            if (apiKey.isEmpty()) throw ServerIAVoiceError.MissingKey
            if (text.isBlank()) throw ServerIAVoiceError.Failed
            val payload = JsonObject(
                mapOf(
                    "model" to JsonPrimitive(ServerIAVoice.ttsModel),
                    "input" to JsonPrimitive(text),
                ),
            )
            val request = Request.Builder()
                .url("${ServerIAVoice.baseURL}/audio/speech")
                .header("Authorization", "Bearer $apiKey")
                .post(VoiceWireJson.encodeToString(JsonObject.serializer(), payload).toRequestBody(voiceJsonMediaType))
                .build()
            val response = send(request)
            if (response.statusCode !in 200..<300 || response.body.isEmpty()) throw ServerIAVoiceError.Failed
            return response.body
        }
    }
}

/** One process-wide read-aloud player: a new clip stops the one before it. */
private object ServerIAVoicePlayer {
    private var player: MediaPlayer? = null
    private var continuation: kotlinx.coroutines.CancellableContinuation<Unit>? = null

    suspend fun play(data: ByteArray): Unit = withContext(Dispatchers.Main) {
        stopNow()
        val audioPlayer = MediaPlayer()
        try {
            audioPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            audioPlayer.setDataSource(ByteArrayMediaSource(data))
            withContext(Dispatchers.IO) { audioPlayer.prepare() }
        } catch (_: Exception) {
            audioPlayer.release()
            throw ServerIAVoiceError.Failed
        }
        player = audioPlayer
        suspendCancellableCoroutine { cont ->
            continuation = cont
            audioPlayer.setOnCompletionListener { finished(it, successfully = true) }
            audioPlayer.setOnErrorListener { mp, _, _ ->
                finished(mp, successfully = false)
                true
            }
            cont.invokeOnCancellation { Handler(Looper.getMainLooper()).post { stopNow() } }
            try {
                audioPlayer.start()
            } catch (_: Exception) {
                finished(audioPlayer, successfully = false)
            }
        }
    }

    suspend fun stop(): Unit = withContext(Dispatchers.Main) { stopNow() }

    fun stopNow() {
        player?.let {
            try { it.stop() } catch (_: Exception) {}
            it.setOnCompletionListener(null)
            it.setOnErrorListener(null)
            it.release()
        }
        player = null
        continuation?.let {
            continuation = null
            if (it.isActive) it.resumeWithException(CancellationException())
        }
    }

    private fun finished(mediaPlayer: MediaPlayer, successfully: Boolean) {
        if (player !== mediaPlayer) return
        player = null
        mediaPlayer.release()
        continuation?.let {
            continuation = null
            if (!it.isActive) return
            if (successfully) it.resume(Unit) else it.resumeWithException(ServerIAVoiceError.Failed)
        }
    }

    private class ByteArrayMediaSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val count = min(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }
}