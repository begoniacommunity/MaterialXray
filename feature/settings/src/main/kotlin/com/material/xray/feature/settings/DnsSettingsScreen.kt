package com.material.xray.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.material.xray.core.data.repository.SettingsSnapshot
import com.material.xray.core.model.DnsPreset
import com.material.xray.core.model.FakeDnsSettings
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.dnsPresetFor
import com.material.xray.core.model.isEncryptedDnsValue
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.AnimatedOptionContent
import com.material.xray.core.ui.components.DropdownOption
import com.material.xray.core.ui.components.FadingOutlinedTextField as OutlinedTextField
import com.material.xray.core.ui.components.ReadOnlyDropdownField
import com.material.xray.core.ui.components.ScrolledTopAppBar
import com.material.xray.core.ui.components.SettingsFieldSpacing
import com.material.xray.core.ui.components.SettingsItemSpacing
import com.material.xray.core.ui.components.SettingsSwitchRow
import com.material.xray.core.ui.components.TooltipIconButton
import com.material.xray.core.ui.components.rememberOptionValue
import com.material.xray.core.ui.text.descriptionResource
import com.material.xray.core.ui.text.labelResource

/**
 * The DNS settings subpage, reached from the Core section of the settings list.
 *
 * DNS gets a page of its own because the two resolver lists only make sense next to an explanation
 * of which names each one answers, and that does not fit under a text field. It reuses
 * [SettingsViewModel] rather than owning one, so the list and DNS page share their current settings and operations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DnsSettingsScreen(
    settings: SettingsSnapshot,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(rememberTopAppBarState())

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.navigationBars,
        topBar = {
            ScrolledTopAppBar(
                title = stringResource(R.string.settings_dns_title),
                scrollBehavior = scrollBehavior,
                showLogo = false,
                navigationIcon = {
                    TooltipIconButton(tooltip = stringResource(R.string.settings_dns_back), onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.settings_dns_back),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsItemSpacing),
        ) {
            item(key = "intro") {
                Text(
                    text = stringResource(R.string.settings_dns_intro),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item(key = "prefer_profile_dns") {
                // While the selected server's subscription decides this, the switch shows and edits
                // the choice for that subscription; the global one applies again elsewhere.
                val subscriptionDns = viewModel.selectedSubscriptionProfileDns.collectAsStateWithLifecycle().value
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_prefer_profile_dns_title),
                    description = stringResource(
                        when {
                            subscriptionDns.provider == null -> R.string.settings_prefer_profile_dns_description
                            subscriptionDns.override != null -> R.string.settings_prefer_profile_dns_subscription_override
                            subscriptionDns.provider -> R.string.settings_prefer_profile_dns_forced_on
                            else -> R.string.settings_prefer_profile_dns_forced_off
                        },
                    ),
                    checked = subscriptionDns.provider?.let { subscriptionDns.override ?: it } ?: settings.preferProfileDns,
                    onCheckedChange = viewModel::setPreferProfileDns,
                )
            }

            item(key = "sniffing") {
                SniffingSection(
                    mode = settings.sniffingMode,
                    showAdvancedOptions = settings.showAdvancedOptions,
                    ipv4Pool = settings.fakeDnsIpv4Pool,
                    ipv6Pool = settings.fakeDnsIpv6Pool,
                    onModeChange = viewModel::setSniffingMode,
                    onPoolsSave = viewModel::setFakeDnsPools,
                )
            }

            item(key = "primary") {
                DnsResolverSection(
                    title = stringResource(R.string.settings_dns_primary_title),
                    description = stringResource(R.string.settings_dns_primary_description),
                    servers = settings.dnsServers,
                    // An empty primary list makes Xray ask the network's own resolver.
                    emptyLabel = stringResource(R.string.dns_preset_system_label),
                    emptyDescription = stringResource(R.string.dns_preset_system_description),
                    onServersChange = viewModel::setDnsServers,
                )
            }

            item(key = "direct") {
                DnsResolverSection(
                    title = stringResource(R.string.settings_dns_direct_title),
                    description = stringResource(R.string.settings_dns_direct_description),
                    servers = settings.domesticDnsServers,
                    // An empty direct list asks the network's own resolver, as the primary list does.
                    emptyLabel = stringResource(R.string.dns_preset_system_label),
                    emptyDescription = stringResource(R.string.dns_preset_system_description),
                    onServersChange = viewModel::setDomesticDnsServers,
                )
            }
        }
    }
}

@Composable
private fun SniffingSection(
    mode: SniffingMode,
    showAdvancedOptions: Boolean,
    ipv4Pool: String,
    ipv6Pool: String,
    onModeChange: (SniffingMode) -> Unit,
    onPoolsSave: (ipv4Pool: String, ipv6Pool: String) -> Unit,
) {
    val ipv4Draft = rememberSaveable(ipv4Pool, saver = TextFieldState.Saver) { TextFieldState(ipv4Pool) }
    val ipv6Draft = rememberSaveable(ipv6Pool, saver = TextFieldState.Saver) { TextFieldState(ipv6Pool) }
    val showPools = showAdvancedOptions && mode == SniffingMode.FakeDns
    val shownIpv4Draft = rememberOptionValue(showPools, ipv4Draft)
    val shownIpv6Draft = rememberOptionValue(showPools, ipv6Draft)
    val shownIpv4 = rememberOptionValue(showPools, ipv4Pool)
    val shownIpv6 = rememberOptionValue(showPools, ipv6Pool)
    val parsedIpv4 = FakeDnsSettings.parseOrNullIpv4Pool(shownIpv4Draft.text.toString())
    val parsedIpv6 = FakeDnsSettings.parseOrNullIpv6Pool(shownIpv6Draft.text.toString())
    val hasChanges = (parsedIpv4 != null && parsedIpv4 != shownIpv4) ||
        (parsedIpv6 != null && parsedIpv6 != shownIpv6) ||
        (parsedIpv4 == null) ||
        (parsedIpv6 == null)

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp - SettingsItemSpacing),
    ) {
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

        Spacer(Modifier.height(12.dp))
        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_dns_sniffing_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.settings_dns_sniffing_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(SettingsFieldSpacing))
        ReadOnlyDropdownField(
            label = stringResource(R.string.settings_dns_sniffing_label),
            selectedText = stringResource(mode.labelResource),
            supportingText = stringResource(mode.descriptionResource),
            options = SniffingMode.entries.map { option ->
                DropdownOption(
                    value = option,
                    label = stringResource(option.labelResource),
                    description = stringResource(option.descriptionResource),
                )
            },
            onSelected = onModeChange,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        AnimatedOptionContent(visible = showPools) {
            Spacer(Modifier.height(SettingsFieldSpacing))
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(SettingsFieldSpacing),
            ) {
                OutlinedTextField(
                    state = shownIpv4Draft,
                    label = { Text(stringResource(R.string.settings_dns_fakedns_ipv4_pool_label)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    isError = parsedIpv4 == null,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(
                            if (parsedIpv4 == null) {
                                stringResource(R.string.settings_dns_fakedns_ipv4_pool_error)
                            } else {
                                stringResource(
                                    R.string.settings_dns_fakedns_ipv4_pool_supporting_text,
                                    FakeDnsSettings.DEFAULT_IPV4_POOL,
                                )
                            },
                        )
                    },
                )
                OutlinedTextField(
                    state = shownIpv6Draft,
                    label = { Text(stringResource(R.string.settings_dns_fakedns_ipv6_pool_label)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    isError = parsedIpv6 == null,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(
                            if (parsedIpv6 == null) {
                                stringResource(R.string.settings_dns_fakedns_ipv6_pool_error)
                            } else {
                                stringResource(
                                    R.string.settings_dns_fakedns_ipv6_pool_supporting_text,
                                    FakeDnsSettings.DEFAULT_IPV6_POOL,
                                )
                            },
                        )
                    },
                )
                AnimatedOptionContent(visible = hasChanges) {
                    Button(
                        onClick = { onPoolsSave(shownIpv4Draft.text.toString(), shownIpv6Draft.text.toString()) },
                        enabled = showPools && parsedIpv4 != null && parsedIpv6 != null,
                    ) {
                        Text(stringResource(R.string.settings_save))
                    }
                }
            }
        }
    }
}

/**
 * One resolver list: which provider answers it, whether the queries are encrypted, and the raw
 * addresses when the provider is [DnsPreset.Custom].
 *
 * The stored value is the only source of truth for the provider, so picking one from the menu just
 * writes that provider's addresses. Two things the value cannot express are held locally: that the
 * user asked for [DnsPreset.Custom] before typing anything, and whether encryption is wanted while
 * sitting on a preset that has no addresses to encrypt. Both reset whenever [servers] changes
 * underneath.
 *
 * [emptyLabel] and [emptyDescription] name [DnsPreset.System], because an empty list means something
 * different for each list and the preset cannot say which caller it is describing.
 */
