package com.example.data

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Environment
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class SpeakViewModel(application: Application) : AndroidViewModel(application), TextToSpeech.OnInitListener {

    private val database = AppDatabase.getDatabase(application)
    private val repository = SpeakRepository(database.speakDao())

    // Database state flows
    val allHistory: StateFlow<List<SpeakItem>> = repository.allItems.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val favoriteSnippets: StateFlow<List<SpeakItem>> = repository.favoriteItems.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    // TTS engine instance
    private var tts: TextToSpeech? = null

    // UI state flows
    private val _isTtsReady = MutableStateFlow(false)
    val isTtsReady: StateFlow<Boolean> = _isTtsReady.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _languages = MutableStateFlow<List<Locale>>(emptyList())
    val languages: StateFlow<List<Locale>> = _languages.asStateFlow()

    private val _selectedLanguage = MutableStateFlow<Locale?>(null)
    val selectedLanguage: StateFlow<Locale?> = _selectedLanguage.asStateFlow()

    private val _voices = MutableStateFlow<List<Voice>>(emptyList())
    val voices: StateFlow<List<Voice>> = _voices.asStateFlow()

    private val _selectedVoice = MutableStateFlow<Voice?>(null)
    val selectedVoice: StateFlow<Voice?> = _selectedVoice.asStateFlow()

    private val _pitch = MutableStateFlow(1.0f)
    val pitch: StateFlow<Float> = _pitch.asStateFlow()

    private val _rate = MutableStateFlow(1.0f)
    val rate: StateFlow<Float> = _rate.asStateFlow()

    private val _textInput = MutableStateFlow("")
    val textInput: StateFlow<String> = _textInput.asStateFlow()

    private val _exportStatus = MutableStateFlow<String?>(null)
    val exportStatus: StateFlow<String?> = _exportStatus.asStateFlow()

    init {
        tts = TextToSpeech(application, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            setupTtsEngine()
        } else {
            Log.e("SpeakViewModel", "TTS Initialization failed!")
            _isTtsReady.value = false
        }
    }

    private fun setupTtsEngine() {
        val currentTts = tts ?: return

        // Set utterance progress listener
        currentTts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isPlaying.value = true
            }

            override fun onDone(utteranceId: String?) {
                _isPlaying.value = false
                _exportStatus.value = null
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _isPlaying.value = false
                _exportStatus.value = "Error occurred"
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                _isPlaying.value = false
                _exportStatus.value = "Error code: $errorCode"
            }
        })

        // Fetch languages and voices
        val allVoices = try {
            currentTts.voices?.toList() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }

        if (allVoices.isNotEmpty()) {
            _voices.value = allVoices
            // Group distinct locales that are actually supported/installed
            val supportedLocales = allVoices
                .map { it.locale }
                .distinctBy { it.language + "_" + it.country }
                .sortedBy { it.displayName }
            
            _languages.value = supportedLocales

            // Default to system default locale or English if not found
            val defaultLocale = Locale.getDefault()
            val bestLocale = supportedLocales.find { it.language == defaultLocale.language }
                ?: supportedLocales.find { it.language == "en" }
                ?: supportedLocales.firstOrNull()

            bestLocale?.let { setLanguage(it) }
        } else {
            // Fallback for older devices or custom TTS engines
            val defaultLocales = Locale.getAvailableLocales().filter { locale ->
                try {
                    val res = currentTts.isLanguageAvailable(locale)
                    res >= TextToSpeech.LANG_AVAILABLE
                } catch (e: Exception) {
                    false
                }
            }.sortedBy { it.displayName }

            _languages.value = defaultLocales
            val defaultLocale = Locale.getDefault()
            val bestLocale = defaultLocales.find { it.language == defaultLocale.language }
                ?: defaultLocales.find { it.language == "en" }
                ?: defaultLocales.firstOrNull()

            bestLocale?.let { setLanguage(it) }
        }

        _isTtsReady.value = true
    }

    fun setTextInput(text: String) {
        _textInput.value = text
    }

    fun setLanguage(locale: Locale) {
        _selectedLanguage.value = locale
        tts?.language = locale

        // Filter voices for this language
        val allVoices = tts?.voices?.toList() ?: emptyList()
        val languageVoices = allVoices.filter { it.locale.language == locale.language }
            .sortedBy { it.name }
        
        _voices.value = languageVoices

        // Choose a default voice
        val currentDefaultVoice = tts?.defaultVoice
        val bestVoice = if (currentDefaultVoice != null && currentDefaultVoice.locale.language == locale.language) {
            currentDefaultVoice
        } else {
            languageVoices.find { !it.isNetworkConnectionRequired } 
                ?: languageVoices.firstOrNull()
        }

        bestVoice?.let { setVoice(it) }
    }

    fun setVoice(voice: Voice) {
        _selectedVoice.value = voice
        try {
            tts?.voice = voice
        } catch (e: Exception) {
            Log.e("SpeakViewModel", "Error setting voice: ${e.message}")
        }
    }

    fun setPitch(value: Float) {
        _pitch.value = value
        tts?.setPitch(value)
    }

    fun setRate(value: Float) {
        _rate.value = value
        tts?.setSpeechRate(value)
    }

    fun speak() {
        val text = _textInput.value
        if (text.isBlank() || !_isTtsReady.value) return

        // Update settings in engine before speaking
        _pitch.value.let { tts?.setPitch(it) }
        _rate.value.let { tts?.setSpeechRate(it) }
        _selectedVoice.value?.let { tts?.voice = it }

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "speak_utterance")
        }

        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "speak_utterance")
        _isPlaying.value = true

        // Insert into history as a background task
        saveSpeechToDatabase(text)
    }

    fun stop() {
        tts?.stop()
        _isPlaying.value = false
    }

    fun exportToAudioFile(context: Context, text: String, onComplete: (File?) -> Unit) {
        if (text.isBlank() || !_isTtsReady.value) {
            onComplete(null)
            return
        }

        _exportStatus.value = "Exporting..."

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val outputDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) 
                    ?: context.cacheDir
                val outputFile = File(outputDir, "Speakify_${System.currentTimeMillis()}.wav")

                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "export_utterance")
                }

                // Call synthesize to file
                val result = tts?.synthesizeToFile(text, params, outputFile, "export_utterance")

                if (result == TextToSpeech.SUCCESS) {
                    withContext(Dispatchers.Main) {
                        _exportStatus.value = "Exported successfully!"
                        onComplete(outputFile)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        _exportStatus.value = "Export failed"
                        onComplete(null)
                    }
                }
            } catch (e: Exception) {
                Log.e("SpeakViewModel", "Export error: ${e.message}")
                withContext(Dispatchers.Main) {
                    _exportStatus.value = "Export failed: ${e.message}"
                    onComplete(null)
                }
            }
        }
    }

    // Database Actions
    fun saveSpeechToDatabase(text: String, title: String = "") {
        if (text.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val langCode = _selectedLanguage.value?.language ?: "en"
            val langName = _selectedLanguage.value?.displayName ?: "English"
            val item = SpeakItem(
                text = text,
                title = title,
                languageCode = langCode,
                languageName = langName,
                pitch = _pitch.value,
                rate = _rate.value,
                isFavorite = false
            )
            repository.insertItem(item)
        }
    }

    fun toggleFavorite(id: Int, currentFavorite: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.updateFavoriteStatus(id, !currentFavorite)
        }
    }

    fun saveSnippetDirectly(text: String, title: String) {
        if (text.isBlank() || title.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val langCode = _selectedLanguage.value?.language ?: "en"
            val langName = _selectedLanguage.value?.displayName ?: "English"
            val item = SpeakItem(
                text = text,
                title = title,
                languageCode = langCode,
                languageName = langName,
                pitch = _pitch.value,
                rate = _rate.value,
                isFavorite = true
            )
            repository.insertItem(item)
        }
    }

    fun deleteItem(item: SpeakItem) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteItem(item)
        }
    }

    fun deleteItemById(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteItemById(id)
        }
    }

    fun clearHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearHistoryOnly()
        }
    }

    override fun onCleared() {
        super.onCleared()
        tts?.shutdown()
    }
}
