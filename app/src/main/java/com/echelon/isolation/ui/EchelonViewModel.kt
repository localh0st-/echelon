package com.echelon.isolation.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.echelon.isolation.EchelonApp
import com.echelon.isolation.ai.KeyVerificationResult
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.ForegroundLiveState
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.model.ThreadFilterMode
import com.echelon.isolation.pipeline.CaptureMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class EchelonViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinator = (application as EchelonApp).coordinator

    val captureMode: StateFlow<CaptureMode> = coordinator.captureMode
    val foregroundState: StateFlow<ForegroundLiveState> = coordinator.foregroundState
    val settings: StateFlow<AppSettings> = coordinator.settings
    val hardwareProfile: StateFlow<PixelHardwareProfile> = coordinator.hardwareProfile
    val batchProgress: StateFlow<Float> = coordinator.batchProgress
    val secondsUntilNextBatch: StateFlow<Float> = coordinator.secondsUntilNextBatch
    val effectiveIntervalSec: StateFlow<Int> = coordinator.effectiveIntervalSec
    val ambientSummary: StateFlow<String> = coordinator.ambientSummary
    val activeBatchEngineLabel: StateFlow<String> = coordinator.activeBatchEngineLabel
    val playingUtteranceId: StateFlow<String?> = coordinator.playingUtteranceId
    val statusBannerMessage: StateFlow<String?> = coordinator.statusBannerMessage

    private val _filterMode = MutableStateFlow(ThreadFilterMode.ALL)
    val filterMode: StateFlow<ThreadFilterMode> = _filterMode.asStateFlow()

    private val _selectedUtteranceForSheet = MutableStateFlow<Pair<ConversationThread, DecodedUtterance>?>(null)
    val selectedUtteranceForSheet: StateFlow<Pair<ConversationThread, DecodedUtterance>?> =
        _selectedUtteranceForSheet.asStateFlow()

    private val _showSettingsSheet = MutableStateFlow(false)
    val showSettingsSheet: StateFlow<Boolean> = _showSettingsSheet.asStateFlow()

    private val _keyVerificationState = MutableStateFlow<KeyVerificationResult?>(null)
    val keyVerificationState: StateFlow<KeyVerificationResult?> = _keyVerificationState.asStateFlow()

    private val _isVerifyingKey = MutableStateFlow(false)
    val isVerifyingKey: StateFlow<Boolean> = _isVerifyingKey.asStateFlow()

    val filteredThreads: StateFlow<List<ConversationThread>> = combine(
        coordinator.backgroundThreads,
        _filterMode,
        settings
    ) { threads, filter, appSettings ->
        val minConf = appSettings.minConfidenceFilter
        threads.mapNotNull { thread ->
            val filteredUtterances = thread.utterances.filter { it.overallConfidence >= minConf }
            val adjusted = if (filteredUtterances.size == thread.utterances.size) {
                thread
            } else if (filteredUtterances.isEmpty()) {
                return@mapNotNull null
            } else {
                thread.copy(utterances = filteredUtterances)
            }

            when (filter) {
                ThreadFilterMode.ALL -> adjusted
                ThreadFilterMode.HIGH_CONFIDENCE -> {
                    if (adjusted.averageConfidence >= 0.70f || adjusted.isPinnedToForeground) adjusted else null
                }
                ThreadFilterMode.FOCUSED -> {
                    if (!adjusted.isMuted || adjusted.isPinnedToForeground) adjusted else null
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    fun startLiveMic() = coordinator.startLiveMicrophone()

    fun startCrowdSimulator() = coordinator.startCrowdSimulator()

    fun stopCapture() = coordinator.stopCapture()

    fun toggleVoiceLock() = coordinator.toggleVoiceLock()

    fun promoteThreadToForeground(speakerId: String) = coordinator.promoteThreadToForeground(speakerId)

    fun toggleThreadMute(speakerId: String) = coordinator.toggleThreadMute(speakerId)

    fun toggleLiveHeadphoneSolo(): Boolean = coordinator.toggleLiveHeadphoneSolo()

    fun cycleMicDirectionPreset() = coordinator.cycleMicDirectionPreset()

    fun playStem(utterance: DecodedUtterance) = coordinator.playStem(utterance)

    fun stopStemPlayback() = coordinator.stopStemPlayback()

    fun clearConversations() = coordinator.clearConversations()

    fun clearStatusBanner() = coordinator.clearStatusBanner()

    fun setFilterMode(mode: ThreadFilterMode) {
        _filterMode.value = mode
    }

    fun openConfidenceBreakdown(thread: ConversationThread, utterance: DecodedUtterance) {
        _selectedUtteranceForSheet.value = thread to utterance
    }

    fun dismissConfidenceBreakdown() {
        _selectedUtteranceForSheet.value = null
    }

    fun openSettings() {
        _showSettingsSheet.value = true
    }

    fun closeSettings() {
        _showSettingsSheet.value = false
    }

    fun updateSettings(updated: AppSettings) {
        coordinator.updateSettings(updated)
    }

    fun verifyGeminiKey(apiKey: String) {
        viewModelScope.launch {
            _isVerifyingKey.value = true
            _keyVerificationState.value = coordinator.verifyGeminiKey(apiKey)
            _isVerifyingKey.value = false
        }
    }
}
