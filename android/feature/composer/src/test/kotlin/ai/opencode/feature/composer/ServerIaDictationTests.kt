package ai.opencode.feature.composer

import ai.opencode.feature.voice.ServerIAVoiceClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ServerIaDictationTests {
    private fun fakeClient(
        onTranscribe: (ByteArray) -> String = { "hola" },
    ): ServerIAVoiceClient = ServerIAVoiceClient(
        transcribe = { audio -> onTranscribe(audio) },
        speak = { ByteArray(0) },
        readAloud = {},
        stopReading = {},
    )

    @Test fun transcribesTheWholeClipAsWavAndMarksTheLastResultFinal() = runBlocking {
        val seen = mutableListOf<ByteArray>()
        val model = ServerIaDictation.model(fakeClient { audio -> seen += audio; "hola" })
        val input = DictationInput()
        val results = model.start(input, DictationAudioFormat(sampleRate = 16_000, channelCount = 1))
        input.append(DictationBuffer(ShortArray(24_000) { 100 }, DictationAudioFormat(16_000, 1)))
        input.end()
        val received = withTimeout(10_000) {
            val collected = mutableListOf<DictationResult>()
            for (result in results) {
                collected += result
                if (result.isFinal) break
            }
            collected
        }
        assertTrue(received.isNotEmpty())
        assertEquals("hola", received.last().text)
        assertTrue(received.last().isFinal)
        assertTrue(seen.isNotEmpty())
        val wav = seen.last()
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals(16_000, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
        assertEquals(1, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getShort(22).toInt())
    }

    @Test fun aFailureWithNoWordsClosesTheChannelWithTheError() = runBlocking {
        val model = ServerIaDictation.model(fakeClient { throw IllegalStateException("server down") })
        val input = DictationInput()
        val results = model.start(input, DictationAudioFormat(sampleRate = 16_000, channelCount = 1))
        input.append(DictationBuffer(ShortArray(24_000) { 100 }, DictationAudioFormat(16_000, 1)))
        input.end()
        val outcome = withTimeout(10_000) { results.receiveCatching() }
        assertTrue(outcome.isFailure)
        assertEquals("server down", outcome.exceptionOrNull()?.message)
        model.cancel()
    }

    @Test fun cancelStopsTheLoopWithoutTranscribingMore() = runBlocking {
        var calls = 0
        val model = ServerIaDictation.model(fakeClient { calls++; "hola" })
        val input = DictationInput()
        val results = model.start(input, DictationAudioFormat(sampleRate = 16_000, channelCount = 1))
        input.append(DictationBuffer(ShortArray(1_000) { 100 }, DictationAudioFormat(16_000, 1)))
        model.cancel()
        assertTrue(results.receiveCatching().isClosed)
        assertEquals(0, calls)
    }
}
