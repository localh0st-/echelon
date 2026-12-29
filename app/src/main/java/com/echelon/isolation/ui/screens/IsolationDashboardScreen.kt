package com.echelon.isolation.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.echelon.isolation.model.DashboardTab
import com.echelon.isolation.pipeline.CaptureMode
import com.echelon.isolation.ui.EchelonViewModel
import com.echelon.isolation.ui.components.ApiControlAndUsageBar
import com.echelon.isolation.ui.components.BatchCountdownHeader
import com.echelon.isolation.ui.components.ConfidenceBreakdownSheet
import com.echelon.isolation.ui.components.ConversationLaneCard
import com.echelon.isolation.ui.components.ForegroundLiveCard
import com.echelon.isolation.ui.components.PixelHardwareStatusStrip
import com.echelon.isolation.ui.components.SongAndInverseWaveCard
import com.echelon.isolation.ui.components.TranscriptFeedCard
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary
import kotlinx.coroutines.launch

@Composable
fun IsolationDashboardScreen(viewModel: EchelonViewModel) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val uiScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val captureMode by viewModel.captureMode.collectAsStateWithLifecycle()
    val foregroundState by viewModel.foregroundState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val hardwareProfile by viewModel.hardwareProfile.collectAsStateWithLifecycle()
    val threads by viewModel.filteredThreads.collectAsStateWithLifecycle()
    val transcriptEntries by viewModel.filteredTranscriptHistory.collectAsStateWithLifecycle()
    val filterMode by viewModel.filterMode.collectAsStateWithLifecycle()
    val batchProgress by viewModel.batchProgress.collectAsStateWithLifecycle()
    val secondsRemaining by viewModel.secondsUntilNextBatch.collectAsStateWithLifecycle()
    val effectiveIntervalSec by viewModel.effectiveIntervalSec.collectAsStateWithLifecycle()
    val ambientSummary by viewModel.ambientSummary.collectAsStateWithLifecycle()
    val activeBatchEngineLabel by viewModel.activeBatchEngineLabel.collectAsStateWithLifecycle()
    val inverseState by viewModel.inverseCancellationState.collectAsStateWithLifecycle()
    val playingUtteranceId by viewModel.playingUtteranceId.collectAsStateWithLifecycle()
    val externalSpeakerState by viewModel.externalSpeakerState.collectAsStateWithLifecycle()
    val apiUsage by viewModel.apiUsage.collectAsStateWithLifecycle()
    val selectedBreakdown by viewModel.selectedUtteranceForSheet.collectAsStateWithLifecycle()
    val showSettings by viewModel.showSettingsSheet.collectAsStateWithLifecycle()
    val showHelpGuide by viewModel.showHelpSheet.collectAsStateWithLifecycle()
    val keyVerification by viewModel.keyVerificationState.collectAsStateWithLifecycle()
    val isVerifyingKey by viewModel.isVerifyingKey.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBannerMessage.collectAsStateWithLifecycle()

    LaunchedEffect(statusBanner) {
        val msg = statusBanner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatusBanner()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            viewModel.startLiveMic()
        }
    }

    val wavPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            viewModel.importAudioFile(uri)
        }
    }

    fun requestMicAndStart() {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            viewModel.startLiveMic()
        } else {
            val perms = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
            permissionLauncher.launch(perms)
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, HairlineBorder)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val isMicActive = captureMode == CaptureMode.LIVE_MICROPHONE
                    Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (isMicActive) {
                                viewModel.stopCapture()
                            } else {
                                requestMicAndStart()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isMicActive) androidx.compose.ui.graphics.Color(0xFFEF4444) else AccentTeal,
                            contentColor = if (isMicActive) androidx.compose.ui.graphics.Color.White else OledTrueBlack
                        )
                    ) {
                        Icon(
                            imageVector = if (isMicActive) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isMicActive) "Stop Mic" else "Start Live Mic",
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    val isSimActive = captureMode == CaptureMode.CROWD_SIMULATOR
                    OutlinedButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (isSimActive) {
                                viewModel.stopCapture()
                            } else {
                                viewModel.startCrowdSimulator()
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (isSimActive) Icons.Rounded.Stop else Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = if (isSimActive) ConfAiViolet else AccentTeal
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(if (isSimActive) "Stop Sim" else "Sim Crowd")
                    }

                    IconButton(
                        onClick = { wavPickerLauncher.launch("audio/*") }
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AudioFile,
                            contentDescription = "Import WAV audio file to transcribe",
                            tint = AccentTeal
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "top_bar") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Echelon",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        val modeLabel = when {
                            captureMode == CaptureMode.CROWD_SIMULATOR -> "Crowd Simulator • Overlap Detection"
                            captureMode == CaptureMode.IMPORTING_FILE -> "Analyzing Overlaps & Transcribing WAV…"
                            settings.isCloudApiActive -> "Hybrid Gemini AI + Clean Overlap ASR"
                            hardwareProfile.isGeminiNanoAvailable -> "On-Device Gemini Nano v4 + Clean Overlap ASR"
                            else -> "On-Device Pure Overlap & Multi-Voice ASR"
                        }
                        val modeColor = when {
                            captureMode == CaptureMode.CROWD_SIMULATOR -> ConfAiViolet
                            settings.isCloudApiActive -> ConfHighEmerald
                            else -> AccentTeal
                        }
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = modeColor
                        )
                    }

                    if (transcriptEntries.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                val exported = viewModel.buildPlainTextTranscript()
                                if (exported.isNotBlank()) {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Echelon Transcript", exported))
                                    uiScope.launch {
                                        snackbarHostState.showSnackbar("Copied ${transcriptEntries.size} transcriptions to clipboard")
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy all transcriptions"
                            )
                        }
                    }

                    IconButton(
                        onClick = { viewModel.toggleExternalSpeakerTest() }
                    ) {
                        Icon(
                            imageVector = if (externalSpeakerState.isPlaying) Icons.Rounded.Stop else Icons.Rounded.Speaker,
                            contentDescription = "Stream spoken crowd test WAV to external speaker",
                            tint = if (externalSpeakerState.isPlaying) ConfHighEmerald else AccentTeal
                        )
                    }

                    IconButton(onClick = { viewModel.openHelpGuide() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                            contentDescription = "Open icons and options guide",
                            tint = AccentTeal
                        )
                    }

                    IconButton(onClick = { viewModel.openSettings() }) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Open settings"
                        )
                    }
                }
            }

            item(key = "pixel_hw_strip") {
                PixelHardwareStatusStrip(
                    profile = hardwareProfile,
                    micDirectionPreset = settings.micDirectionPreset,
                    preferUnprocessed = settings.preferUnprocessedAudio,
                    onCycleMicDirection = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.cycleMicDirectionPreset()
                    }
                )
            }

            item(key = "api_control_usage_bar") {
                ApiControlAndUsageBar(
                    settings = settings,
                    usage = apiUsage,
                    onToggleCloudApi = { enable ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.toggleCloudAiEnabled(enable)
                    },
                    onOpenSettings = { viewModel.openSettings() },
                    onClearQuotaLock = { viewModel.clearApiQuotaLocks() }
                )
            }

            item(key = "view_tabs") {
                TabRow(
                    selectedTabIndex = selectedTab.ordinal,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = AccentTeal,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, HairlineBorder, RoundedCornerShape(14.dp))
                ) {
                    DashboardTab.entries.forEach { tab ->
                        val title = when (tab) {
                            DashboardTab.TRANSCRIPTS -> {
                                if (transcriptEntries.isNotEmpty()) {
                                    "All Transcriptions (${transcriptEntries.size})"
                                } else {
                                    "All Transcriptions"
                                }
                            }
                            DashboardTab.LANES -> {
                                if (threads.isNotEmpty()) {
                                    "Speaker Lanes (${threads.size})"
                                } else {
                                    "Speaker Lanes"
                                }
                            }
                        }
                        Tab(
                            selected = selectedTab == tab,
                            onClick = { viewModel.selectTab(tab) },
                            text = {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selectedTab == tab) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        )
                    }
                }
            }

            item(key = "foreground_card") {
                ForegroundLiveCard(
                    state = foregroundState,
                    captureMode = captureMode,
                    isHeadphoneSoloActive = settings.liveHeadphoneSolo,
                    isHeadphoneConnected = hardwareProfile.isHeadphoneConnected,
                    onToggleVoiceLock = { viewModel.toggleVoiceLock() },
                    onToggleHeadphoneSolo = { viewModel.toggleLiveHeadphoneSolo() }
                )
            }

            if (settings.enableSongLookupAndCancel || settings.enableAncFallback || settings.enableVoicePeel) {
                item(key = "song_inverse_card") {
                    SongAndInverseWaveCard(
                        state = inverseState,
                        settings = settings,
                        captureMode = captureMode,
                        onIdentifyAndReClean = { viewModel.triggerPostHocSongLookupAndReClean() },
                        onToggleAncFallback = { viewModel.toggleAncFallback() },
                        onToggleVoicePeel = { viewModel.toggleVoicePeel() },
                        onToggleSimulatedUnmatched = { viewModel.toggleSimulatedUnmatchedSong() }
                    )
                }
            }

            item(key = "batch_header") {
                BatchCountdownHeader(
                    captureMode = captureMode,
                    batchProgress = batchProgress,
                    secondsRemaining = secondsRemaining,
                    effectiveIntervalSec = effectiveIntervalSec,
                    ambientSummary = ambientSummary,
                    activeBatchEngineLabel = activeBatchEngineLabel,
                    filterMode = filterMode,
                    onSelectFilter = { viewModel.setFilterMode(it) },
                    onClearThreads = { viewModel.clearConversations() }
                )
            }

            if (selectedTab == DashboardTab.TRANSCRIPTS) {
                if (transcriptEntries.isEmpty()) {
                    item(key = "empty_transcripts") {
                        EmptyTranscriptionCard(captureMode = captureMode, effectiveIntervalSec = effectiveIntervalSec)
                    }
                } else {
                    items(
                        items = transcriptEntries,
                        key = { it.utterance.id }
                    ) { entry ->
                        TranscriptFeedCard(
                            entry = entry,
                            targetLanguageCode = settings.targetLanguageCode,
                            showOriginalWithTranslation = settings.showOriginalWithTranslation,
                            isPlaying = playingUtteranceId == entry.utterance.id,
                            onPlayClip = { viewModel.playStem(entry.utterance) },
                            onOpenBreakdown = { viewModel.openConfidenceBreakdownFromEntry(entry) }
                        )
                    }
                }
            } else {
                if (threads.isEmpty()) {
                    item(key = "empty_threads") {
                        EmptyTranscriptionCard(captureMode = captureMode, effectiveIntervalSec = effectiveIntervalSec)
                    }
                } else {
                    items(
                        items = threads,
                        key = { it.speakerId }
                    ) { thread ->
                        ConversationLaneCard(
                            thread = thread,
                            targetLanguageCode = settings.targetLanguageCode,
                            showOriginalWithTranslation = settings.showOriginalWithTranslation,
                            playingUtteranceId = playingUtteranceId,
                            calmMode = settings.calmMode,
                            onPromoteToForeground = { viewModel.promoteThreadToForeground(thread.speakerId) },
                            onToggleMute = { viewModel.toggleThreadMute(thread.speakerId) },
                            onPlayUtterance = { utt -> viewModel.playStem(utt) },
                            onOpenUtteranceBreakdown = { utt -> viewModel.openConfidenceBreakdown(thread, utt) }
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }

    selectedBreakdown?.let { (thread, utterance) ->
        ConfidenceBreakdownSheet(
            thread = thread,
            utterance = utterance,
            isPlaying = playingUtteranceId == utterance.id,
            onPlayToggle = { viewModel.playStem(utterance) },
            onDismiss = { viewModel.dismissConfidenceBreakdown() }
        )
    }

    if (showHelpGuide) {
        HelpAndGuideSheet(
            onOpenSettings = { viewModel.openSettings() },
            onDismiss = { viewModel.closeHelpGuide() }
        )
    }

    if (showSettings) {
        SettingsBottomSheet(
            settings = settings,
            hardwareProfile = hardwareProfile,
            apiUsage = apiUsage,
            keyVerification = keyVerification,
            isVerifyingKey = isVerifyingKey,
            onUpdateSettings = { viewModel.updateSettings(it) },
            onToggleCloudApi = { viewModel.toggleCloudAiEnabled(it) },
            onClearQuotaLocks = { viewModel.clearApiQuotaLocks() },
            onResetUsageCounters = { viewModel.resetApiUsageCounters() },
            onOpenHelpGuide = {
                viewModel.closeSettings()
                viewModel.openHelpGuide()
            },
            onVerifyKey = { viewModel.verifyGeminiKey(it) },
            onDismiss = { viewModel.closeSettings() }
        )
    }
}

@Composable
private fun EmptyTranscriptionCard(
    captureMode: CaptureMode,
    effectiveIntervalSec: Int
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CardSurfaceElevated)
            .border(1.dp, HairlineBorder, RoundedCornerShape(16.dp))
            .padding(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = when (captureMode) {
                    CaptureMode.STOPPED -> "Ready for Multi-Voice Overlap Detection"
                    CaptureMode.IMPORTING_FILE -> "Detecting Overlaps & Transcribing WAV…"
                    else -> "Listening for Overlapping Voices…"
                },
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = when (captureMode) {
                    CaptureMode.STOPPED ->
                        "Tap Start Live Mic for clean, unmodified speech-to-text with real-time overlap detection, tap Sim Crowd for a multi-speaker demo, or tap the audio file icon to analyze a .WAV recording."
                    CaptureMode.IMPORTING_FILE ->
                        "Clustering overlapping voices and transcribing each speaker stem…"
                    else ->
                        "Live speech posts immediately to the top monitor and its Speaker Lane; overlapping voices are recovered every ${effectiveIntervalSec}s."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )
        }
    }
}
