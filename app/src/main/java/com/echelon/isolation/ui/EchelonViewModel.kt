package com.echelon.isolation.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.echelon.isolation.EchelonApp
import com.echelon.isolation.ai.KeyVerificationResult
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.ConversationThread
import com.echelon.isolation.model.DashboardTab
import com.echelon.isolation.model.DecodedUtterance
import com.echelon.isolation.model.ForegroundLiveState
import com.echelon.isolation.model.PixelHardwareProfile
import com.echelon.isolation.model.ThreadFilterMode
import com.echelon.isolation.model.TranscriptLogEntry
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
    val inverseCancellationState = coordinator.inverseCancellationState
    val playingUtteranceId: StateFlow<String?> = coordinator.playingUtteranceId
    val externalSpeakerState = coordinator.externalSpeakerState
    val apiUsage = coordinator.apiUsage
    val statusBannerMessage: StateFlow<String?> = coordinator.statusBannerMessage

    private val _selectedTab = MutableStateFlow(DashboardTab.TRANSCRIPTS)
    val selectedTab: StateFlow<DashboardTab> = _selectedTab.asStateFlow()

    private val _filterMode = MutableStateFlow(ThreadFilterMode.ALL)
    val filterMode: StateFlow<ThreadFilterMode> = _filterMode.asStateFlow()

    private val _selectedUtteranceForSheet = MutableStateFlow<Pair<ConversationThread, DecodedUtterance>?>(null)
    val selectedUtteranceForSheet: StateFlow<Pair<ConversationThread, DecodedUtterance>?> =
        _selectedUtteranceForSheet.asStateFlow()

    private val _showSettingsSheet = MutableStateFlow(false)
    val showSettingsSheet: StateFlow<Boolean> = _showSettingsSheet.asStateFlow()

    private val _showHelpSheet = MutableStateFlow(false)
    val showHelpSheet: StateFlow<Boolean> = _showHelpSheet.asStateFlow()

    private val _keyVerificationState = MutableStateFlow<KeyVerificationResult?>(null)
    val keyVerificationState: StateFlow<KeyVerificationResult?> = _keyVerificationState.asStateFlow()

    private val _isVerifyingKey = MutableStateFlow(false)
    val isVerifyingKey: StateFlow<Boolean> = _isVerifyingKey.asStateFlow()

    val filteredThreads: StateFlow<List<ConversationThread>> = combine(
        coordinator.backgroundThreads,
        _filterMode,
        settings
    ) { threads, filter, appSettings ->
        val minConvConf = appSettings.minConfidenceFilter
        threads.mapNotNull { thread ->
            val filteredUtterances = thread.utterances.filter { it.conversationConfidence >= minConvConf }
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
                    if (adjusted.conversationConfidence >= 0.70f || adjusted.isPinnedToForeground) adjusted else null
                }
                ThreadFilterMode.FOCUSED -> {
                    if (!adjusted.isMuted || adjusted.isPinnedToForeground) adjusted else null
                }
            }
        }.distinctBy { it.speakerId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val filteredTranscriptHistory: StateFlow<List<TranscriptLogEntry>> = combine(
        coordinator.transcriptHistory,
        _filterMode,
        settings
    ) { entries, filter, appSettings ->
        val minConvConf = appSettings.minConfidenceFilter
        entries.filter { entry ->
            val passesMin = entry.utterance.conversationConfidence >= minConvConf
            val passesMode = when (filter) {
                ThreadFilterMode.ALL -> true
                ThreadFilterMode.HIGH_CONFIDENCE -> entry.utterance.conversationConfidence >= 0.70f || entry.isForeground
                ThreadFilterMode.FOCUSED -> entry.isForeground || entry.utterance.conversationConfidence >= 0.55f
            }
            passesMin && passesMode
        }.asReversed().distinctBy { it.utterance.id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    fun selectTab(tab: DashboardTab) {
        _selectedTab.value = tab
    }

    fun startLiveMic() = coordinator.startLiveMicrophone()

    fun startCrowdSimulator() = coordinator.startCrowdSimulator()

    fun toggleExternalSpeakerTest() = coordinator.toggleExternalSpeakerTest()

    fun toggleCloudAiEnabled(enable: Boolean) {
        val ok = coordinator.toggleCloudAiEnabled(enable)
        if (!ok && enable) {
            _showSettingsSheet.value = true
        }
    }

    fun clearApiQuotaLocks() = coordinator.clearApiQuotaLocks()

    fun resetApiUsageCounters() = coordinator.resetApiUsageCounters()

    fun triggerPostHocSongLookupAndReClean() = coordinator.triggerPostHocSongLookupAndReClean()

    fun toggleAncFallback() {
        val cur = settings.value
        updateSettings(cur.copy(enableAncFallback = !cur.enableAncFallback))
    }

    fun toggleVoicePeel() {
        val cur = settings.value
        updateSettings(cur.copy(enableVoicePeel = !cur.enableVoicePeel))
    }

    fun toggleSimulatedUnmatchedSong() {
        val cur = settings.value
        updateSettings(cur.copy(simulateUnmatchedSong = !cur.simulateUnmatchedSong))
    }

    fun importAudioFile(uri: Uri) {
        _selectedTab.value = DashboardTab.TRANSCRIPTS
        coordinator.importAndTranscribeWavUri(uri)
    }

    fun buildPlainTextTranscript(): String = coordinator.buildPlainTextTranscriptExport()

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

    fun openConfidenceBreakdownFromEntry(entry: TranscriptLogEntry) {
        val syntheticThread = ConversationThread(
            speakerId = entry.utterance.speakerId,
            displayLabel = entry.speakerLabel,
            topicHint = entry.topicHint,
            colorIndex = entry.colorIndex,
            meanPitchHz = 0f,
            signalLevelLabel = if (entry.isForeground) "Dominant" else "Background",
            voiceprint = FloatArray(0),
            utterances = listOf(entry.utterance),
            conversationConfidence = entry.utterance.conversationConfidence,
            averageConfidence = entry.utterance.overallConfidence,
            isPinnedToForeground = entry.isForeground,
            isMuted = false,
            lastActiveMs = entry.utterance.timestampMs
        )
        _selectedUtteranceForSheet.value = syntheticThread to entry.utterance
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

    fun openHelpGuide() {
        _showHelpSheet.value = true
    }

    fun closeHelpGuide() {
        _showHelpSheet.value = false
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
