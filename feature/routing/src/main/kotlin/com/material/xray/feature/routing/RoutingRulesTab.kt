package com.material.xray.feature.routing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.material.xray.core.data.parser.ProfileRouting
import com.material.xray.core.data.parser.ProfileRoutingRule
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleScope
import com.material.xray.core.model.reorderedBy
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.rememberLazyListSelectionGesture
import com.material.xray.core.ui.theme.selectedCardContainer
import com.material.xray.core.xray.ProviderGeoDataNotice

internal fun routingSelectionKey(scope: RoutingRuleScope, id: String): String = "${scope.value}:$id"
internal fun ProfileRoutingRule.selectionKey(): String = routingSelectionKey(RoutingRuleScope.Profile, "$originalIndex:$originalRuleJson")
private fun RoutingRuleScope.headerKey(): String = "scope:$value"

private data class RuleRow(val scope: RoutingRuleScope, val rule: RoutingRule? = null, val profile: ProfileRoutingRule? = null) {
    val key: String get() = profile?.selectionKey() ?: routingSelectionKey(scope, requireNotNull(rule).id)
    val enabled: Boolean get() = profile?.enabled ?: requireNotNull(rule).enabled
    val orphaned: Boolean get() = profile?.orphaned == true
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongParameterList")
@Composable
internal fun RoutingRulesTab(
    searchQuery: TextFieldState,
    rulesLoaded: Boolean,
    scopeOrder: List<RoutingRuleScope>,
    customRules: List<RoutingRule>,
    subscriptionRules: List<RoutingRule>,
    profileRouting: ProfileRouting?,
    canResetSubscriptionRules: Boolean,
    providerManaged: Boolean,
    providerName: String?,
    providerGeoDataNotice: ProviderGeoDataNotice?,
    missingProfileGeoDataNotice: MissingProfileGeoDataNotice?,
    selectionMode: Boolean,
    selectedRuleIds: Set<String>,
    actions: RoutingRuleActions,
    contentBottomPadding: Dp = 16.dp,
) {
    val profileRules = profileRouting?.rules.orEmpty()
    val profileServerId = profileRouting?.serverId
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val edgeSize = with(LocalDensity.current) { 64.dp.toPx() }
    val drag = remember(listState, coroutineScope, edgeSize, profileServerId) { RoutingReorderState(listState, coroutineScope, edgeSize) }
    val haptics = LocalHapticFeedback.current
    var scopes by remember(scopeOrder) { mutableStateOf(scopeOrder) }
    var customOrder by remember { mutableStateOf(customRules.map { it.id }) }
    var subscriptionOrder by remember { mutableStateOf(subscriptionRules.map { it.id }) }
    var profileOrder by remember { mutableStateOf(profileRules.map { it.selectionKey() }) }
    LaunchedEffect(customRules) { if (drag.draggingKey == null) customOrder = customRules.map { it.id } }
    LaunchedEffect(subscriptionRules) { if (drag.draggingKey == null) subscriptionOrder = subscriptionRules.map { it.id } }
    LaunchedEffect(profileRules) { if (drag.draggingKey == null) profileOrder = profileRules.map { it.selectionKey() } }
    DisposableEffect(drag) { onDispose { drag.finish(cancelled = true) } }

    val custom = customRules.reorderedBy(customOrder, RoutingRule::id)
    val subscription = subscriptionRules.reorderedBy(subscriptionOrder, RoutingRule::id)
    val profile = profileRules.reorderedBy(profileOrder) { it.selectionKey() }
    val query = searchQuery.text.toString()
    val rows = mapOf(
        RoutingRuleScope.Custom to custom.filter { it.matchesSearch(query, routingRuleDisplayName(it)) }.map { RuleRow(RoutingRuleScope.Custom, rule = it) },
        RoutingRuleScope.Subscription to subscription.filter { it.matchesSearch(query, routingRuleDisplayName(it)) }.map { RuleRow(RoutingRuleScope.Subscription, rule = it) },
        RoutingRuleScope.Profile to profile.filter { it.matchesSearch(query) }.map { RuleRow(RoutingRuleScope.Profile, profile = it) },
    )
    val visibleScopes = scopes.filter { rows.getValue(it).isNotEmpty() }
    val selectionGesture = rememberLazyListSelectionGesture(
        listState = listState,
        keys = visibleScopes.flatMap { scope -> rows.getValue(scope).map { it.key } },
        selectedKeys = selectedRuleIds,
        onSelectionChange = actions.onSelectionChange,
        // List inset + card padding + the complete trailing control slot.
        protectedEnd = 16.dp + 16.dp + 52.dp,
        startOnItemOnly = true,
        enabled = drag.draggingKey == null,
        handleTaps = false,
    )
    drag.keys = { key ->
        if (key.startsWith("scope:")) visibleScopes.map { it.headerKey() } else rows.values.firstOrNull { group -> group.any { it.key == key } }.orEmpty().filterNot { it.orphaned }.map { it.key }
    }
    drag.onMove = { from, to ->
        if (from.startsWith("scope:")) {
            scopes = scopes.moved(scopes.first { it.headerKey() == from }, scopes.first { it.headerKey() == to })
        } else {
            when {
                from.startsWith("custom:") -> customOrder = customRules.reorderedBy(customOrder, RoutingRule::id).map { it.id }.moved(from.removePrefix("custom:"), to.removePrefix("custom:"))
                from.startsWith("subscription:") -> subscriptionOrder = subscriptionRules.reorderedBy(subscriptionOrder, RoutingRule::id).map { it.id }.moved(from.removePrefix("subscription:"), to.removePrefix("subscription:"))
                else -> profileOrder = profileRules.reorderedBy(profileOrder) { it.selectionKey() }.map { it.selectionKey() }.moved(from, to)
            }
        }
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
    }
    drag.onFinish = { key, cancelled ->
        if (cancelled) {
            scopes = scopeOrder
            customOrder = customRules.map { it.id }
            subscriptionOrder = subscriptionRules.map { it.id }
            profileOrder = profileRules.map { it.selectionKey() }
        } else {
            persistRoutingOrder(
                key,
                RuleOrderSnapshot(scopeOrder, customRules, subscriptionRules, profileRules),
                RuleOrderSnapshot(scopes, customRules.reorderedBy(customOrder, RoutingRule::id), subscriptionRules.reorderedBy(subscriptionOrder, RoutingRule::id), profileRules.reorderedBy(profileOrder) { it.selectionKey() }),
                actions,
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().then(selectionGesture.modifier),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = contentBottomPadding),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                routingTopBanners(
                    providerManaged = providerManaged,
                    hasCustomRules = customRules.isNotEmpty(),
                    providerName = providerName,
                    providerGeoDataNotice = providerGeoDataNotice,
                    missingProfileGeoDataNotice = missingProfileGeoDataNotice,
                    onProviderGeoDataNoticeClick = actions.onProviderGeoDataNoticeClick,
                )
                visibleScopes.forEach { scope ->
                    val headerKey = scope.headerKey()
                    item(key = headerKey, contentType = "routingScopeHeader") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().animateItem(placementSpec = if (drag.draggingKey == headerKey) null else androidx.compose.animation.core.spring())
                                .zIndex(if (drag.draggingKey == headerKey) 1f else 0f)
                                .onPlaced { drag.placed(headerKey, it.positionInParent().y, it.size.height) }
                                .graphicsLayer { translationY = drag.offset(headerKey) }
                                .combinedClickable(onClick = {}, onLongClick = { actions.onScopeLongClick(scope) })
                                .padding(horizontal = 4.dp).heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(scope.titleResource()), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                            if (selectionMode) RoutingDragHandle(headerKey, stringResource(R.string.routing_reorder_category), stringResource(R.string.routing_move_up), stringResource(R.string.routing_move_down), drag)
                            RoutingScopeResetButton(scope, profileServerId, canResetSubscriptionRules, selectionMode, actions.onScopeReset)
                        }
                    }
                    val group = rows.getValue(scope)
                    itemsIndexed(group, key = { _, row -> row.key }, contentType = { _, _ -> "routingRule" }) { index, row ->
                        RoutingRuleCard(
                            row = row,
                            shape = routingRuleShape(index, group.lastIndex),
                            selected = row.key in selectedRuleIds,
                            selectionMode = selectionMode,
                            drag = drag,
                            modifier = Modifier.animateItem(placementSpec = if (drag.draggingKey == row.key) null else androidx.compose.animation.core.spring())
                                .zIndex(if (drag.draggingKey == row.key) 1f else 0f)
                                .onPlaced { drag.placed(row.key, it.positionInParent().y, it.size.height) }
                                .graphicsLayer {
                                    translationY = drag.offset(row.key)
                                    alpha = if (row.orphaned) 0.55f else 1f
                                },
                            actions = actions,
                        )
                    }
                }
                routingEmptyOrNoMatch(
                    hasVisibleScopes = visibleScopes.isNotEmpty(),
                    rulesLoaded = rulesLoaded,
                    query = query,
                    actions = actions,
                )
            }
        }
    }
}

