package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "answerbot_prefs")

enum class AnswerMode(
    val label: String,
    val description: String,
    val instructionSuffix: String
) {
    BALANCED(
        label = "Balanced",
        description = "Clear, complete answers for everyday questions",
        instructionSuffix = "Give clear, well-structured, accurate answers that get straight to the point while covering key details."
    ),
    CONCISE(
        label = "Quick",
        description = "Short, crisp answers in seconds",
        instructionSuffix = "Be ultra-concise. Answer directly in 1 to 3 crisp sentences or brief bullet points unless more detail is strictly needed."
    ),
    DETAILED(
        label = "Deep Dive",
        description = "Thorough explanations with examples and context",
        instructionSuffix = "Provide a comprehensive, well-organized explanation with context, examples, and practical takeaways."
    ),
    STEP_BY_STEP(
        label = "Step-by-Step",
        description = "Guided breakdowns for math, code, and how-tos",
        instructionSuffix = "Break down the answer into clear numbered steps so the user can easily follow every part of the reasoning."
    );

    companion object {
        fun fromKey(value: String?): AnswerMode =
            entries.firstOrNull { it.name == value } ?: BALANCED
    }
}

class UserPreferencesRepository(private val context: Context) {
    private object Keys {
        val ANSWER_MODE = stringPreferencesKey("answer_mode")
        val AUTO_SPEAK = booleanPreferencesKey("auto_speak_answers")
    }

    val answerMode: Flow<AnswerMode> = context.dataStore.data.map { prefs ->
        AnswerMode.fromKey(prefs[Keys.ANSWER_MODE])
    }

    val autoSpeakAnswers: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.AUTO_SPEAK] ?: false
    }

    suspend fun setAnswerMode(mode: AnswerMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ANSWER_MODE] = mode.name
        }
    }

    suspend fun setAutoSpeakAnswers(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_SPEAK] = enabled
        }
    }
}
