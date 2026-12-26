package live.koharu.pcremote.ai

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

sealed interface AiStatus {
    data object Unknown : AiStatus
    data object Available : AiStatus
    data object Downloadable : AiStatus
    data object Downloading : AiStatus
    data class Unavailable(val reason: String? = null) : AiStatus
    data class Error(val message: String) : AiStatus
}

/** One on-device generation result together with the metadata used for diagnostics. */
data class AiGenOutput(
    val text: String,
    val finishReason: Int? = null,
    val promptTokens: Int? = null,
    val outputTokens: Int? = null,
) {
    /** Short one-line metadata tag shown next to the raw reply in diagnostics. */
    fun metaLine(): String = buildString {
        append("finish=").append(finishReason?.toString() ?: "?")
        if (promptTokens != null || outputTokens != null) {
            append(" · tokens ").append(promptTokens ?: "?").append("→").append(outputTokens ?: "?")
        }
    }
}

/**
 * Thin wrapper over ML Kit GenAI Prompt API (`com.google.mlkit:genai-prompt`)
 * — on-device Gemini Nano through Android AICore. Every call is guarded so a
 * missing/unsupported AICore never breaks the regular remote-control features.
 */
class LocalAi {
    private val model: GenerativeModel by lazy { Generation.getClient() }

    suspend fun checkStatus(): AiStatus {
        return try {
            when (model.checkStatus()) {
                FeatureStatus.AVAILABLE -> AiStatus.Available
                FeatureStatus.DOWNLOADABLE -> AiStatus.Downloadable
                FeatureStatus.DOWNLOADING -> AiStatus.Downloading
                FeatureStatus.UNAVAILABLE -> AiStatus.Unavailable(null)
                else -> AiStatus.Unknown
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            AiStatus.Error(describe(e))
        } catch (e: Exception) {
            AiStatus.Error(e.message ?: "상태 확인 실패")
        }
    }

    suspend fun baseModelName(): String? = try {
        model.getBaseModelName().takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Total token limit (input + output) reported by AICore for this device; null when unknown. */
    suspend fun tokenLimit(): Int? = try {
        model.getTokenLimit().takeIf { it > 0 }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Input token count of [prompt] as measured by the on-device model; null when unknown. */
    suspend fun countTokens(prompt: String): Int? = try {
        model.countTokens(generateContentRequest(TextPart(prompt)) { temperature = 0.2f; topK = 20 }).totalTokens.takeIf { it > 0 }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Download flow for `FeatureStatus.DOWNLOADABLE` devices. */
    fun download(): Flow<DownloadStatus> = model.download()

    suspend fun warmup() {
        try {
            model.warmup()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Generation with finish reason / token usage metadata for diagnostics. */
    suspend fun generateDetailed(prompt: String, maxOutputTokens: Int? = null): Result<AiGenOutput> {
        return try {
            val response = model.generateContent(
                generateContentRequest(TextPart(prompt)) {
                    temperature = 0.2f
                    topK = 20
                    if (maxOutputTokens != null) this.maxOutputTokens = maxOutputTokens
                }
            )
            val candidate = response.candidates.firstOrNull()
            val meta = response.usageMetadata
            val output = AiGenOutput(
                text = candidate?.text?.trim().orEmpty(),
                finishReason = candidate?.finishReason,
                promptTokens = meta?.promptTokenCount,
                outputTokens = meta?.candidatesTokenCount,
            )
            if (output.text.isBlank()) {
                Result.failure(IllegalStateException("Gemini Nano가 빈 응답을 반환했습니다. (${output.metaLine()})"))
            } else {
                Result.success(output)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            Result.failure(IllegalStateException(describe(e), e))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun generate(prompt: String): Result<String> =
        generateDetailed(prompt).map { it.text }

    fun close() {
        try {
            model.close()
        } catch (_: Exception) {
        }
    }

    private fun describe(e: GenAiException): String {
        val msg = e.message?.takeIf { it.isNotBlank() } ?: "AICore 오류"
        return "$msg (code ${e.errorCode})"
    }
}
