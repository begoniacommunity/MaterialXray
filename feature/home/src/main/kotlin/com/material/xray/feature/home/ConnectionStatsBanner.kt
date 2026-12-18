package com.material.xray.feature.home

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.material.xray.core.common.format.scaleBytes
import com.material.xray.core.model.SessionTrafficMetrics
import com.material.xray.core.ui.R
import com.material.xray.core.ui.format.rateUnit
import com.material.xray.core.ui.format.sizeUnit
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow

/**
 * Live summary of the running tunnel: which server it ended up on, how far away it is, and what it
 * has moved. Every value can be absent while the first samples are still coming in, so each cell
 * keeps its slot and shows a dash rather than collapsing the layout.
 *
 * The live values arrive as flows and are collected here rather than hoisted into the screen's
 * state, so a reading every second invalidates this banner instead of the whole home screen.
 * Collecting them here is also what asks the service to poll at all, so nothing is measured while
 * the banner is off screen.
 */
@Composable
internal fun ConnectionStatsBanner(
    activeBalancer: ActiveBalancerState?,
    pingMs: StateFlow<Int?>,
    sessionTraffic: StateFlow<SessionTrafficMetrics?>,
    modifier: Modifier = Modifier,
) {
    val locale = LocalLocale.current.platformLocale
    val ping = if (activeBalancer == null) {
        val measuredPing by pingMs.collectAsStateWithLifecycle()
        measuredPing?.toLong()
    } else {
        // Use the same observation as the displayed pool, without starting a second poller.
        activeBalancer.latencyMs
    }
    val traffic by sessionTraffic.collectAsStateWithLifecycle()

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().animateContentSize().padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            activeBalancer?.let { BalancerHeader(state = it) }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val cellWidth = minOf(
                        StatCellWidth,
                        ((maxWidth - StatCellMinSpacing * 2) / 3).coerceAtLeast(0.dp),
                    )
                    val horizontalArrangement = if (maxWidth >= StatCellWidth * 3 + StatCellMinSpacing * 2) {
                        Arrangement.SpaceEvenly
                    } else {
                        Arrangement.spacedBy(StatCellMinSpacing, Alignment.CenterHorizontally)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = horizontalArrangement,
                    ) {
                        StatCell(
                            icon = painterResource(R.drawable.bolt_24px),
                            label = stringResource(
                                if ((activeBalancer?.servers?.size ?: 0) > 1) R.string.home_stats_average_ping else R.string.home_stats_ping,
                            ),
                            value = ping?.let { stringResource(R.string.home_stats_ping_value, it) },
                            modifier = Modifier.width(cellWidth),
                        )
                        StatCell(
                            icon = painterResource(R.drawable.ic_download_triangle),
                            label = stringResource(R.string.home_stats_download),
                            value = traffic?.let { formatRate(it.downlinkBps, locale) },
                            modifier = Modifier.width(cellWidth),
                        )
                        StatCell(
                            icon = painterResource(R.drawable.ic_upload_triangle),
                            label = stringResource(R.string.home_stats_upload),
                            value = traffic?.let { formatRate(it.uplinkBps, locale) },
                            modifier = Modifier.width(cellWidth),
                        )
                    }
                }

                SessionTotalsRow(traffic = traffic, locale = locale)
            }
        }
    }
}

@Composable
private fun StatCell(
    icon: Painter,
    label: String,
    value: String?,
    modifier: Modifier = Modifier,
) {
    val reading = value ?: stringResource(R.string.home_stats_unavailable)

    Column(
        // The icon is decorative and the label and value are one fact, so they are announced as a
        // single "Ping, 42 ms" node instead of three fragments.
        modifier = modifier.semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The 24x24 icon viewports carry wide horizontal side-bearings; clip the layout slot
            // to the glyph width so the visible header centers directly over the value below.
            Box(
                modifier = Modifier.size(width = StatIconSlotWidth, height = StatIconSize),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = icon,
                    contentDescription = null,
                    modifier = Modifier.requiredSize(StatIconSize),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = reading,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SessionTotalsRow(traffic: SessionTrafficMetrics?, locale: Locale) {
    val unavailable = stringResource(R.string.home_stats_unavailable)
    val downloaded = traffic?.let { formatSize(it.downlinkBytes, locale) } ?: unavailable
    val uploaded = traffic?.let { formatSize(it.uplinkBytes, locale) } ?: unavailable
    val totals = stringResource(R.string.home_stats_session_value, downloaded, uploaded)
    val arrowColor = MaterialTheme.colorScheme.onSurfaceVariant
    val styledTotals = buildAnnotatedString {
        append(totals)
        totals.forEachIndexed { index, character ->
            if (character == '↓' || character == '↑') {
                addStyle(SpanStyle(color = arrowColor, fontWeight = FontWeight.Bold), index, index + 1)
            }
        }
    }

    // The arrows carry the only clue to which figure is which, and a screen reader cannot read
    // them, so the whole row is replaced by one spelled-out description.
    val description = stringResource(R.string.home_stats_session_description, downloaded, uploaded)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.home_stats_session),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = styledTotals,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun formatRate(bytesPerSecond: Long, locale: Locale): String {
    val scaled = scaleBytes(bytesPerSecond, locale)
    return stringResource(R.string.value_with_unit, scaled.value, stringResource(scaled.magnitude.rateUnit()))
}

@Composable
private fun formatSize(bytes: Long, locale: Locale): String {
    val scaled = scaleBytes(bytes, locale)
    return stringResource(R.string.value_with_unit, scaled.value, stringResource(scaled.magnitude.sizeUnit()))
}

private val StatCellWidth = 96.dp
private val StatCellMinSpacing = 8.dp
private val StatIconSize = 14.dp
private val StatIconSlotWidth = 8.dp
