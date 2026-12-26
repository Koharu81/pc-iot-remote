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

    suspend fun generate(prompt: String): Result<String> {
        return try {
            val response = model.generateContent(
                generateContentRequest(TextPart(prompt)) {
                    temperature = 0.2f
                    topK = 20
                }
            )
            val text = response.candidates.firstOrNull()?.text
            if (text.isNullOrBlank()) {
                Result.failure(IllegalStateException("Gemini Nano가 빈 응답을 반환했습니다."))
            } else {
                Result.success(text)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            Result.failure(IllegalStateException(describe(e), e))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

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
