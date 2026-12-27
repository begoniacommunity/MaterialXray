package com.material.xray.feature.routing.apps

import com.material.xray.core.database.entity.AppBypassEntity
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.toAppBypassEntity
import com.material.xray.core.model.SubscriptionAppRouting
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.appKey

private val CLIPBOARD_TOKEN_DELIMITER = Regex("""[,;\s]+""")
private const val ADB_PACKAGE_PREFIX = "package:"

internal enum class AppClipboardModeHint {
    Proxy,
    Bypass,
}

internal enum class AppClipboardImportAction {
    Proxy,
    NotProxied,
    BypassTun,
}

internal enum class AppClipboardExportCategory {
    Proxied,
    NotProxied,
}

internal data class ParsedAppClipboardList(
    val packageNames: List<String>,
    val modeHint: AppClipboardModeHint?,
)

internal sealed interface AppClipboardImportPreview {
    data object EmptyClipboard : AppClipboardImportPreview

    data class NoMatchingInstalledApps(
        val parsedCount: Int,
    ) : AppClipboardImportPreview

    data class Ready(
        val matchedPackages: List<String>,
        val missingCount: Int,
        val modeHint: AppClipboardModeHint?,
    ) : AppClipboardImportPreview
}

internal data class AppClipboardExportSummary(
    val proxiedPackages: List<String> = emptyList(),
    val notProxiedPackages: List<String> = emptyList(),
) {
    fun packagesFor(category: AppClipboardExportCategory): List<String> = when (category) {
        AppClipboardExportCategory.Proxied -> proxiedPackages
        AppClipboardExportCategory.NotProxied -> notProxiedPackages
    }

    fun defaultCategory(): AppClipboardExportCategory = when {
        proxiedPackages.isEmpty() && notProxiedPackages.isNotEmpty() -> AppClipboardExportCategory.NotProxied
        notProxiedPackages.isEmpty() -> AppClipboardExportCategory.Proxied
        notProxiedPackages.size < proxiedPackages.size -> AppClipboardExportCategory.NotProxied
        else -> AppClipboardExportCategory.Proxied
    }
}

internal fun parseAppClipboardList(raw: String): ParsedAppClipboardList {
    val lines = raw.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .toList()
    if (lines.isEmpty()) return ParsedAppClipboardList(emptyList(), null)

    val (modeHint, startIndex) = when {
        lines.first().equals("false", ignoreCase = true) -> AppClipboardModeHint.Proxy to 1
        lines.first().equals("true", ignoreCase = true) -> AppClipboardModeHint.Bypass to 1
        else -> null to 0
    }

    val packages = buildList {
        for (index in startIndex until lines.size) {
            val line = lines[index]
            if (line.startsWith("#") || line.contains("://")) continue
            CLIPBOARD_TOKEN_DELIMITER.split(line).forEach { rawToken ->
                val token = stripAdbPackagePrefix(rawToken).trim()
                if (SubscriptionAppRouting.PACKAGE_NAME_REGEX.matches(token)) {
                    add(token)
                }
            }
        }
    }.distinct()

    return ParsedAppClipboardList(
        packageNames = packages,
        modeHint = modeHint,
    )
}

internal fun matchClipboardImport(
    parsed: ParsedAppClipboardList,
    installedPackages: Set<String>,
): AppClipboardImportPreview {
    if (parsed.packageNames.isEmpty()) return AppClipboardImportPreview.EmptyClipboard
    val matched = parsed.packageNames.filter { it in installedPackages }
    if (matched.isEmpty()) {
        return AppClipboardImportPreview.NoMatchingInstalledApps(parsed.packageNames.size)
    }
    return AppClipboardImportPreview.Ready(
        matchedPackages = matched,
        missingCount = parsed.packageNames.size - matched.size,
        modeHint = parsed.modeHint,
    )
}

internal fun formatAppClipboardExport(packageNames: Collection<String>): String = packageNames
    .asSequence()
    .map(String::trim)
    .filter(String::isNotEmpty)
    .distinct()
    .sorted()
    .joinToString("\n")

