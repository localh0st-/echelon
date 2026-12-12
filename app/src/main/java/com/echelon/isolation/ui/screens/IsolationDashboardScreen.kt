package com.echelon.isolation.ui.screens

import android.Manifest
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
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Settings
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import com.echelon.isolation.pipeline.CaptureMode
import com.echelon.isolation.ui.EchelonViewModel
import com.echelon.isolation.ui.components.BatchCountdownHeader
import com.echelon.isolation.ui.components.ConfidenceBreakdownSheet
import com.echelon.isolation.ui.components.ConversationLaneCard
import com.echelon.isolation.ui.components.ForegroundLiveCard
import com.echelon.isolation.ui.components.PixelHardwareStatusStrip
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextSecondary

@Composable
fun IsolationDashboardScreen(viewModel: EchelonViewModel) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val snackbarHostState = remember { SnackbarHostState() }

    val captureMode by viewModel.captureMode.collectAsStateWithLifecycle()
    val foregroundState by viewModel.foregroundState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val hardwareProfile by viewModel.hardwareProfile.collectAsStateWithLifecycle()
    val threads by viewModel.filteredThreads.collectAsStateWithLifecycle()
    val filterMode by viewModel.filterMode.collectAsStateWithLifecycle()
    val batchProgress by viewModel.batchProgress.collectAsStateWithLifecycle()
    val secondsRemaining by viewModel.secondsUntilNextBatch.collectAsStateWithLifecycle()
    val effectiveIntervalSec by viewModel.effectiveIntervalSec.collectAsStateWithLifecycle()
    val ambientSummary by viewModel.ambientSummary.collectAsStateWithLifecycle()
    val activeBatchEngineLabel by viewModel.activeBatchEngineLabel.collectAsStateWithLifecycle()
    val playingUtteranceId by viewModel.playingUtteranceId.collectAsStateWithLifecycle()
    val selectedBreakdown by viewModel.selectedUtteranceForSheet.collectAsStateWithLifecycle()
    val showSettings by viewModel.showSettingsSheet.collectAsStateWithLifecycle()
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
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (isMicActive) "Stop Live Mic" else "Start Live Mic",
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
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isSimActive) "Stop Sim" else "Simulate Crowd")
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
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "top_bar") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Echelon",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        val modeLabel = when {
                            captureMode == CaptureMode.CROWD_SIMULATOR -> "Crowd Simulator Active"
                            settings.geminiApiKey.isNotBlank() -> "Hybrid Gemini AI + DSP"
                            hardwareProfile.isGeminiNanoAvailable -> "On-Device Gemini Nano + DSP"
                            else -> "On-Device DSP Separation"
                        }
                        val modeColor = when {
                            captureMode == CaptureMode.CROWD_SIMULATOR -> ConfAiViolet
                            settings.geminiApiKey.isNotBlank() -> ConfHighEmerald
                            else -> AccentTeal
                        }
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = modeColor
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

            if (threads.isEmpty()) {
                item(key = "empty_threads") {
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
                                text = if (captureMode == CaptureMode.STOPPED) {
                                    "Quiet Dashboard Ready"
                                } else {
                                    "Separating Background Voices…"
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = if (captureMode == CaptureMode.STOPPED) {
                                    "Press Start Live Mic in a noisy room or tap Simulate Crowd to test overlapping multi-speaker isolation with confidence scores and ✦AI contextual reconstruction."
                                } else {
                                    "First background conversation lane will appear when the ${effectiveIntervalSec}s interval completes."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextSecondary
                            )
                        }
                    }
                }
            } else {
                items(
                    items = threads,
                    key = { it.speakerId }
                ) { thread ->
                    ConversationLaneCard(
                        thread = thread,
                        playingUtteranceId = playingUtteranceId,
                        calmMode = settings.calmMode,
                        onPromoteToForeground = { viewModel.promoteThreadToForeground(thread.speakerId) },
                        onToggleMute = { viewModel.toggleThreadMute(thread.speakerId) },
                        onPlayUtterance = { utt -> viewModel.playStem(utt) },
                        onOpenUtteranceBreakdown = { utt -> viewModel.openConfidenceBreakdown(thread, utt) }
                    )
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

    if (showSettings) {
        SettingsBottomSheet(
            settings = settings,
            hardwareProfile = hardwareProfile,
            keyVerification = keyVerification,
            isVerifyingKey = isVerifyingKey,
            onUpdateSettings = { viewModel.updateSettings(it) },
            onVerifyKey = { viewModel.verifyGeminiKey(it) },
            onDismiss = { viewModel.closeSettings() }
        )
    }
}
