package com.material.xray.navigation

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import com.material.xray.core.data.repository.SettingsSnapshot
import com.material.xray.core.navigation.ConfigViewerKey
import com.material.xray.core.navigation.ConfigViewerTarget
import com.material.xray.core.navigation.DetailKey
import com.material.xray.core.navigation.DnsSettingsKey
import com.material.xray.core.navigation.HomeKey
import com.material.xray.core.navigation.LocalProxySettingsKey
import com.material.xray.core.navigation.LogsKey
import com.material.xray.core.navigation.Navigator
import com.material.xray.core.navigation.RoutingKey
import com.material.xray.core.navigation.RoutingRuleEditorKey
import com.material.xray.core.navigation.RoutingRuleViewerKey
import com.material.xray.core.navigation.SettingsKey
import com.material.xray.core.navigation.XrayCoreSettingsKey
import com.material.xray.feature.configviewer.ConfigViewerRequest
import com.material.xray.feature.configviewer.ConfigViewerScreen
import com.material.xray.feature.home.HomeScreen
import com.material.xray.feature.home.HomeViewModel
import com.material.xray.feature.logs.LogsScreen
import com.material.xray.feature.routing.EditableRoutingRule
import com.material.xray.feature.routing.RoutingRuleEditorScreen
import com.material.xray.feature.routing.RoutingRuleViewerRequest
import com.material.xray.feature.routing.RoutingRuleViewerScreen
import com.material.xray.feature.routing.RoutingScreen
import com.material.xray.feature.routing.RoutingViewModel
import com.material.xray.feature.settings.DnsSettingsScreen
import com.material.xray.feature.settings.LocalProxySettingsScreen
import com.material.xray.feature.settings.OptionalSettingsPage
import com.material.xray.feature.settings.SettingsScreen
import com.material.xray.feature.settings.SettingsViewModel
import com.material.xray.feature.xraycore.XrayCoreScreen
import com.material.xray.feature.xraycore.xrayCoreSummary
import kotlinx.serialization.json.Json
import org.koin.compose.viewmodel.koinViewModel

/**
 * Every destination's entry. `NavDisplay` keeps an entry once it is created, so anything that changes
 * while the entry is on screen is read through a [State] rather than captured.
 */
internal fun appEntryProvider(
    navigator: Navigator,
    openDetail: State<(DetailKey) -> Unit>,
    homeViewModel: HomeViewModel,
    settings: State<SettingsSnapshot>,
    routingSearchRevision: State<Int>,
    pendingSubscriptionLink: State<String?>,
    onSubscriptionLinkHandled: State<() -> Unit>,
    addSubscriptionFocusRequester: FocusRequester,
): (NavKey) -> NavEntry<NavKey> = entryProvider {
    entry<HomeKey> {
        HomeScreen(
            showTitleBarLogo = settings.value.showTitleBarLogo,
            floatingConnectButton = settings.value.floatingConnectButton,
            pendingSubscriptionLink = pendingSubscriptionLink.value,
            onSubscriptionLinkHandled = { onSubscriptionLinkHandled.value() },
            onOpenServerConfig = { serverId, name ->
                openDetail.value(ConfigViewerKey(ConfigViewerTarget.Server(serverId, name)))
            },
            onViewRunningConfig = { openDetail.value(ConfigViewerKey(ConfigViewerTarget.Running)) },
            addSubscriptionFocusRequester = addSubscriptionFocusRequester,
            viewModel = homeViewModel,
        )
    }
    entry<RoutingKey> {
        RoutingScreen(
            showTitleBarLogo = settings.value.showTitleBarLogo,
            onViewRule = { request -> openDetail.value(RoutingRuleViewerKey(Json.encodeToString(request))) },
            onEditRule = { rule -> openDetail.value(RoutingRuleEditorKey(Json.encodeToString(rule))) },
            searchRevision = routingSearchRevision.value,
            viewModel = activityRoutingViewModel(),
        )
    }
    entry<LogsKey> { LogsScreen(settings.value.showTitleBarLogo) }
    entry<SettingsKey> {
        SettingsScreen(
            showTitleBarLogo = settings.value.showTitleBarLogo,
            onOpenDnsSettings = { openDetail.value(DnsSettingsKey) },
            onOpenLocalProxySettings = { openDetail.value(LocalProxySettingsKey) },
            onOpenXrayCore = { openDetail.value(XrayCoreSettingsKey) },
            xrayCorePage = xrayCoreSettingsPage,
            viewModel = activitySettingsViewModel(),
        )
    }
    entry<DnsSettingsKey> { key ->
        DetailKeyContent(key = key, settings = settings.value, onBack = navigator::closeDetail)
    }
    entry<LocalProxySettingsKey> { key ->
        DetailKeyContent(key = key, settings = settings.value, onBack = navigator::closeDetail)
    }
    entry<XrayCoreSettingsKey> { key ->
        val settingsViewModel = activitySettingsViewModel()
        DetailKeyContent(
            key = key,
            settings = settings.value,
            onBack = navigator::closeDetail,
            onXrayCoreDisposed = settingsViewModel::refreshXrayCoreVersion,
        )
    }
    entry<ConfigViewerKey> { key ->
        DetailKeyContent(key = key, settings = settings.value, onBack = navigator::closeDetail)
    }
    entry<RoutingRuleViewerKey> { key ->
        DetailKeyContent(key = key, settings = settings.value, onBack = navigator::closeDetail)
    }
    entry<RoutingRuleEditorKey> { key ->
        DetailKeyContent(key = key, settings = settings.value, onBack = navigator::closeDetail)
    }
}

