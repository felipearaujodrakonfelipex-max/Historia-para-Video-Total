package org.historiavideototal

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaExtractor
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Local Android TTS -> PCM timeline -> AAC. No network/API dependency is used. */
internal class AudioPipeline(private val context: Context) {
    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 1
        private const val BYTES_PER_SAMPLE = 2
        private const val MIME_AAC = "audio/mp4a-latm"
    }

    data class Speech(val text: String, val startMs: Long, val voiceName: String?, val rate: Float = 1f, val volume: Float = 1f, val speakerKey: String = "narrator")

    /** Check memory before spending time rendering video for an episode whose PCM cannot fit. */
    fun validateMemoryBudget(durationMs: Long): Long {
        val pcmBytes = try {
            val duration = durationMs.coerceAtLeast(1000L)
            val sampleCount = Math.multiplyExact(duration, SAMPLE_RATE.toLong()) / 1000L
            Math.multiplyExact(sampleCount, BYTES_PER_SAMPLE.toLong())
        } catch (_: ArithmeticException) {
            throw IllegalStateException("A duração do episódio é grande demais para calcular a timeline de áudio.")
        }
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val memoryInfo = android.app.ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val safeBudget = minOf(Runtime.getRuntime().maxMemory() / 3L, memoryInfo.availMem / 4L)
        if (pcmBytes > safeBudget || pcmBytes > Int.MAX_VALUE.toLong()) {
            throw IllegalStateException("A timeline de áudio deste episódio excede a memória livre segura do aparelho. Divida o episódio em partes menores para esta versão do motor.")
        }
        return pcmBytes
    }

    fun render(payload: org.json.JSONObject, durationMs: Long, output: File, presentationOffsetUs: Long = 0L) {
        val pcmBytes = validateMemoryBudget(durationMs)
        val tts = createTts()
        val temp = File(context.cacheDir, "hvt-tts-${System.nanoTime()}")
        try {
            if (!temp.exists() && !temp.mkdirs()) throw IllegalStateException("Não foi possível preparar os arquivos temporários do áudio.")
            val timings = EpisodeTimeline.build(payload.optJSONArray("scenes") ?: org.json.JSONArray(), payload.optInt("secondsPerScene", 8))
            val speeches = collectSpeech(payload, timings, durationMs)
            val wavs = synthesize(tts, speeches, temp)
            val pcm = ByteArray(pcmBytes.toInt())
            for ((speech, wav) in wavs) {
                val samples = readPcmWav(wav)
                val offset = (speech.startMs.coerceAtLeast(0L) * SAMPLE_RATE / 1000L * BYTES_PER_SAMPLE).toInt().coerceIn(0, pcm.size)
                val count = minOf(samples.size, pcm.size - offset)
                if (count > 0) {
                    // Mix safely with any earlier speech; saturate signed 16-bit PCM.
                    var i = 0
                    while (i + 1 < count) {
                        val old = ((pcm[offset+i+1].toInt() shl 8) or (pcm[offset+i].toInt() and 0xff)).toShort().toInt()
                        val add = ((samples[i+1].toInt() shl 8) or (samples[i].toInt() and 0xff)).toShort().toInt()
                        val mixed = (old + (add * speech.volume.coerceIn(0f, 1f))).toInt().coerceIn(-32768, 32767)
                        pcm[offset+i] = mixed.toByte(); pcm[offset+i+1] = (mixed shr 8).toByte(); i += 2
                    }
                }
            }
            encodeAac(pcm, output, presentationOffsetUs)
        } finally {
            try { tts.stop(); tts.shutdown() } catch (_: Exception) {}
            temp.deleteRecursively()
        }
    }

    private fun createTts(): TextToSpeech {
        val latch = CountDownLatch(1)
        var engine: TextToSpeech? = null
        var status = TextToSpeech.ERROR
        engine = TextToSpeech(context) { result ->
            status = result
            latch.countDown()
        }
        val initialized = try {
            latch.await(30, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            try { engine?.shutdown() } catch (_: Exception) {}
            Thread.currentThread().interrupt()
            throw e
        }
        if (!initialized || status != TextToSpeech.SUCCESS) {
            try { engine?.shutdown() } catch (_: Exception) {}
            throw IllegalStateException("Síntese de voz Android não ficou disponível. Verifique se há um mecanismo TTS instalado.")
        }

        val ready = engine ?: throw IllegalStateException("Mecanismo TTS indisponível")
        try {
            val languageStatus = ready.setLanguage(Locale("pt", "BR"))
            if (languageStatus == TextToSpeech.LANG_MISSING_DATA || languageStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                throw IllegalStateException("O mecanismo TTS instalado não oferece português do Brasil. Instale uma voz pt-BR local nas configurações do Android.")
            }
            val hasLocalPortugueseVoice = ready.voices?.any {
                it.locale.language == "pt" && !it.isNetworkConnectionRequired
            } == true
            if (!hasLocalPortugueseVoice) {
                throw IllegalStateException("Não há voz portuguesa local instalada. Instale uma voz pt-BR offline nas configurações de síntese de voz do Android.")
            }
            ready.setSpeechRate(1f)
            return ready
        } catch (e: Exception) {
            try { ready.shutdown() } catch (_: Exception) {}
            throw e
        }
    }

    private fun collectSpeech(payload: org.json.JSONObject, timings: List<EpisodeTimeline.SceneTiming>, durationMs: Long): List<Speech> {
        val result = mutableListOf<Speech>()
        val scenes = payload.optJSONArray("scenes") ?: org.json.JSONArray()
        val chars = payload.optJSONArray("characters") ?: org.json.JSONArray()

        for (i in 0 until scenes.length()) {
            val scene = scenes.optJSONObject(i) ?: continue
            val base = timings.getOrNull(i)?.startMs ?: 0L
            val segments = scene.optJSONArray("segments")

            if (segments != null && segments.length() > 0) {
                // New format: consume the exact narration/dialogue order emitted by the parser.
                for (j in 0 until segments.length()) {
                    val segment = segments.optJSONObject(j) ?: continue
                    val text = segment.optString("text", "").trim()
                    if (text.isBlank()) continue
                    val type = segment.optString("type", "narration")
                    val characterName = if (type == "dialogue") segment.optString("character", "") else ""
                    val voice = if (characterName.isNotBlank()) findCharacterVoice(chars, characterName) else null
                    val startMs = safeAdd(base, segment.optLong("startMs", 0L).coerceAtLeast(0L))
                    result += Speech(
                        text,
                        startMs,
                        voice,
                        segment.optDouble("rate", 1.0).toFloat(),
                        segment.optDouble("volume", 1.0).toFloat(),
                        if (type == "dialogue") characterName else "narrator"
                    )
                }
            } else {
                // Backward compatibility for projects created before ordered segments existed.
                val dialogues = scene.optJSONArray("dialogues") ?: org.json.JSONArray()
                for (j in 0 until dialogues.length()) {
                    val dialogue = dialogues.optJSONObject(j) ?: continue
                    val text = dialogue.optString("text", "").trim()
                    if (text.isBlank()) continue
                    val voice = findCharacterVoice(chars, dialogue.optString("character", ""))
                    result += Speech(
                        text,
                        safeAdd(base, dialogue.optLong("startMs", 0L).coerceAtLeast(0L)),
                        voice,
                        dialogue.optDouble("rate", 1.0).toFloat(),
                        dialogue.optDouble("volume", 1.0).toFloat(),
                        dialogue.optString("character", "").ifBlank { "narrator" }
                    )
                }
                val narration = scene.optString("narration", "").trim()
                if (narration.isNotBlank()) {
                    val lastDialogueEnd = (0 until dialogues.length())
                        .mapNotNull { dialogues.optJSONObject(it) }
                        .maxOfOrNull {
                            safeAdd(
                                it.optLong("startMs", 0L).coerceAtLeast(0L),
                                EpisodeTimeline.estimateMs(it.optString("text"))
                            )
                        } ?: 0L
                    val narrationStart = if (dialogues.length() > 0) safeAdd(lastDialogueEnd, 250L) else 0L
                    result += Speech(narration, safeAdd(base, narrationStart), null)
                } else if (dialogues.length() == 0) {
                    val fallback = scene.optString("text", "").trim()
                    if (fallback.isNotBlank()) result += Speech(fallback, base, null)
                }
            }
        }

        // Episode-level narration remains supported and is already expressed in absolute time.
        val globalNarration = payload.optJSONArray("narration")
        if (globalNarration != null) for (i in 0 until globalNarration.length()) {
            val item = globalNarration.optJSONObject(i) ?: continue
            val text = item.optString("text", "").trim()
            if (text.isNotBlank()) {
                result += Speech(
                    text,
                    item.optLong("startMs", 0L).coerceAtLeast(0L),
                    item.optString("voiceName", "").ifBlank { null },
                    item.optDouble("rate", 1.0).toFloat(),
                    item.optDouble("volume", 1.0).toFloat()
                )
            }
        }

        return result.filter { it.startMs < durationMs }.sortedBy { it.startMs }
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

    private fun findCharacterVoice(chars: org.json.JSONArray, name: String): String? {
        for (i in 0 until chars.length()) {
            val c = chars.optJSONObject(i) ?: continue
            if (c.optString("name").equals(name, true)) return c.optString("voice").ifBlank { null }
        }
        return null
    }

    private fun synthesize(tts: TextToSpeech, speeches: List<Speech>, dir: File): List<Pair<Speech, File>> {
        val files = mutableListOf<Pair<Speech, File>>()
        val maxChars = minOf(3500, (TextToSpeech.getMaxSpeechInputLength() - 1).coerceAtLeast(1))

        for ((speechIndex, speech) in speeches.withIndex()) {
            val chunks = EpisodeTimeline.splitSpeechText(speech.text, maxChars)
            var offsetMs = 0L
            for ((chunkIndex, chunk) in chunks.withIndex()) {
                val chunkSpeech = speech.copy(
                    text = chunk,
                    startMs = safeAdd(speech.startMs, offsetMs)
                )
                val file = File(dir, "speech-$speechIndex-$chunkIndex.wav")
                val availablePtVoices = tts.voices?.filter { it.locale.language == "pt" && !it.isNetworkConnectionRequired }
                    ?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.locale.country == "BR" }.thenBy { it.name })
                    .orEmpty()
                val voiceName = speech.voiceName
                val selectedVoice = if (!voiceName.isNullOrBlank()) {
                    availablePtVoices.firstOrNull { it.name.equals(voiceName, true) }
                } else null
                // Keep the same voice for every line spoken by the same character.
                // The previous speechIndex-based fallback changed voices on every line,
                // including narration, even when the character had no explicit voice set.
                val speakerKey = speech.speakerKey.trim().ifBlank { "narrator" }.lowercase(Locale.ROOT)
                val fallbackIndex = if (availablePtVoices.isEmpty()) -1
                    else (speakerKey.hashCode() and Int.MAX_VALUE) % availablePtVoices.size
                val fallbackVoice = availablePtVoices.getOrNull(fallbackIndex)
                val chosenVoice = selectedVoice ?: fallbackVoice
                    ?: throw IllegalStateException("Nenhuma voz local em português está disponível para a fala.")
                if (tts.setVoice(chosenVoice) != TextToSpeech.SUCCESS) {
                    throw IllegalStateException("Não foi possível selecionar a voz local para ${speech.speakerKey}.")
                }
                val normalizedRate = speech.rate.coerceIn(0.5f, 2f)
                tts.setSpeechRate(normalizedRate)

                val latch = CountDownLatch(1)
                var failed = false
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) {}
                    override fun onDone(id: String) { latch.countDown() }
                    @Deprecated("Deprecated in Android")
                    override fun onError(id: String) { failed = true; latch.countDown() }
                    override fun onError(id: String, errorCode: Int) { failed = true; latch.countDown() }
                })
                val params = android.os.Bundle()
                val utteranceId = "hvt-$speechIndex-$chunkIndex"
                if (tts.synthesizeToFile(chunkSpeech.text, params, file, utteranceId) != TextToSpeech.SUCCESS) {
                    throw IllegalStateException("Não foi possível iniciar a síntese do bloco ${chunkIndex + 1} da fala ${speechIndex + 1}")
                }
                val timeoutMs = (EpisodeTimeline.estimateMs(chunk) * 2.0 / normalizedRate).toLong().coerceIn(60_000L, 600_000L)
                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || failed || !file.exists() || file.length() < 44L) {
                    throw IllegalStateException("Falha ao gerar o bloco ${chunkIndex + 1} da fala ${speechIndex + 1}")
                }
                files += chunkSpeech to file
                offsetMs = safeAdd(offsetMs, EpisodeTimeline.estimateMs(chunk))
            }
        }
        return files
    }

    /** Reads little-endian PCM16 WAV data chunk (skips arbitrary RIFF chunks). */
    private fun readPcmWav(file: File): ByteArray {
        val bytes = FileInputStream(file).use { it.readBytes() }
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") {
            throw IllegalStateException("WAV TTS inválido")
        }

        var position = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var dataStart = -1
        var dataSize = 0

        while (position <= bytes.size - 8) {
            val chunkId = String(bytes, position, 4)
            val chunkSize = (bytes[position + 4].toLong() and 0xffL) or
                ((bytes[position + 5].toLong() and 0xffL) shl 8) or
                ((bytes[position + 6].toLong() and 0xffL) shl 16) or
                ((bytes[position + 7].toLong() and 0xffL) shl 24)
            val chunkStart = position + 8
            val chunkEnd = chunkStart.toLong() + chunkSize
            if (chunkEnd > bytes.size || chunkEnd < chunkStart) {
                throw IllegalStateException("Chunk WAV ultrapassa o tamanho do arquivo")
            }

            when (chunkId) {
                "fmt " -> {
                    if (chunkSize < 16L) throw IllegalStateException("Cabeçalho WAV incompleto")
                    val encoding = (bytes[chunkStart].toInt() and 0xff) or
                        ((bytes[chunkStart + 1].toInt() and 0xff) shl 8)
                    channels = (bytes[chunkStart + 2].toInt() and 0xff) or
                        ((bytes[chunkStart + 3].toInt() and 0xff) shl 8)
                    sampleRate = (bytes[chunkStart + 4].toInt() and 0xff) or
                        ((bytes[chunkStart + 5].toInt() and 0xff) shl 8) or
                        ((bytes[chunkStart + 6].toInt() and 0xff) shl 16) or
                        ((bytes[chunkStart + 7].toInt() and 0xff) shl 24)
                    bitsPerSample = (bytes[chunkStart + 14].toInt() and 0xff) or
                        ((bytes[chunkStart + 15].toInt() and 0xff) shl 8)
                    if (encoding != 1) throw IllegalStateException("Formato TTS não é PCM linear")
                }
                "data" -> {
                    dataStart = chunkStart
                    dataSize = chunkSize.toInt()
                    break
                }
            }

            val paddedEnd = chunkEnd + (chunkSize and 1L)
            if (paddedEnd > bytes.size) break
            position = paddedEnd.toInt()
        }

        if (dataStart < 0 || sampleRate !in 4000..192000 || channels !in 1..8 || bitsPerSample != 16) {
            throw IllegalStateException("WAV TTS precisa ser PCM de 16 bits com formato válido")
        }
        val bytesPerFrame = channels * BYTES_PER_SAMPLE
        val frames = minOf(dataSize, bytes.size - dataStart) / bytesPerFrame
        if (frames <= 0) throw IllegalStateException("WAV TTS sem amostras de áudio")

        val mono = ShortArray(frames)
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) {
                val at = dataStart + (frame * channels + channel) * BYTES_PER_SAMPLE
                sum += (((bytes[at + 1].toInt() shl 8) or (bytes[at].toInt() and 0xff)).toShort()).toInt()
            }
            mono[frame] = (sum / channels).toShort()
        }

        val outputFramesLong = frames.toLong() * SAMPLE_RATE / sampleRate
        if (outputFramesLong > Int.MAX_VALUE / BYTES_PER_SAMPLE) {
            throw IllegalStateException("Áudio TTS individual excede o limite de memória")
        }
        val outputFrames = outputFramesLong.toInt()
        val output = ByteArray(outputFrames * BYTES_PER_SAMPLE)
        for (i in 0 until outputFrames) {
            val source = i.toDouble() * sampleRate / SAMPLE_RATE
            val left = source.toInt().coerceIn(0, frames - 1)
            val right = minOf(left + 1, frames - 1)
            val fraction = source - left
            val value = (mono[left] * (1.0 - fraction) + mono[right] * fraction)
                .toInt().coerceIn(-32768, 32767)
            output[i * 2] = value.toByte()
            output[i * 2 + 1] = (value shr 8).toByte()
        }
        return output
    }

    private fun encodeAac(pcm: ByteArray, output: File, presentationOffsetUs: Long) {
        val format = MediaFormat.createAudioFormat(MIME_AAC, SAMPLE_RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MIME_AAC)
        var muxer: MediaMuxer? = null
        var started = false
        var track = -1
        var inputOffset = 0
        var inputEos = false
        var outputEos = false
        var ptsUs = presentationOffsetUs.coerceAtLeast(0L)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            while (!outputEos) {
                if (!inputEos) {
                    val inIndex = codec.dequeueInputBuffer(10000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)!!
                        buffer.clear()
                        val remaining = pcm.size - inputOffset
                        if (remaining <= 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val available = minOf(buffer.remaining(), remaining)
                            val count = available - (available % (CHANNELS * BYTES_PER_SAMPLE))
                            if (count <= 0) throw IllegalStateException("Buffer AAC não comporta um frame PCM completo")
                            buffer.put(pcm, inputOffset, count)
                            val frames = count / (CHANNELS * BYTES_PER_SAMPLE)
                            codec.queueInputBuffer(inIndex, 0, count, ptsUs, 0)
                            inputOffset += count
                            ptsUs += frames * 1_000_000L / SAMPLE_RATE
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start(); started = true }
                    outIndex >= 0 -> {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0 && started && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size); muxer.writeSampleData(track, buffer, info)
                        }
                        outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
        if (!output.exists() || output.length() < 256L || !started) throw IllegalStateException("Não foi possível gerar a faixa AAC")
    }

    fun muxAudioVideo(videoFile: File, audioFile: File, outputFile: File) {
        val video = MediaExtractor()
        val audio = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            video.setDataSource(videoFile.absolutePath)
            audio.setDataSource(audioFile.absolutePath)
            val muxerInstance = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerInstance

            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until video.trackCount) {
                val format = video.getTrackFormat(i)
                if ((format.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                    video.selectTrack(i)
                    videoTrack = muxerInstance.addTrack(format)
                    break
                }
            }
            for (i in 0 until audio.trackCount) {
                val format = audio.getTrackFormat(i)
                if ((format.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    audio.selectTrack(i)
                    audioTrack = muxerInstance.addTrack(format)
                    break
                }
            }
            if (videoTrack < 0 || audioTrack < 0) {
                throw IllegalStateException("Faixa H.264 ou AAC ausente antes da união")
            }
            muxerInstance.start()
            started = true
            copySamplesInterleaved(video, audio, muxerInstance, videoTrack, audioTrack)
        } finally {
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { video.release() } catch (_: Exception) {}
            try { audio.release() } catch (_: Exception) {}
        }
        if (!outputFile.exists() || outputFile.length() < 2048L) {
            throw IllegalStateException("MP4 final inválido")
        }
    }

    private fun copySamplesInterleaved(
        video: MediaExtractor,
        audio: MediaExtractor,
        muxer: MediaMuxer,
        videoTrack: Int,
        audioTrack: Int
    ) {
        // Keep samples from both tracks in presentation-time order in the MP4.
        val videoBuffer = ByteBuffer.allocate(4 * 1024 * 1024)
        val audioBuffer = ByteBuffer.allocate(256 * 1024)
        val info = MediaCodec.BufferInfo()
        var videoDone = false
        var audioDone = false

        while (!videoDone || !audioDone) {
            val videoTime = if (videoDone) Long.MAX_VALUE else video.sampleTime
            val audioTime = if (audioDone) Long.MAX_VALUE else audio.sampleTime
            val useVideo = videoTime <= audioTime
            val extractor = if (useVideo) video else audio
            val buffer = if (useVideo) videoBuffer else audioBuffer
            val track = if (useVideo) videoTrack else audioTrack

            if (extractor.sampleTime < 0L) {
                if (useVideo) videoDone = true else audioDone = true
                continue
            }

            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                if (useVideo) videoDone = true else audioDone = true
                continue
            }
            info.set(0, size, extractor.sampleTime.coerceAtLeast(0L), extractor.sampleFlags)
            muxer.writeSampleData(track, buffer, info)
            extractor.advance()
            if (extractor.sampleTime < 0L) {
                if (useVideo) videoDone = true else audioDone = true
            }
        }
    }
}
