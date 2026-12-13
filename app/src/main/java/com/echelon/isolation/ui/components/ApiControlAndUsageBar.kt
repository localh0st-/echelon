package com.echelon.isolation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.echelon.isolation.ai.ApiUsageTracker
import com.echelon.isolation.model.ApiUsageSnapshot
import com.echelon.isolation.model.AppSettings
import com.echelon.isolation.model.QuotaState
import com.echelon.isolation.ui.theme.AccentTeal
import com.echelon.isolation.ui.theme.CardSurfaceElevated
import com.echelon.isolation.ui.theme.ConfHighEmerald
import com.echelon.isolation.ui.theme.ConfLowRose
import com.echelon.isolation.ui.theme.ConfMediumAmber
import com.echelon.isolation.ui.theme.HairlineBorder
import com.echelon.isolation.ui.theme.OledTrueBlack
import com.echelon.isolation.ui.theme.TextMuted
import com.echelon.isolation.ui.theme.TextSecondary

/**
 * Compact 1-tap Cloud API enable/disable toggle + live usage & quota meter bar
 * displayed directly on the main dashboard.
 */
@Composable
fun ApiControlAndUsageBar(
    settings: AppSettings,
    usage: ApiUsageSnapshot,
    onToggleCloudApi: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onClearQuotaLock: () -> Unit
) {
    val hasKey = settings.geminiApiKey.isNotBlank()
    val isEnabled = settings.cloudAiEnabled && hasKey
    val (quotaState, quotaDetail) = usage.evaluateQuota(settings)

    val isQuotaBlocked = isEnabled && (
        quotaState == QuotaState.BILLING_EXHAUSTED ||
            quotaState == QuotaState.DAILY_CAP_REACHED ||
            quotaState == QuotaState.BUDGET_CAP_REACHED ||
            quotaState == QuotaState.COOLDOWN_429 ||
            quotaState == QuotaState.THROTTLED_RPM
        )

    val statusColor = when {
        !isEnabled -> TextMuted
        quotaState == QuotaState.BILLING_EXHAUSTED ||
            quotaState == QuotaState.DAILY_CAP_REACHED ||
            quotaState == QuotaState.BUDGET_CAP_REACHED -> ConfLowRose
        quotaState == QuotaState.COOLDOWN_429 ||
            quotaState == QuotaState.THROTTLED_RPM ||
            quotaState == QuotaState.APPROACHING -> ConfMediumAmber
        else -> ConfHighEmerald
    }

    val statusIcon = when {
        !isEnabled -> Icons.Rounded.CloudOff
        isQuotaBlocked -> Icons.Rounded.WarningAmber
        else -> Icons.Rounded.Cloud
    }

    val activeModelLabel = when {
        usage.lastModelUsed.isNotBlank() && usage.lastModelUsed != "models.list" -> usage.lastModelUsed
        settings.geminiModel == "auto" -> "Auto"
        else -> settings.geminiModel
    }

    val titleText = when {
        !hasKey -> "Cloud API: Off (No Key • On-Device)"
        !settings.cloudAiEnabled -> "Cloud API: Off (On-Device Only)"
        isQuotaBlocked -> "Cloud API: ${quotaState.label}"
        else -> "Cloud API: ON • $activeModelLabel"
    }

    val dailyCapSuffix = if (settings.apiDailyRequestLimit > 0) "/${settings.apiDailyRequestLimit}" else ""
    val rpmSuffix = if (settings.apiMaxRpm > 0) "/${settings.apiMaxRpm}" else ""
    val costPart = if (usage.todayEstimatedCostUsd > 0.0 || settings.apiDailyBudgetUsd > 0f) {
        val capStr = if (settings.apiDailyBudgetUsd > 0f) {
            "/${ApiUsageTracker.formatUsd(settings.apiDailyBudgetUsd.toDouble())}"
        } else ""
        " • ~${ApiUsageTracker.formatUsd(usage.todayEstimatedCostUsd)}$capStr"
    } else ""

    val usageLine = if (usage.sessionRequests == 0 && usage.todayRequests == 0) {
        if (!hasKey) {
            "Tap to add a Gemini API key or stay 100% on-device"
        } else if (!settings.cloudAiEnabled) {
            "Disabled by default — flip switch ON to use Gemini API"
        } else {
            "0 calls yet • Cap ${settings.apiDailyRequestLimit}/day, ${settings.apiMaxRpm} RPM"
        }
    } else {
        "Session: ${usage.sessionRequests} (${usage.requestsLastMinute}$rpmSuffix RPM) • " +
            "${ApiUsageTracker.formatCompactTokens(usage.sessionTotalTokens)} tok • " +
            "Today: ${usage.todayRequests}$dailyCapSuffix$costPart"
    }

    val rpdRatio = if (settings.apiDailyRequestLimit > 0) {
        val raw = usage.todayRequests.toFloat() / settings.apiDailyRequestLimit.toFloat()
        if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
    } else 0f
    val budgetRatio = if (settings.apiDailyBudgetUsd > 0f && settings.apiDailyBudgetUsd.isFinite()) {
        val raw = (usage.todayEstimatedCostUsd / settings.apiDailyBudgetUsd.toDouble()).toFloat()
        if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
    } else 0f
    val maxQuotaRatio = maxOf(rpdRatio, budgetRatio).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CardSurfaceElevated)
            .border(
                width = 1.dp,
                color = if (isQuotaBlocked) statusColor.copy(alpha = 0.65f) else HairlineBorder,
                shape = RoundedCornerShape(14.dp)
            )
            .clickable { onOpenSettings() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(statusColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isEnabled) statusColor else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = usageLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Switch(
                checked = settings.cloudAiEnabled && hasKey,
                onCheckedChange = { wantEnable -> onToggleCloudApi(wantEnable) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = OledTrueBlack,
                    checkedTrackColor = if (isQuotaBlocked) statusColor else ConfHighEmerald,
                    uncheckedThumbColor = TextSecondary,
                    uncheckedTrackColor = Color(0xFF1E242D)
                )
            )
        }

        if (isQuotaBlocked) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = quotaDetail,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                    modifier = Modifier.weight(1f)
                )
                if (usage.isBillingQuotaExhausted || usage.isServerDailyQuotaExhausted || usage.cooldownRemainingSec > 0) {
                    TextButton(onClick = onClearQuotaLock) {
                        Text(
                            text = "Clear Lock",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentTeal
                        )
                    }
                }
            }
        }

        if (hasKey && (maxQuotaRatio > 0.01f || isQuotaBlocked)) {
            LinearProgressIndicator(
                progress = { if (usage.isBillingQuotaExhausted) 1f else maxQuotaRatio },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = statusColor,
                trackColor = Color(0xFF1A2029)
            )
        }
    }
}