@Composable
internal fun DetailKeyContent(
    key: DetailKey,
    settings: SettingsSnapshot,
    onBack: () -> Unit,
    onXrayCoreDisposed: () -> Unit = {},
) {
    when (key) {
        DnsSettingsKey -> {
            DnsSettingsScreen(settings = settings, viewModel = activitySettingsViewModel(), onBack = onBack)
        }

        LocalProxySettingsKey -> {
            LocalProxySettingsScreen(settings = settings, viewModel = activitySettingsViewModel(), onBack = onBack)
        }

        XrayCoreSettingsKey -> {
            DisposableEffect(onXrayCoreDisposed) {
                onDispose(onXrayCoreDisposed)
            }
            xrayCoreSettingsPage.content(settings.useRootService, onBack)
        }

        is ConfigViewerKey -> {
            val request = remember(key) { key.request.toConfigViewerRequest() }
            ConfigViewerScreen(request = request, onBack = onBack)
        }

        is RoutingRuleViewerKey -> {
            val request = remember(key) { Json.decodeFromString<RoutingRuleViewerRequest>(key.payload) }
            RoutingRuleViewerScreen(request = request, onBack = onBack)
        }

        is RoutingRuleEditorKey -> {
            val rule = remember(key) { Json.decodeFromString<EditableRoutingRule>(key.payload) }
            RoutingRuleEditorScreen(editableRule = rule, viewModel = activityRoutingViewModel(), onBack = onBack)
        }
    }
}

/**
 * The Routing tab's view model, scoped to the Activity rather than to an entry, so the rule editor
 * (an entry of its own) edits through the same instance the tab shows.
 */
@Composable
private fun activityRoutingViewModel(): RoutingViewModel = koinViewModel(viewModelStoreOwner = requireNotNull(LocalActivity.current as? ViewModelStoreOwner))

@Composable
private fun activitySettingsViewModel(): SettingsViewModel = koinViewModel(viewModelStoreOwner = requireNotNull(LocalActivity.current as? ViewModelStoreOwner))

private fun ConfigViewerTarget.toConfigViewerRequest(): ConfigViewerRequest = when (this) {
    ConfigViewerTarget.Running -> ConfigViewerRequest.Running
    is ConfigViewerTarget.Server -> ConfigViewerRequest.Server(serverId, name)
}

// The Xray core page lives in its own feature so a store build can leave it out: drop this and
// :feature:xraycore, and Settings shows no row for it.
private val xrayCoreSettingsPage = OptionalSettingsPage(
    summary = { xrayCoreSummary() },
    content = { useRootService, onBack -> XrayCoreScreen(useRootService = useRootService, onBack = onBack) },
)
