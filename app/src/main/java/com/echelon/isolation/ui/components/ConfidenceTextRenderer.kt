package com.echelon.isolation.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.echelon.isolation.model.DecodedSpan
import com.echelon.isolation.ui.theme.ConfAiHighlightBg
import com.echelon.isolation.ui.theme.ConfAiText
import com.echelon.isolation.ui.theme.ConfAiViolet
import com.echelon.isolation.ui.theme.ConfMediumText
import com.echelon.isolation.ui.theme.TextPrimary

@Composable
fun ConfidenceTextRenderer(
    spans: List<DecodedSpan>,
    fallbackText: String,
    modifier: Modifier = Modifier
) {
    val annotated = buildAnnotatedString {
        if (spans.isEmpty()) {
            append(fallbackText)
            return@buildAnnotatedString
        }

        spans.forEachIndexed { index, span ->
            if (index > 0) append(" ")
            when {
                span.isAiDecoded -> {
                    withStyle(
                        SpanStyle(
                            color = ConfAiText,
                            background = ConfAiHighlightBg,
                            fontWeight = FontWeight.Medium
                        )
                    ) {
                        append(span.text)
                    }
                    withStyle(
                        SpanStyle(
                            color = ConfAiViolet,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    ) {
                        append(" ✦AI")
                    }
                }
                span.confidence < 0.55f -> {
                    withStyle(
                        SpanStyle(
                            color = ConfAiText,
                            background = ConfAiHighlightBg
                        )
                    ) {
                        append(span.text)
                    }
                }
                span.confidence < 0.80f -> {
                    withStyle(SpanStyle(color = ConfMediumText)) {
                        append(span.text)
                    }
                }
                else -> {
                    withStyle(SpanStyle(color = TextPrimary)) {
                        append(span.text)
                    }
                }
            }
        }
    }

    Text(
        text = annotated,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier
    )
}
