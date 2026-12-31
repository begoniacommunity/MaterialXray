package com.material.xray.feature.routing.apps

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.AppAlertDialog
import com.material.xray.core.ui.components.DropdownOption
import com.material.xray.core.ui.components.ExpansionArrow
import com.material.xray.core.ui.components.OptionFocusHighlight
import com.material.xray.core.ui.components.ReadOnlyDropdownField
import com.material.xray.core.ui.components.ScrollFadeEdges
import com.material.xray.core.ui.components.SelectableOptionRow
import com.material.xray.core.ui.components.SettingsFieldSpacing

private const val INLINE_SERVER_DROPDOWN_LIMIT = 8

@Composable
internal fun ImportAppRoutesDialog(
    preview: AppClipboardImportPreview.Ready,
    routeOptions: List<AppRouteOption>,
    alwaysProxiedAvailable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (
        action: AppClipboardImportAction,
        proxyOption: AppRouteOption,
        alwaysProxied: Boolean,
        replaceOtherApps: Boolean,
    ) -> Unit,
) {
    val serverOptions = remember(routeOptions) {
        routeOptions.filter { it.kind == AppRouteKind.SERVER }
    }
    val proxyChoices = remember(serverOptions) {
        listOf(AppsViewModel.DEFAULT_ROUTE_OPTION) + serverOptions
    }

    var action by remember(preview) {
        mutableStateOf(
            if (preview.modeHint == AppClipboardModeHint.Bypass) {
                AppClipboardImportAction.NotProxied
            } else {
                AppClipboardImportAction.Proxy
            },
        )
    }
    var selectedProxyKey by remember(preview) {
        mutableStateOf(AppsViewModel.DEFAULT_ROUTE_OPTION.key)
    }
    var followRoutingRules by remember(preview) { mutableStateOf(true) }
    var replaceOtherApps by remember(preview) { mutableStateOf(true) }
    var showServerPicker by remember { mutableStateOf(false) }

    val selectedProxyOption = proxyChoices.firstOrNull { it.key == selectedProxyKey }
        ?: AppsViewModel.DEFAULT_ROUTE_OPTION
    val showServerSelector = action == AppClipboardImportAction.Proxy && serverOptions.size >= 2

    val actionOptions = buildImportActionOptions()
    val matchedCount = preview.matchedPackages.size
    val summaryText = if (preview.missingCount == 0) {
        pluralStringResource(R.plurals.apps_import_matched_only, matchedCount, matchedCount)
    } else {
        pluralStringResource(
            R.plurals.apps_import_matched_with_missing,
            matchedCount,
            matchedCount,
            preview.missingCount,
        )
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_import_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(SettingsFieldSpacing),
            ) {
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                ReadOnlyDropdownField(
                    label = stringResource(R.string.apps_import_action_label),
                    selectedText = actionOptions.first { it.value == action }.label,
                    options = actionOptions,
                    onSelect = { action = it },
                )

                if (showServerSelector) {
                    ImportProxyServerField(
                        proxyChoices = proxyChoices,
                        selectedOption = selectedProxyOption,
                        pickerExpanded = showServerPicker,
                        onOpenPicker = { showServerPicker = true },
                        onSelect = { selectedProxyKey = it.key },
                    )
                }

                if (action == AppClipboardImportAction.Proxy && alwaysProxiedAvailable) {
                    ImportOptionCheckboxRow(
                        checked = followRoutingRules,
                        title = stringResource(R.string.apps_route_follow_rules_title),
                        description = stringResource(R.string.apps_route_follow_rules_description),
                        onCheckedChange = { followRoutingRules = it },
                    )
                }

                ImportOptionCheckboxRow(
                    checked = replaceOtherApps,
                    title = stringResource(
                        if (action == AppClipboardImportAction.Proxy) {
                            R.string.apps_import_other_apps_not_proxied
                        } else {
                            R.string.apps_import_other_apps_default_server
                        },
                    ),
                    description = stringResource(R.string.apps_import_other_apps_description),
                    onCheckedChange = { replaceOtherApps = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        action,
                        if (showServerSelector) selectedProxyOption else AppsViewModel.DEFAULT_ROUTE_OPTION,
                        action == AppClipboardImportAction.Proxy && alwaysProxiedAvailable && !followRoutingRules,
                        replaceOtherApps,
                    )
                },
            ) {
                Text(stringResource(R.string.apps_import_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_cancel))
            }
        },
    )

    if (showServerPicker && showServerSelector) {
        ImportServerPickerDialog(
            serverOptions = serverOptions,
            selectedKey = selectedProxyOption.key,
            onDismiss = { showServerPicker = false },
            onSelect = { option ->
                selectedProxyKey = option.key
                showServerPicker = false
            },
        )
    }
}

