package com.example.ui.chat

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiChatRepository
import com.example.ai.ChatTurn
import com.example.data.local.AppDatabase
import com.example.data.local.ConversationEntity
import com.example.data.local.MessageEntity
import com.example.data.preferences.AnswerMode
import com.example.data.preferences.UserPreferencesRepository
import com.example.util.ImageAttachmentHelper
import com.example.util.TtsController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "ChatViewModel"

sealed interface GenerationStatus {
    data object Idle : GenerationStatus
    data object Thinking : GenerationStatus
    data class Streaming(val partialText: String) : GenerationStatus
    data class Error(val message: String) : GenerationStatus
}

data class ChatUiState(
    val conversations: List<ConversationEntity> = emptyList(),
    val activeConversationId: Long? = null,
    val messages: List<MessageEntity> = emptyList(),
    val generationStatus: GenerationStatus = GenerationStatus.Idle,
    val answerMode: AnswerMode = AnswerMode.BALANCED,
    val autoSpeakAnswers: Boolean = false,
    val speakingMessageId: Long? = null,
    val pendingImagePath: String? = null
)

class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val db = AppDatabase.getInstance(application)
    private val chatDao = db.chatDao()
    private val prefsRepo = UserPreferencesRepository(application)
    private val aiRepository = AiChatRepository()
    private val ttsController = TtsController(application)

    private val activeConversationId = MutableStateFlow<Long?>(null)
    private val generationStatus = MutableStateFlow<GenerationStatus>(GenerationStatus.Idle)
    private val pendingImagePath = MutableStateFlow<String?>(null)

    private var activeGenerationJob: Job? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val activeMessages = activeConversationId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else chatDao.observeMessages(id)
    }

    val uiState: StateFlow<ChatUiState> = combine(
        chatDao.observeConversations(),
        activeConversationId,
        activeMessages,
        generationStatus,
        prefsRepo.answerMode,
        prefsRepo.autoSpeakAnswers,
        ttsController.speakingMessageId,
        pendingImagePath
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        ChatUiState(
            conversations = values[0] as List<ConversationEntity>,
            activeConversationId = values[1] as Long?,
            messages = values[2] as List<MessageEntity>,
            generationStatus = values[3] as GenerationStatus,
            answerMode = values[4] as AnswerMode,
            autoSpeakAnswers = values[5] as Boolean,
            speakingMessageId = values[6] as Long?,
            pendingImagePath = values[7] as String?
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ChatUiState()
    )

    fun startNewChat() {
        activeGenerationJob?.cancel()
        generationStatus.value = GenerationStatus.Idle
        ttsController.stop()
        clearPendingImage()
        activeConversationId.value = null
    }

    fun selectConversation(conversationId: Long) {
        if (activeConversationId.value == conversationId) return
        activeGenerationJob?.cancel()
        generationStatus.value = GenerationStatus.Idle
        ttsController.stop()
        clearPendingImage()
        activeConversationId.value = conversationId
    }

    fun deleteConversation(conversationId: Long) {
        viewModelScope.launch {
            val msgs = chatDao.getMessagesOnce(conversationId)
            msgs.forEach { ImageAttachmentHelper.deleteFileQuietly(it.imagePath) }
            chatDao.deleteConversation(conversationId)
            if (activeConversationId.value == conversationId) {
                activeGenerationJob?.cancel()
                generationStatus.value = GenerationStatus.Idle
                ttsController.stop()
                activeConversationId.value = null
            }
        }
    }

    fun setAnswerMode(mode: AnswerMode) {
        viewModelScope.launch {
            prefsRepo.setAnswerMode(mode)
            activeConversationId.value?.let { id ->
                chatDao.updateConversationMode(id, mode.name)
            }
        }
    }

    fun setAutoSpeakAnswers(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepo.setAutoSpeakAnswers(enabled)
            if (!enabled) {
                ttsController.stop()
            }
        }
    }

    fun toggleSpeakMessage(messageId: Long, text: String) {
        ttsController.toggleSpeak(messageId, text)
    }

    fun attachImageUri(uri: Uri) {
        viewModelScope.launch {
            val savedPath = ImageAttachmentHelper.savePickedImage(getApplication(), uri)
            if (savedPath != null) {
                val previous = pendingImagePath.value
                pendingImagePath.value = savedPath
                if (previous != null && previous != savedPath) {
                    ImageAttachmentHelper.deleteFileQuietly(previous)
                }
            }
        }
    }

    fun clearPendingImage() {
        val current = pendingImagePath.value
        pendingImagePath.value = null
        ImageAttachmentHelper.deleteFileQuietly(current)
    }

    fun dismissError() {
        if (generationStatus.value is GenerationStatus.Error) {
            generationStatus.value = GenerationStatus.Idle
        }
    }

    fun askQuestion(rawQuestion: String) {
        val question = rawQuestion.trim()
        val attachedImage = pendingImagePath.value
        if (question.isBlank() && attachedImage == null) return
        if (generationStatus.value is GenerationStatus.Thinking ||
            generationStatus.value is GenerationStatus.Streaming
        ) {
            return
        }

        pendingImagePath.value = null
        ttsController.stop()

        activeGenerationJob = viewModelScope.launch {
            val currentMode = uiState.value.answerMode
            val shouldAutoSpeak = uiState.value.autoSpeakAnswers
            val now = System.currentTimeMillis()

            val convId = activeConversationId.value ?: run {
                val titleText = question.ifBlank { "Image question" }.take(48)
                val newId = chatDao.insertConversation(
                    ConversationEntity(
                        title = titleText,
                        updatedAt = now,
                        answerMode = currentMode.name
                    )
                )
                activeConversationId.value = newId
                newId
            }

            val existingMessages = chatDao.getMessagesOnce(convId)
                .filter { !it.isError }

            val userMsgText = question.ifBlank { "Explain what is in this image." }
            chatDao.insertMessage(
                MessageEntity(
                    conversationId = convId,
                    role = "user",
                    content = userMsgText,
                    imagePath = attachedImage,
                    createdAt = now
                )
            )
            chatDao.updateConversationTime(convId, now)

            runAnswerGeneration(
                conversationId = convId,
                historyMessages = existingMessages,
                questionText = userMsgText,
                imagePath = attachedImage,
                mode = currentMode,
                autoSpeak = shouldAutoSpeak
            )
        }
    }

    fun retryLastQuestion() {
        val convId = activeConversationId.value ?: return
        if (generationStatus.value is GenerationStatus.Thinking ||
            generationStatus.value is GenerationStatus.Streaming
        ) {
            return
        }

        activeGenerationJob = viewModelScope.launch {
            val allMessages = chatDao.getMessagesOnce(convId)
            val lastUserMsg = allMessages.lastOrNull { it.role == "user" } ?: return@launch
            // Remove trailing error or model reply if regenerating
            val trailingToDelete = allMessages.dropWhile { it.id <= lastUserMsg.id }
            trailingToDelete.forEach { chatDao.deleteMessage(it.id) }

            val historyBeforeQuestion = allMessages
                .filter { it.id < lastUserMsg.id && !it.isError }

            runAnswerGeneration(
                conversationId = convId,
                historyMessages = historyBeforeQuestion,
                questionText = lastUserMsg.content,
                imagePath = lastUserMsg.imagePath,
                mode = uiState.value.answerMode,
                autoSpeak = uiState.value.autoSpeakAnswers
            )
        }
    }

    private suspend fun runAnswerGeneration(
        conversationId: Long,
        historyMessages: List<MessageEntity>,
        questionText: String,
        imagePath: String?,
        mode: AnswerMode,
        autoSpeak: Boolean
    ) {
        generationStatus.value = GenerationStatus.Thinking
        try {
            // Include last 12 turns with any attached bitmaps so context stays crisp & bounded
            val recentHistory = historyMessages.takeLast(12).map { msg ->
                ChatTurn(
                    role = msg.role,
                    text = msg.content,
                    bitmap = ImageAttachmentHelper.loadBitmapFromPath(msg.imagePath)
                )
            }
            val currentBitmap = ImageAttachmentHelper.loadBitmapFromPath(imagePath)

            val fullReply = aiRepository.streamAnswer(
                history = recentHistory,
                questionText = questionText,
                questionBitmap = currentBitmap,
                mode = mode,
                onChunk = { partial ->
                    generationStatus.value = GenerationStatus.Streaming(partial)
                }
            )

            if (fullReply.isNotBlank()) {
                val replyTime = System.currentTimeMillis()
                val insertedId = chatDao.insertMessage(
                    MessageEntity(
                        conversationId = conversationId,
                        role = "model",
                        content = fullReply,
                        createdAt = replyTime
                    )
                )
                chatDao.updateConversationTime(conversationId, replyTime)
                generationStatus.value = GenerationStatus.Idle
                if (autoSpeak) {
                    ttsController.speak(insertedId, fullReply)
                }
            } else {
                val msg = "AnswerBot returned an empty response. Please try asking again."
                Log.e(TAG, msg)
                generationStatus.value = GenerationStatus.Error(msg)
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Answer generation timed out after fallback attempt", e)
            generationStatus.value = GenerationStatus.Error(
                "The request timed out. Please check your connection and try again."
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate answer", e)
            generationStatus.value = GenerationStatus.Error(
                e.localizedMessage ?: "Unable to get an answer right now. Please try again."
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        ttsController.shutdown()
    }
}
