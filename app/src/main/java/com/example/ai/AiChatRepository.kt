package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.example.data.preferences.AnswerMode
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.util.EnumMap

private const val TAG = "AiChatRepository"
private const val PRIMARY_MODEL_NAME = "gemini-4-hydrogen"
private const val FALLBACK_MODEL_NAME = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class ChatTurn(
    val role: String,
    val text: String,
    val bitmap: Bitmap? = null
)

class AiChatRepository {
    private val primaryModels = EnumMap<AnswerMode, GenerativeModel>(AnswerMode::class.java)
    private val fallbackModels = EnumMap<AnswerMode, GenerativeModel>(AnswerMode::class.java)

    private fun buildSystemInstruction(mode: AnswerMode): Content = content {
        text(
            "You are AnswerBot, a fast, knowledgeable, and reliable AI assistant that automatically answers any question the user asks across science, technology, coding, math, history, writing, everyday tasks, and image analysis. " +
                mode.instructionSuffix +
                " If a question is ambiguous, give the best direct answer first and briefly mention any relevant assumptions. Use clean formatting with short paragraphs, bullet points, or code blocks where helpful."
        )
    }

    private fun createModel(
        modelName: String,
        level: ThinkingLevel,
        mode: AnswerMode
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        generationConfig = generationConfig {
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        },
        systemInstruction = buildSystemInstruction(mode)
    )

    private fun getPrimaryModel(mode: AnswerMode): GenerativeModel = synchronized(primaryModels) {
        primaryModels.getOrPut(mode) {
            // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL with HTTP 400; LOW keeps latency low safely.
            createModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW, mode)
        }
    }

    private fun getFallbackModel(mode: AnswerMode): GenerativeModel = synchronized(fallbackModels) {
        fallbackModels.getOrPut(mode) {
            createModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL, mode)
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        mode: AnswerMode,
        block: suspend (GenerativeModel) -> T
    ): T {
        val primary = getPrimaryModel(mode)
        val fallback = getFallbackModel(mode)
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun streamAnswer(
        history: List<ChatTurn>,
        questionText: String,
        questionBitmap: Bitmap?,
        mode: AnswerMode,
        onChunk: (String) -> Unit
    ): String {
        val sdkHistory = history.map { turn ->
            content(role = turn.role) {
                turn.bitmap?.let { image(it) }
                if (turn.text.isNotBlank()) {
                    text(turn.text)
                }
            }
        }

        val currentPrompt = content(role = "user") {
            questionBitmap?.let { image(it) }
            if (questionText.isNotBlank()) {
                text(questionText)
            } else if (questionBitmap != null) {
                text("Please analyze this image and answer what is shown.")
            }
        }

        return runWithFallback(mode) { model ->
            val chat = model.startChat(history = sdkHistory)
            val accumulated = StringBuilder()
            chat.sendMessageStream(currentPrompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onChunk(accumulated.toString())
                }
            }
            accumulated.toString()
        }
    }
}
