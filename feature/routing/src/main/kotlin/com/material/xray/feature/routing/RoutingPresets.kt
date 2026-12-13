package com.material.xray.feature.routing

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.RoutingRulePreset
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.AppAlertDialog

@StringRes
internal fun RoutingRulePreset.titleResource(): Int = when (this) {
    RoutingRulePreset.Russia -> R.string.routing_preset_russia_title
    RoutingRulePreset.China -> R.string.routing_preset_china_title
    RoutingRulePreset.Iran -> R.string.routing_preset_iran_title
}

internal fun RoutingRulePreset.flagEmoji(): String = when (this) {
    RoutingRulePreset.Russia -> "\uD83C\uDDF7\uD83C\uDDFA"
    RoutingRulePreset.China -> "\uD83C\uDDE8\uD83C\uDDF3"
    RoutingRulePreset.Iran -> "\uD83C\uDDEE\uD83C\uDDF7"
}

internal fun LazyListScope.emptyRoutingRulesContent(
    onApplyPreset: (RoutingRulePreset) -> Unit,
    onAddRule: () -> Unit,
) {
    item(key = "emptyRoutingHeader") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.rule_24px),
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Text(
                text = stringResource(R.string.routing_empty_title),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.routing_empty_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
    item(key = "emptyRoutingPresetsHeader") {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
                .heightIn(min = 40.dp),
        ) {
            Text(
                text = stringResource(R.string.routing_presets_section_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
    val presets = RoutingRulePreset.entries
    itemsIndexed(
        items = presets,
        key = { _, preset -> "emptyPreset:${preset.id}" },
        contentType = { _, _ -> "routingPreset" },
    ) { index, preset ->
        RoutingPresetCard(
            preset = preset,
            shape = routingRuleShape(index, presets.lastIndex),
            alreadyAdded = false,
            onClick = { onApplyPreset(preset) },
        )
    }
    item(key = "emptyRoutingAddCustom") {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            OutlinedButton(
                onClick = onAddRule,
                shape = CircleShape,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_add_24),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.routing_add_custom_rule))
            }
        }
    }
}

@Composable
internal fun RoutingPresetsDialog(
    visible: Boolean,
    existingRules: List<RoutingRule>,
    onDismiss: () -> Unit,
    onApplyPreset: (RoutingRulePreset) -> Unit,
) {
    if (!visible) return
    val presets = RoutingRulePreset.entries
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.routing_apply_preset_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.routing_apply_preset_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    presets.forEachIndexed { index, preset ->
                        val alreadyAdded = RoutingRuleCatalog.missingRulesFor(preset, existingRules).isEmpty()
                        RoutingPresetCard(
                            preset = preset,
                            shape = routingRuleShape(index, presets.lastIndex),
                            alreadyAdded = alreadyAdded,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            onClick = {
                                onApplyPreset(preset)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.routing_cancel))
            }
        },
    )
}

@Composable
private fun RoutingPresetCard(
    preset: RoutingRulePreset,
    shape: RoundedCornerShape,
    alreadyAdded: Boolean,
    onClick: () -> Unit,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
) {
    Surface(
        color = containerColor,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (alreadyAdded) 0.6f else 1f)
            .clip(shape)
            .clickable(enabled = !alreadyAdded, role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = preset.flagEmoji(),
                    fontSize = 20.sp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(preset.titleResource()),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Normal,
                )
                if (alreadyAdded) {
                    Text(
                        text = stringResource(R.string.routing_preset_already_added),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Icon(
                painter = painterResource(if (alreadyAdded) R.drawable.check_24px else R.drawable.ic_add_24),
                contentDescription = null,
                tint = if (alreadyAdded) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}
