package com.mirage.vpn.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.core.PingScanMode
import com.mirage.vpn.core.PingScope

// Read the frequently changing snapshot here, outside HomeScreen's recomposition scope.
@Composable
internal fun PinnedPingStatus(viewModel: MainViewModel) {
    val progress = viewModel.pingProgress
    if (progress.isVisible) {
        PingProgressCard(
            progress = progress,
            onCancel = viewModel::cancelUrlTest,
            onRetryInconclusive = { viewModel.startPartialUrlTest(PingScope.InconclusiveOnly, PingScanMode.DEEP) },
            onDismiss = viewModel::dismissPingSummary,
        )
    } else if (viewModel.isPinging) {
        TextButton(onClick = viewModel::cancelUrlTest) { Text("Остановить проверку") }
    }
}

/**
 * Компактный блок прогресса URL-теста в космическом стиле NullSpace.
 * Размещается вне LazyColumn, чтобы оставаться видимым при прокрутке
 * и не вызывать лишних рекомпозиций строк серверов.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PingProgressCard(
    progress: PingProgressSnapshot,
    onCancel: () -> Unit,
    onRetryInconclusive: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = progress.isVisible,
        enter = fadeIn(tween(motionDuration(150))) + expandVertically(tween(motionDuration(180))),
        exit = fadeOut(tween(motionDuration(120))) + shrinkVertically(tween(motionDuration(150))),
        modifier = modifier.layout { measurable, constraints ->
            // Reserve room for the list after Scaffold and IME insets have been applied.
            val limit = if (constraints.hasBoundedHeight) {
                (constraints.maxHeight * 0.45f).toInt().coerceAtLeast(constraints.minHeight)
            } else constraints.maxHeight
            val card = measurable.measure(constraints.copy(maxHeight = limit))
            layout(card.width, card.height) { card.placeRelative(0, 0) }
        }.verticalScroll(rememberScrollState()),
    ) {
        val animatedProgress by animateFloatAsState(
            targetValue = progress.progressFraction,
            animationSpec = tween(motionDuration(220)),
            label = "pingProgress",
        )
        val accent = when (progress.phase) {
            PingUiPhase.COMPLETED -> ProfileStyle.mint
            PingUiPhase.ERROR -> NullSpacePalette.Error
            PingUiPhase.WAITING_NETWORK, PingUiPhase.CANCELLED -> NullSpacePalette.Connecting
            else -> ProfileStyle.accent
        }
        val shape = RoundedCornerShape(ProfileStyle.radius)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(shape)
                .background(ProfileStyle.surface)
                .border(1.dp, accent.copy(alpha = 0.28f), shape)
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .semantics {
                    contentDescription = "${progress.phase.title}, ${progress.percent}%"
                },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${progress.phase.title} · ${progress.scopeLabel}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${progress.percent}%",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = accent,
                    maxLines = 1,
                )
                if (progress.isActive) {
                    IconButton(onClick = onCancel) {
                        Icon(painterResource(R.drawable.ic_close), "Остановить проверку", tint = NullSpacePalette.Error)
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = accent,
                trackColor = accent.copy(alpha = 0.16f),
            )

            Spacer(Modifier.height(6.dp))
            if (progress.isActive) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Проверено ${progress.completedCount} из ${progress.totalCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    progress.etaLabel()?.let { eta ->
                        Text(
                            text = eta,
                            style = MaterialTheme.typography.bodySmall,
                            color = ProfileStyle.dim,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Доступно ${progress.reachableCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ProfileStyle.mint,
                    )
                    Text(
                        text = "Не ответили ${progress.unreachableCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (progress.unreachableCount > 0) NullSpacePalette.Error else ProfileStyle.dim,
                    )
                    if (progress.inconclusiveCount > 0) {
                        Text(
                            text = "Неопределённо ${progress.inconclusiveCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = NullSpacePalette.Connecting,
                        )
                    }
                }
            } else {
                Text(
                    text = progress.summaryText(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    if (progress.inconclusiveCount > 0 && progress.phase != PingUiPhase.ERROR) {
                        TextButton(onClick = onRetryInconclusive) {
                            Text("Допроверить")
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Скрыть")
                    }
                }
            }
        }
    }
}