internal fun buildAppClipboardExportSummary(
    apps: List<AppItem>,
    defaultOutbound: XrayOutbound,
): AppClipboardExportSummary {
    val inheritProxied = defaultOutbound == XrayOutbound.Proxy
    val proxied = linkedSetOf<String>()
    val notProxied = linkedSetOf<String>()
    apps.forEach { app ->
        val isProxied = if (app.alwaysProxied) {
            true
        } else {
            when (app.routeKind) {
                AppRouteKind.DEFAULT, AppRouteKind.SERVER -> true
                AppRouteKind.INHERIT -> inheritProxied
                AppRouteKind.DIRECT, AppRouteKind.BYPASS -> false
            }
        }
        if (isProxied) {
            proxied += app.packageName
        } else {
            notProxied += app.packageName
        }
    }
    return AppClipboardExportSummary(
        proxiedPackages = proxied.sorted(),
        notProxiedPackages = notProxied.sorted(),
    )
}

internal fun resolveImportTargetAssignment(
    action: AppClipboardImportAction,
    proxyOption: AppRouteOption,
    alwaysProxied: Boolean,
    useRootService: Boolean,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): AppRouteAssignment = when (action) {
    AppClipboardImportAction.Proxy -> {
        if (!useRootService) {
            AppRouteAssignment(AppRouteMode.DefaultOutbound)
        } else {
            when (proxyOption.kind) {
                AppRouteKind.SERVER -> {
                    val base = proxyOption.serverId?.let { AppRouteAssignment(AppRouteMode.Server, it) }
                        ?: AppRouteAssignment(AppRouteMode.DefaultSelected)
                    base.copy(alwaysProxied = alwaysProxied)
                }

                else -> when {
                    alwaysProxied -> AppRouteAssignment(AppRouteMode.DefaultSelected, alwaysProxied = true)
                    defaultOutbound == XrayOutbound.Proxy -> AppRouteAssignment(AppRouteMode.DefaultOutbound)
                    else -> AppRouteAssignment(AppRouteMode.DefaultSelected)
                }
            }
        }
    }

    AppClipboardImportAction.NotProxied -> AppRouteAssignment(AppRouteMode.Direct)

    AppClipboardImportAction.BypassTun -> AppRouteAssignment(
        if (useRootService) AppRouteMode.Bypass else AppRouteMode.Direct,
    )
}

internal fun buildImportedAppAssignments(
    installedApps: List<InstalledAppRecord>,
    currentAssignments: List<AppBypassEntity>,
    matchedPackages: Set<String>,
    targetAssignment: AppRouteAssignment,
    replaceOtherApps: Boolean,
): List<AppBypassEntity> {
    val uniqueInstalled = installedApps.distinctBy { it.profileId to it.packageName }
    val targetIsImplicitDefault = targetAssignment.mode == AppRouteMode.DefaultOutbound &&
        !targetAssignment.alwaysProxied
    val targetIsProxying = targetAssignment.mode == AppRouteMode.DefaultOutbound ||
        targetAssignment.mode == AppRouteMode.DefaultSelected ||
        targetAssignment.mode == AppRouteMode.Server ||
        targetAssignment.mode == AppRouteMode.AlwaysProxied
    val currentByKey = currentAssignments.associateBy { appKey(it.profileId, it.packageName) }
    val installedKeys = uniqueInstalled.mapTo(mutableSetOf()) { appKey(it.profileId, it.packageName) }

    return buildList {
        uniqueInstalled.forEach { app ->
            if (app.packageName in matchedPackages) {
                if (!targetIsImplicitDefault) {
                    add(
                        targetAssignment.toAppBypassEntity(
                            packageName = app.packageName,
                            profileId = app.profileId,
                            uid = app.uid,
                            manual = true,
                        ),
                    )
                }
            } else if (replaceOtherApps) {
                if (targetIsProxying) {
                    add(
                        AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity(
                            packageName = app.packageName,
                            profileId = app.profileId,
                            uid = app.uid,
                            manual = true,
                        ),
                    )
                }
            } else {
                currentByKey[appKey(app.profileId, app.packageName)]?.let(::add)
            }
        }
        if (!replaceOtherApps) {
            currentAssignments.forEach { existing ->
                val key = appKey(existing.profileId, existing.packageName)
                if (key !in installedKeys && existing.packageName !in matchedPackages) {
                    add(existing)
                }
            }
        }
    }.sortedWith(compareBy(AppBypassEntity::profileId, AppBypassEntity::packageName))
}

private fun stripAdbPackagePrefix(token: String): String = if (token.startsWith(ADB_PACKAGE_PREFIX, ignoreCase = true)) {
    token.substring(ADB_PACKAGE_PREFIX.length)
} else {
    token
}