@Composable
private fun buildImportActionOptions(): List<DropdownOption<AppClipboardImportAction>> = listOf(
    DropdownOption(
        value = AppClipboardImportAction.Proxy,
        label = stringResource(R.string.apps_import_action_proxy),
    ),
    DropdownOption(
        value = AppClipboardImportAction.NotProxied,
        label = stringResource(R.string.apps_route_direct_title),
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportProxyServerField(
    proxyChoices: List<AppRouteOption>,
    selectedOption: AppRouteOption,
    pickerExpanded: Boolean,
    onOpenPicker: () -> Unit,
    onSelect: (AppRouteOption) -> Unit,
) {
    val context = LocalContext.current
    val selectedText = selectedOption.title.resolve(context)
    if (proxyChoices.size <= INLINE_SERVER_DROPDOWN_LIMIT) {
        val dropdownOptions = proxyChoices.map { option ->
            val subscription = option.subscriptionName.resolve(context)
            val description = option.description.resolve(context)
            val secondary = if (subscription.isNotEmpty() && description.isNotEmpty()) {
                "$subscription \u2022 $description"
            } else {
                description.ifEmpty { subscription.ifEmpty { null } }
            }
            DropdownOption(
                value = option,
                label = option.title.resolve(context),
                description = secondary,
            )
        }
        ReadOnlyDropdownField(
            label = stringResource(R.string.apps_import_server_label),
            selectedText = selectedText,
            options = dropdownOptions,
            onSelect = onSelect,
        )
    } else {
        ExposedDropdownMenuBox(
            expanded = pickerExpanded,
            onExpandedChange = { if (it) onOpenPicker() },
        ) {
            OutlinedTextField(
                state = remember(selectedText) { TextFieldState(selectedText) },
                readOnly = true,
                label = { Text(stringResource(R.string.apps_import_server_label)) },
                trailingIcon = { ExpansionArrow(expanded = pickerExpanded, contentDescription = null) },
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ImportOptionCheckboxRow(
    checked: Boolean,
    title: String,
    description: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = null,
                indication = OptionFocusHighlight,
            ) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(title)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ImportServerPickerDialog(
    serverOptions: List<AppRouteOption>,
    selectedKey: String,
    onDismiss: () -> Unit,
    onSelect: (AppRouteOption) -> Unit,
) {
    val context = LocalContext.current
    val query = remember { TextFieldState() }
    val filteredServers = rememberFilteredServerOptions(serverOptions, query)

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_import_server_label)) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_close))
            }
        },
        text = {
            Box(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    item(key = "defaultServer", contentType = "routeOption") {
                        SelectableOptionRow(
                            title = AppsViewModel.DEFAULT_ROUTE_OPTION.title.resolve(context),
                            description = AppsViewModel.DEFAULT_ROUTE_OPTION.description.resolve(context),
                            selected = selectedKey == AppsViewModel.DEFAULT_ROUTE_OPTION.key,
                            onSelect = { onSelect(AppsViewModel.DEFAULT_ROUTE_OPTION) },
                        )
                    }
                    item(contentType = "divider") {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    }
                    serverRoutePickerItems(
                        serverOptions = filteredServers,
                        query = query,
                        showSearch = true,
                        isSelected = { it.key == selectedKey },
                        onSelect = onSelect,
                    )
                }
                ScrollFadeEdges(fadeColor = AlertDialogDefaults.containerColor)
            }
        },
    )
}