@Composable
private fun DnsResolverSection(
    title: String,
    description: String,
    servers: String,
    emptyLabel: String,
    emptyDescription: String,
    onServersChange: (String) -> Unit,
) {
    val storedPreset = remember(servers) { dnsPresetFor(servers) }
    var customPicked by rememberSaveable(servers) { mutableStateOf(storedPreset == DnsPreset.Custom) }
    var encryptionWanted by rememberSaveable(servers) {
        // Seeded from the stored value when there is one to read. An empty or hand-typed list says
        // nothing about encryption, so the next provider picked from the menu gets it.
        mutableStateOf(isEncryptedDnsValue(servers) || !storedPreset.supportsEncryption)
    }
    val editingServers = rememberSaveable(servers, saver = TextFieldState.Saver) { TextFieldState(servers) }
    val preset = if (customPicked) DnsPreset.Custom else storedPreset
    val shownPreset = rememberOptionValue(preset.supportsEncryption, preset)
    val shownEncryptionWanted = rememberOptionValue(preset.supportsEncryption, encryptionWanted)
    val customVisible = preset == DnsPreset.Custom
    val customDraft = rememberOptionValue(customVisible, editingServers)
    val shownServers = rememberOptionValue(customVisible, servers)

    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp - SettingsItemSpacing),
    ) {
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

        Spacer(Modifier.height(12.dp))
        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(SettingsFieldSpacing))
        ReadOnlyDropdownField(
            label = stringResource(R.string.settings_dns_provider_label),
            selectedText = preset.label(emptyLabel),
            supportingText = preset.description(emptyDescription),
            options = DnsPreset.entries.map { option ->
                DropdownOption(
                    value = option,
                    label = option.label(emptyLabel),
                    description = option.description(emptyDescription),
                )
            },
            onSelected = { picked ->
                customPicked = picked == DnsPreset.Custom
                if (picked != DnsPreset.Custom) {
                    onServersChange(picked.servers(encryptionWanted && picked.supportsEncryption))
                }
            },
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        AnimatedOptionContent(visible = preset.supportsEncryption) {
            Spacer(Modifier.height(SettingsItemSpacing))
            SettingsSwitchRow(
                title = stringResource(R.string.settings_dns_encrypted_title),
                description = if (shownEncryptionWanted && !shownPreset.encryptsIpv6) {
                    stringResource(
                        R.string.settings_dns_encrypted_ipv4_only,
                        stringResource(shownPreset.labelResource),
                    )
                } else {
                    null
                },
                checked = shownEncryptionWanted,
                enabled = preset.supportsEncryption,
                onCheckedChange = { wanted ->
                    encryptionWanted = wanted
                    onServersChange(shownPreset.servers(wanted))
                },
            )
        }

        AnimatedOptionContent(visible = customVisible) {
            Spacer(Modifier.height(SettingsFieldSpacing))
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                OutlinedTextField(
                    state = customDraft,
                    label = { Text(stringResource(R.string.settings_dns_custom_label)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.settings_dns_custom_supporting_text)) },
                )
                AnimatedOptionContent(visible = customDraft.text.toString().trim() != shownServers) {
                    Spacer(Modifier.height(SettingsItemSpacing))
                    Button(onClick = { onServersChange(customDraft.text.toString()) }, enabled = customVisible) {
                        Text(stringResource(R.string.settings_save))
                    }
                }
            }
        }
    }
}

@Composable
private fun DnsPreset.label(emptyLabel: String): String = if (this == DnsPreset.System) emptyLabel else stringResource(labelResource)

@Composable
private fun DnsPreset.description(emptyDescription: String): String = if (this == DnsPreset.System) emptyDescription else stringResource(descriptionResource)
