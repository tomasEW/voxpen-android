package com.voxpen.app.ime

import com.voxpen.app.billing.ProStatus
import com.voxpen.app.billing.UsageLimiter
import com.voxpen.app.data.local.ApiKeyManager
import com.voxpen.app.data.local.PreferencesManager
import com.voxpen.app.data.local.RecordingStore
import com.voxpen.app.data.model.LlmProvider
import com.voxpen.app.data.model.SttLanguage
import com.voxpen.app.data.model.SttProvider
import com.voxpen.app.data.model.ToneStyle
import com.voxpen.app.data.model.VoiceCommand
import com.voxpen.app.data.repository.DictionaryRepository
import com.voxpen.app.data.repository.TranscriptionRepository
import com.voxpen.app.domain.usecase.RefineTextUseCase
import com.voxpen.app.domain.usecase.TranscribeAudioUseCase
import com.voxpen.app.util.RecordingValidator
import com.voxpen.app.util.VocabularyPromptBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

class RecordingController(
    private val transcribeUseCase: TranscribeAudioUseCase,
    private val refineTextUseCase: RefineTextUseCase,
    private val apiKeyManager: ApiKeyManager,
    private val preferencesManager: PreferencesManager,
    private val dictionaryRepository: DictionaryRepository,
    private val transcriptionRepository: TranscriptionRepository,
    private val recordingStore: RecordingStore,
    private val usageLimiter: UsageLimiter,
    private val proStatusProvider: () -> ProStatus,
    private val ioDispatcher: CoroutineDispatcher,
    private val messages: RecordingMessages = RecordingMessages.English,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var refinementEnabled: Boolean = PreferencesManager.DEFAULT_REFINEMENT_ENABLED
    private var sttModel: String = PreferencesManager.DEFAULT_STT_MODEL
    private var sttProvider: SttProvider = SttProvider.DEFAULT
    private var llmModel: String = PreferencesManager.DEFAULT_LLM_MODEL
    private var toneStyle: ToneStyle = ToneStyle.DEFAULT
    private var llmProvider: LlmProvider = LlmProvider.DEFAULT
    private var customLlmModel: String = ""
    private var customSttBaseUrl: String = ""
    private var translationEnabled: Boolean = PreferencesManager.DEFAULT_TRANSLATION_ENABLED
    private var translationTargetLanguage: SttLanguage = PreferencesManager.DEFAULT_TRANSLATION_TARGET_LANGUAGE

    init {
        scope.launch { preferencesManager.refinementEnabledFlow.collect { refinementEnabled = it } }
        scope.launch { preferencesManager.sttModelFlow.collect { sttModel = it } }
        scope.launch { preferencesManager.sttProviderFlow.collect { sttProvider = it } }
        scope.launch { preferencesManager.llmModelFlow.collect { llmModel = it } }
        scope.launch { preferencesManager.toneStyleFlow.collect { toneStyle = it } }
        scope.launch { preferencesManager.llmProviderFlow.collect { llmProvider = it } }
        scope.launch { preferencesManager.customLlmModelFlow.collect { customLlmModel = it } }
        scope.launch { preferencesManager.customSttBaseUrlFlow.collect { customSttBaseUrl = it } }
        scope.launch { preferencesManager.translationEnabledFlow.collect { translationEnabled = it } }
        scope.launch { preferencesManager.translationTargetLanguageFlow.collect { translationTargetLanguage = it } }
    }

    private val _uiState = MutableStateFlow<ImeUiState>(ImeUiState.Idle)
    val uiState: StateFlow<ImeUiState> = _uiState.asStateFlow()

    fun onStartRecording(startRecording: () -> Boolean) {
        if (_uiState.value == ImeUiState.Recording || _uiState.value == ImeUiState.Processing ||
            _uiState.value is ImeUiState.Refining) return
        val proStatus = proStatusProvider()
        if (!proStatus.isPro && !usageLimiter.canUseVoiceInput()) {
            val remaining = usageLimiter.remainingVoiceInputs()
            _uiState.value = ImeUiState.Error("Daily limit reached ($remaining remaining). Upgrade to Pro for unlimited use.")
            return
        }
        _uiState.value = ImeUiState.Idle
        val started = try {
            startRecording()
        } catch (e: Exception) {
            Timber.w(e, "audio_recording_start_failed")
            false
        }
        _uiState.value = if (started) ImeUiState.Recording else ImeUiState.Error("Unable to start microphone recording.")
    }

    /** Claim the stop before suspending to read preferences or dispatching recorder work. */
    fun beginStopping(): Boolean {
        if (_uiState.value != ImeUiState.Recording) return false
        _uiState.value = ImeUiState.Processing
        return true
    }

    fun resetForNewEditor() {
        when (_uiState.value) {
            ImeUiState.Recording,
            ImeUiState.Processing,
            is ImeUiState.Refining,
            ImeUiState.Editing,
            is ImeUiState.EditInstruction -> Unit
            else -> _uiState.value = ImeUiState.Idle
        }
    }

    /**
     * A Refined state is an event as well as display data: the IME commits refined text when it sees it.
     * StateFlow replays its latest value to a newly-created input view, so leaving Refined as the current
     * state would commit the same text again after switching keyboards. After the first successful commit,
     * retain only the harmless original-text Result for display/copy purposes.
     */
    fun consumeRefinedResult(originalText: String) {
        if (_uiState.value is ImeUiState.Refined) {
            _uiState.value = ImeUiState.Result(originalText)
        }
    }

    fun onStopRecording(
        stopRecording: () -> ByteArray,
        language: SttLanguage,
        editMode: Boolean = false,
        toneOverride: ToneStyle? = null,
    ) {
        val pcmData = stopRecording()

        when (RecordingValidator.validate(pcmData)) {
            RecordingValidator.Result.TooShort -> { _uiState.value = ImeUiState.Error(messages.recordingTooShort()); return }
            RecordingValidator.Result.Silent -> { _uiState.value = ImeUiState.Error(messages.recordingTooQuiet()); return }
            RecordingValidator.Result.Valid -> Unit
        }

        val currentSttProvider = sttProvider
        val apiKey = apiKeyManager.getSttApiKey(currentSttProvider)
        if (apiKey.isNullOrBlank() && currentSttProvider != SttProvider.Custom) {
            _uiState.value = ImeUiState.Error(messages.apiKeyNotConfigured())
            return
        }

        val effectiveTone = toneOverride ?: toneStyle
        _uiState.value = ImeUiState.Processing
        scope.launch {
            val proStatus = proStatusProvider()
            val vocabulary = dictionaryRepository.getWords(80)
            val whisperPrompt = if (vocabulary.isNotEmpty()) VocabularyPromptBuilder.buildWhisperPrompt(language, vocabulary) else null
            val sttBaseUrl = customSttBaseUrl.ifBlank { null }
            val result = transcribeUseCase(
                pcmData = pcmData,
                language = language,
                apiKey = apiKey.orEmpty(),
                model = sttModel,
                vocabularyHint = whisperPrompt,
                provider = currentSttProvider,
                customSttBaseUrl = sttBaseUrl,
            )
            result.fold(
                onSuccess = { originalText ->
                    if (!proStatus.isPro) usageLimiter.incrementVoiceInput()
                    if (editMode) { _uiState.value = ImeUiState.EditInstruction(originalText); return@launch }
                    val command = VoiceCommandRecognizer.recognize(originalText)
                    if (command != null) { _uiState.value = ImeUiState.CommandDetected(command); return@launch }
                    val shouldRefine = refinementEnabled && canUseRefinement(proStatus)
                    if (!shouldRefine) { _uiState.value = ImeUiState.Result(originalText); return@launch }
                    _uiState.value = ImeUiState.Refining(originalText)
                    if (!proStatus.isPro) usageLimiter.incrementRefinement()
                    val allVocabulary = dictionaryRepository.getWords(500)
                    val langKey = PreferencesManager.languageToKey(language)
                    val customPrompt = preferencesManager.customPromptFlow(langKey).first()
                    val resolvedModel = if (llmProvider == LlmProvider.Custom) customLlmModel.ifBlank { llmModel } else llmModel
                    val customBaseUrl = if (llmProvider == LlmProvider.Custom) apiKeyManager.getCustomBaseUrl() else null
                    val llmApiKey = apiKeyManager.getApiKey(llmProvider).orEmpty()
                    val refinedResult = refineTextUseCase(
                        originalText, language, llmApiKey, resolvedModel, allVocabulary, customPrompt,
                        effectiveTone, llmProvider, customBaseUrl, translationEnabled, translationTargetLanguage,
                    )
                    _uiState.value = refinedResult.fold(
                        onSuccess = { refinedText -> ImeUiState.Refined(original = originalText, refined = refinedText) },
                        onFailure = { error ->
                            Timber.w(error, "refinement_failed provider=%s model=%s; keeping original transcription visible", llmProvider.key, resolvedModel)
                            ImeUiState.Result(originalText)
                        },
                    )
                },
                onFailure = {
                    val message = messages.transcriptionFailed(it.message)
                    runCatching {
                        val audioPath = recordingStore.saveLiveRecording(pcmData)
                        transcriptionRepository.insertFailedLive(audioPath = audioPath, provider = currentSttProvider, language = language, errorMessage = message)
                    }.onFailure { saveError -> Timber.w(saveError, "failed_recording_save_failed provider=%s", currentSttProvider.key) }
                    _uiState.value = ImeUiState.Error(message)
                },
            )
        }
    }

    private fun canUseRefinement(proStatus: ProStatus): Boolean = proStatus.isPro || usageLimiter.canUseRefinement()
    fun failRecording(message: String) { _uiState.value = ImeUiState.Error(message) }
    fun dismiss() { _uiState.value = ImeUiState.Idle }
    fun destroy() { scope.cancel() }
}