@Composable
internal fun rememberFilteredServerOptions(
    serverOptions: List<AppRouteOption>,
    query: TextFieldState,
): List<AppRouteOption> {
    val context = LocalContext.current
    val filtered by remember(serverOptions, query) {
        derivedStateOf {
            val trimmed = query.text.trim()
            if (trimmed.isEmpty()) {
                serverOptions
            } else {
                serverOptions.filter { option ->
                    option.title.resolve(context).contains(trimmed, ignoreCase = true) ||
                        option.subscriptionName.resolve(context).contains(trimmed, ignoreCase = true) ||
                        option.description.resolve(context).contains(trimmed, ignoreCase = true)
                }
            }
        }
    }
    return filtered
}

internal fun LazyListScope.serverRoutePickerItems(
    serverOptions: List<AppRouteOption>,
    query: TextFieldState,
    showSearch: Boolean,
    isSelected: (AppRouteOption) -> Boolean,
    onSelect: (AppRouteOption) -> Unit,
    enabled: Boolean = true,
) {
    if (showSearch) {
        item(key = "serverSearch", contentType = "serverSearch") {
            val contentAlpha by animateFloatAsState(
                targetValue = if (enabled) 1f else 0.38f,
                animationSpec = tween(180),
                label = "serverSearchAlpha",
            )
            val cursorColor = if (enabled && WindowInsets.ime.getBottom(LocalDensity.current) > 0) {
                MaterialTheme.colorScheme.primary
            } else {
                Color.Transparent
            }
            OutlinedTextField(
                state = query,
                enabled = enabled,
                label = { Text(stringResource(R.string.apps_find_servers)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                colors = OutlinedTextFieldDefaults.colors(cursorColor = cursorColor),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(contentAlpha),
            )
        }
    }
    serverOptions.groupBy { it.subscriptionId }.forEach { (subscriptionId, options) ->
        item(key = "subscription:$subscriptionId", contentType = "subscriptionHeading") {
            val context = LocalContext.current
            val contentAlpha by animateFloatAsState(
                targetValue = if (enabled) 1f else 0.38f,
                animationSpec = tween(180),
                label = "subscriptionHeadingAlpha",
            )
            Text(
                text = options.first().subscriptionName.resolve(context),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .alpha(contentAlpha)
                    .padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 6.dp),
            )
        }
        items(items = options, key = { it.key }, contentType = { "routeOption" }) { option ->
            val context = LocalContext.current
            SelectableOptionRow(
                title = option.title.resolve(context),
                description = option.description.resolve(context),
                selected = isSelected(option),
                enabled = enabled,
                onSelect = { onSelect(option) },
            )
        }
    }
}

@Composable
internal fun ExportAppRoutesDialog(
    summary: AppClipboardExportSummary,
    onDismiss: () -> Unit,
    onConfirm: (AppClipboardExportCategory) -> Unit,
) {
    var selectedCategory by remember(summary) {
        mutableStateOf(summary.defaultCategory())
    }
    val proxiedCount = summary.proxiedPackages.size
    val notProxiedCount = summary.notProxiedPackages.size

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_export_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SelectableOptionRow(
                    title = stringResource(R.string.apps_export_proxied_title),
                    description = pluralStringResource(R.plurals.apps_export_app_count, proxiedCount, proxiedCount),
                    selected = selectedCategory == AppClipboardExportCategory.Proxied,
                    enabled = proxiedCount > 0,
                    onSelect = { selectedCategory = AppClipboardExportCategory.Proxied },
                )
                SelectableOptionRow(
                    title = stringResource(R.string.apps_export_not_proxied_title),
                    description = pluralStringResource(R.plurals.apps_export_app_count, notProxiedCount, notProxiedCount),
                    selected = selectedCategory == AppClipboardExportCategory.NotProxied,
                    enabled = notProxiedCount > 0,
                    onSelect = { selectedCategory = AppClipboardExportCategory.NotProxied },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = summary.packagesFor(selectedCategory).isNotEmpty(),
                onClick = { onConfirm(selectedCategory) },
            ) {
                Text(stringResource(R.string.apps_export_copy))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_cancel))
            }
        },
    )
}