private fun LazyListScope.routingTopBanners(
    providerManaged: Boolean,
    hasCustomRules: Boolean,
    providerName: String?,
    providerGeoDataNotice: ProviderGeoDataNotice?,
    missingProfileGeoDataNotice: MissingProfileGeoDataNotice?,
    onProviderGeoDataNoticeClick: () -> Unit,
) {
    if (providerManaged) item(key = "providerRoutingBanner") { ProviderManagedBanner(hasCustomRules, providerName) }
    if (providerGeoDataNotice != null) {
        item(key = "providerGeoDataBanner") { ProviderGeoDataBanner(providerGeoDataNotice, onProviderGeoDataNoticeClick) }
    } else if (missingProfileGeoDataNotice != null) {
        item(key = "missingProfileGeoDataBanner") { MissingProfileGeoDataBanner(missingProfileGeoDataNotice) }
    }
}

private fun LazyListScope.routingEmptyOrNoMatch(
    hasVisibleScopes: Boolean,
    rulesLoaded: Boolean,
    query: String,
    actions: RoutingRuleActions,
) {
    if (hasVisibleScopes) return
    if (query.isNotBlank()) {
        item(key = "noMatchingRules") {
            Text(stringResource(R.string.routing_no_matching_rules), modifier = Modifier.fillMaxWidth().padding(16.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else if (rulesLoaded) {
        emptyRoutingRulesContent(
            onApplyPreset = actions.onApplyPreset,
            onAddRule = actions.onAddRule,
        )
    }
}

@Composable
private fun RoutingScopeResetButton(scope: RoutingRuleScope, serverId: Long?, subscriptionAvailable: Boolean, selecting: Boolean, onReset: (RoutingRuleScope) -> Unit) {
    if (scope == RoutingRuleScope.Custom) return
    val label = stringResource(if (scope == RoutingRuleScope.Profile) R.string.routing_reset_server_rules else R.string.routing_reset_subscription_rules)
    val available = if (scope == RoutingRuleScope.Profile) serverId != null else subscriptionAvailable
    TextButton(
        enabled = !selecting && available,
        onClick = { onReset(scope) },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        modifier = Modifier.semantics { contentDescription = label },
    ) {
        Icon(painterResource(R.drawable.settings_backup_restore_24px), contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.routing_reset_rules_confirm), modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun MissingProfileGeoDataBanner(notice: MissingProfileGeoDataNotice) {
    val entriesText = formatMissingGeoDataEntries(notice.missingEntries)
    val hintRes = if (notice.suggestHappUserAgent) {
        R.string.routing_profile_geodata_missing_hint_happ
    } else {
        R.string.routing_profile_geodata_missing_hint_settings
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.routing_profile_geodata_missing, entriesText),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(hintRes),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ProviderManagedBanner(hasCustomRules: Boolean, providerName: String?) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(
                text = when {
                    hasCustomRules && providerName != null -> stringResource(R.string.routing_some_rules_managed_by_provider, providerName)
                    hasCustomRules -> stringResource(R.string.routing_some_rules_managed_by_selected_subscription)
                    providerName != null -> stringResource(R.string.routing_rules_managed_by_provider, providerName)
                    else -> stringResource(R.string.routing_rules_managed_by_selected_subscription)
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingRuleCard(row: RuleRow, shape: RoundedCornerShape, selected: Boolean, selectionMode: Boolean, drag: RoutingReorderState, actions: RoutingRuleActions, modifier: Modifier = Modifier) {
    val containerColor by animateColorAsState(if (selected) MaterialTheme.colorScheme.selectedCardContainer else MaterialTheme.colorScheme.surfaceContainer, label = "routingRuleContainerColor")
    val profile = row.profile
    val rule = row.rule
    fun click(long: Boolean) {
        when {
            profile != null -> if (long) actions.onProfileRuleLongClick(profile) else actions.onProfileRuleClick(profile)
            row.scope == RoutingRuleScope.Custom -> if (long) actions.onRuleLongClick(requireNotNull(rule)) else actions.onRuleClick(requireNotNull(rule))
            else -> if (long) actions.onSubscriptionRuleLongClick(requireNotNull(rule)) else actions.onSubscriptionRuleClick(requireNotNull(rule))
        }
    }
    Surface(
        color = containerColor,
        shape = shape,
        modifier = modifier.fillMaxWidth()
            .clip(shape)
            .clickable(onClick = { click(false) })
            .semantics {
                this.selected = selected
                onClick {
                    click(false)
                    true
                }
                onLongClick {
                    click(true)
                    true
                }
            },
    ) {
        Row(modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(profile?.name ?: routingRuleDisplayName(requireNotNull(rule)), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(profile?.let { profileRoutingRuleContentText(it) } ?: routingRuleContentText(requireNotNull(rule)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val target = profile?.target?.displayText() ?: rule?.let { stringResource(R.string.routing_rule_target_outbound, it.outboundTag) }
                target?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (row.orphaned) Text(stringResource(R.string.routing_profile_rule_orphaned), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            }
            AnimatedContent(targetState = selectionMode, transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(180)) using null }, label = "routingRuleControl") { selecting ->
                Box(modifier = Modifier.width(52.dp), contentAlignment = Alignment.CenterEnd) {
                    if (selecting) {
                        RoutingDragHandle(row.key, stringResource(R.string.routing_reorder_rule), stringResource(R.string.routing_move_up), stringResource(R.string.routing_move_down), drag, enabled = selectionMode && !row.orphaned)
                    } else {
                        Switch(checked = row.enabled && !row.orphaned, enabled = !selectionMode && !row.orphaned, onCheckedChange = { enabled ->
                            when {
                                profile != null -> actions.onProfileRuleToggled(profile, enabled)
                                row.scope == RoutingRuleScope.Custom -> actions.onRuleToggled(requireNotNull(rule), enabled)
                                else -> actions.onSubscriptionRuleToggled(requireNotNull(rule), enabled)
                            }
                        })
                    }
                }
            }
        }
    }
}

private fun RoutingRuleScope.titleResource(): Int = when (this) {
    RoutingRuleScope.Custom -> R.string.routing_scope_custom
    RoutingRuleScope.Subscription -> R.string.routing_scope_subscription_wide
    RoutingRuleScope.Profile -> R.string.routing_scope_profile_specific
}

internal fun routingRuleShape(index: Int, lastIndex: Int) = RoundedCornerShape(
    topStart = if (index == 0) 20.dp else 4.dp,
    topEnd = if (index == 0) 20.dp else 4.dp,
    bottomStart = if (index == lastIndex) 20.dp else 4.dp,
    bottomEnd = if (index == lastIndex) 20.dp else 4.dp,
)

private data class RuleOrderSnapshot(
    val scopes: List<RoutingRuleScope>,
    val custom: List<RoutingRule>,
    val subscription: List<RoutingRule>,
    val profile: List<ProfileRoutingRule>,
)

private fun persistRoutingOrder(key: String, original: RuleOrderSnapshot, ordered: RuleOrderSnapshot, actions: RoutingRuleActions) {
    when {
        key.startsWith("scope:") -> if (ordered.scopes != original.scopes) actions.onScopesReordered(ordered.scopes)

        key.startsWith("custom:") -> if (ordered.custom != original.custom) actions.onRulesReordered(RoutingRuleScope.Custom, ordered.custom.map { it.id })

        key.startsWith("subscription:") -> if (ordered.subscription != original.subscription) actions.onRulesReordered(RoutingRuleScope.Subscription, ordered.subscription.map { it.id })

        else -> {
            val profile = ordered.profile.filterNot { it.orphaned }
            if (profile != original.profile.filterNot { it.orphaned }) actions.onProfileRulesReordered(profile)
        }
    }
}
