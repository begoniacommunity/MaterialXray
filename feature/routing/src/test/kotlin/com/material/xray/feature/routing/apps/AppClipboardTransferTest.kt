package com.material.xray.feature.routing.apps

import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.routeAssignment
import com.material.xray.core.database.entity.toAppBypassEntity
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.appKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppClipboardTransferTest {

    @Test
    fun `parseAppClipboardList reads v2rayNG proxy list starting with false`() {
        val raw = """
            false
            com.google.android.GoogleCamera
            org.telegram.messenger
            com.anthropic.claude
            app.revanced.android.youtube
        """.trimIndent()

        val parsed = parseAppClipboardList(raw)

        assertEquals(AppClipboardModeHint.Proxy, parsed.modeHint)
        assertEquals(
            listOf(
                "com.google.android.GoogleCamera",
                "org.telegram.messenger",
                "com.anthropic.claude",
                "app.revanced.android.youtube",
            ),
            parsed.packageNames,
        )
    }

    @Test
    fun `parseAppClipboardList reads v2rayNG bypass list starting with true case-insensitively`() {
        val raw = "  TRUE \r\ncom.bank.one\r\nru.sberbankmobile\r\n"

        val parsed = parseAppClipboardList(raw)

        assertEquals(AppClipboardModeHint.Bypass, parsed.modeHint)
        assertEquals(listOf("com.bank.one", "ru.sberbankmobile"), parsed.packageNames)
    }

    @Test
    fun `parseAppClipboardList reads plain Happ export without boolean header`() {
        val raw = """
            com.google.android.GoogleCamera
            org.chromium.webapk.a25da451968c0c696_v2
            com.google.android.gms
            com.reddit.frontpage
        """.trimIndent()

        val parsed = parseAppClipboardList(raw)

        assertNull(parsed.modeHint)
        assertEquals(
            listOf(
                "com.google.android.GoogleCamera",
                "org.chromium.webapk.a25da451968c0c696_v2",
                "com.google.android.gms",
                "com.reddit.frontpage",
            ),
            parsed.packageNames,
        )
    }

    @Test
    fun `parseAppClipboardList supports delimiters adb prefix comments urls and deduplicates`() {
        val raw = """
            # comment line
            vless://uuid@example.com:443#server
            https://example.com/sub
            package:org.telegram.messenger, com.whatsapp; com.brave.browser
            org.telegram.messenger invalid_token 123.invalid
            PACKAGE:com.github.android
        """.trimIndent()

        val parsed = parseAppClipboardList(raw)

        assertNull(parsed.modeHint)
        assertEquals(
            listOf(
                "org.telegram.messenger",
                "com.whatsapp",
                "com.brave.browser",
                "com.github.android",
            ),
            parsed.packageNames,
        )
    }

    @Test
    fun `matchClipboardImport reports empty missing and partial matches`() {
        val installed = setOf("org.telegram.messenger", "com.whatsapp")

        assertEquals(
            AppClipboardImportPreview.EmptyClipboard,
            matchClipboardImport(ParsedAppClipboardList(emptyList(), null), installed),
        )
        assertEquals(
            AppClipboardImportPreview.NoMatchingInstalledApps(parsedCount = 2),
            matchClipboardImport(
                ParsedAppClipboardList(listOf("com.missing.one", "com.missing.two"), AppClipboardModeHint.Proxy),
                installed,
            ),
        )
        assertEquals(
            AppClipboardImportPreview.Ready(
                matchedPackages = listOf("org.telegram.messenger"),
                missingCount = 1,
                modeHint = AppClipboardModeHint.Bypass,
            ),
            matchClipboardImport(
                ParsedAppClipboardList(
                    listOf("org.telegram.messenger", "com.missing.one"),
                    AppClipboardModeHint.Bypass,
                ),
                installed,
            ),
        )
    }

    @Test
    fun `formatAppClipboardExport outputs deduplicated sorted package names one per line`() {
        val output = formatAppClipboardExport(
            listOf(" org.telegram.messenger ", "com.whatsapp", "com.anthropic.claude", "com.whatsapp", ""),
        )

        assertEquals(
            "com.anthropic.claude\ncom.whatsapp\norg.telegram.messenger",
            output,
        )
    }

    @Test
    fun `exportSummary defaultCategory prefers smaller non-empty category and ties to proxied`() {
        assertEquals(
            AppClipboardExportCategory.NotProxied,
            AppClipboardExportSummary(
                proxiedPackages = emptyList(),
                notProxiedPackages = listOf("com.bank.app"),
            ).defaultCategory(),
        )
        assertEquals(
            AppClipboardExportCategory.Proxied,
            AppClipboardExportSummary(
                proxiedPackages = listOf("org.telegram.messenger"),
                notProxiedPackages = emptyList(),
            ).defaultCategory(),
        )
        assertEquals(
            AppClipboardExportCategory.NotProxied,
            AppClipboardExportSummary(
                proxiedPackages = listOf("a.app", "b.app", "c.app"),
                notProxiedPackages = listOf("d.app"),
            ).defaultCategory(),
        )
        assertEquals(
            AppClipboardExportCategory.Proxied,
            AppClipboardExportSummary(
                proxiedPackages = listOf("a.app"),
                notProxiedPackages = listOf("b.app", "c.app"),
            ).defaultCategory(),
        )
        assertEquals(
            AppClipboardExportCategory.Proxied,
            AppClipboardExportSummary(
                proxiedPackages = listOf("a.app"),
                notProxiedPackages = listOf("b.app"),
            ).defaultCategory(),
        )
    }

    @Test
    fun `buildAppClipboardExportSummary classifies all route kinds including inherit by default outbound`() {
        val apps = listOf(
            appItem("com.default.app", AppRouteKind.DEFAULT),
            appItem("com.server.app", AppRouteKind.SERVER),
            appItem("com.always.app", AppRouteKind.DEFAULT, alwaysProxied = true),
            appItem("com.direct.app", AppRouteKind.DIRECT),
            appItem("com.direct.app", AppRouteKind.DIRECT, profileId = 10),
            appItem("com.bypass.app", AppRouteKind.BYPASS),
            appItem("com.inherit.app", AppRouteKind.INHERIT),
        )

        val withProxyDefault = buildAppClipboardExportSummary(apps, XrayOutbound.Proxy)
        assertEquals(
            listOf("com.always.app", "com.default.app", "com.inherit.app", "com.server.app"),
            withProxyDefault.proxiedPackages,
        )
        assertEquals(
            listOf("com.bypass.app", "com.direct.app"),
            withProxyDefault.notProxiedPackages,
        )

        val withDirectDefault = buildAppClipboardExportSummary(apps, XrayOutbound.Direct)
        assertEquals(
            listOf("com.always.app", "com.default.app", "com.server.app"),
            withDirectDefault.proxiedPackages,
        )
        assertEquals(
            listOf("com.bypass.app", "com.direct.app", "com.inherit.app"),
            withDirectDefault.notProxiedPackages,
        )

        val withBlockDefault = buildAppClipboardExportSummary(apps, XrayOutbound.Block)
        assertEquals(
            listOf("com.always.app", "com.default.app", "com.server.app"),
            withBlockDefault.proxiedPackages,
        )
        assertEquals(
            listOf("com.bypass.app", "com.direct.app", "com.inherit.app"),
            withBlockDefault.notProxiedPackages,
        )
    }

    @Test
    fun `buildImportedAppAssignments proxies matched apps and bypasses others when replacing`() {
        val installed = listOf(
            InstalledAppRecord("org.telegram.messenger", profileId = 0, uid = 10_001),
            InstalledAppRecord("org.telegram.messenger", profileId = 10, uid = 1_010_001),
            InstalledAppRecord("com.google.android.gms", profileId = 0, uid = 10_002),
            InstalledAppRecord("com.bank.app", profileId = 0, uid = 10_003),
            InstalledAppRecord("com.work.bank", profileId = 10, uid = 1_010_003),
        )
        val existing = listOf(
            AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity("org.telegram.messenger", 0, 10_001, manual = true),
            AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity("com.uninstalled.app", 0, 10_099, manual = true),
        )

        val result = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = existing,
            matchedPackages = setOf("org.telegram.messenger", "com.google.android.gms"),
            targetAssignment = AppRouteAssignment(AppRouteMode.DefaultOutbound),
            replaceOtherApps = true,
        )

        assertEquals(
            listOf(
                0 to "com.bank.app",
                10 to "com.work.bank",
            ),
            result.map { it.profileId to it.packageName },
        )
        assertTrue(result.all { it.routeAssignment().mode == AppRouteMode.Direct && it.manual })
    }

    @Test
    fun `buildImportedAppAssignments applies specific server and always proxied while keeping other apps`() {
        val installed = listOf(
            InstalledAppRecord("org.telegram.messenger", profileId = 0, uid = 10_001),
            InstalledAppRecord("com.bank.app", profileId = 0, uid = 10_002),
        )
        val existingBank = AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity("com.bank.app", 0, 10_002, manual = true)
        val existingUninstalled = AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity("com.old.app", 0, 10_099, manual = true)

        val result = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = listOf(existingBank, existingUninstalled),
            matchedPackages = setOf("org.telegram.messenger"),
            targetAssignment = AppRouteAssignment(AppRouteMode.Server, serverId = 42L, alwaysProxied = true),
            replaceOtherApps = false,
        )

        assertEquals(
            listOf("com.bank.app", "com.old.app", "org.telegram.messenger"),
            result.map { it.packageName },
        )
        val telegram = result.first { it.packageName == "org.telegram.messenger" }
        assertEquals(
            AppRouteAssignment(AppRouteMode.Server, serverId = 42L, alwaysProxied = true),
            telegram.routeAssignment(),
        )
        assertTrue(telegram.manual)
        assertEquals(existingBank, result.first { it.packageName == "com.bank.app" })
        assertEquals(existingUninstalled, result.first { it.packageName == "com.old.app" })
    }

    @Test
    fun `buildImportedAppAssignments sets bypass mode on matched apps and resets others when replacing`() {
        val installed = listOf(
            InstalledAppRecord("com.bank.app", profileId = 0, uid = 10_001),
            InstalledAppRecord("org.telegram.messenger", profileId = 0, uid = 10_002),
        )
        val existing = listOf(
            AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity("org.telegram.messenger", 0, 10_002, manual = true),
        )

        val directResult = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = existing,
            matchedPackages = setOf("com.bank.app"),
            targetAssignment = AppRouteAssignment(AppRouteMode.Direct),
            replaceOtherApps = true,
        )

        assertEquals(listOf("com.bank.app"), directResult.map { it.packageName })
        assertEquals(AppRouteAssignment(AppRouteMode.Direct), directResult.single().routeAssignment())
        assertTrue(directResult.single().manual)

        val bypassTunResult = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = existing,
            matchedPackages = setOf("com.bank.app"),
            targetAssignment = AppRouteAssignment(AppRouteMode.Bypass),
            replaceOtherApps = true,
        )

        assertEquals(listOf("com.bank.app"), bypassTunResult.map { it.packageName })
        assertEquals(AppRouteAssignment(AppRouteMode.Bypass), bypassTunResult.single().routeAssignment())
        assertTrue(bypassTunResult.single().manual)
    }

    @Test
    fun `buildImportedAppAssignments preserves other apps when bypassing matched apps only`() {
        val installed = listOf(
            InstalledAppRecord("com.bank.app", profileId = 0, uid = 10_001),
            InstalledAppRecord("org.telegram.messenger", profileId = 0, uid = 10_002),
        )
        val existingServer = AppRouteAssignment(AppRouteMode.Server, serverId = 7L)
            .toAppBypassEntity("org.telegram.messenger", 0, 10_002, manual = true)

        val result = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = listOf(existingServer),
            matchedPackages = setOf("com.bank.app"),
            targetAssignment = AppRouteAssignment(AppRouteMode.Direct),
            replaceOtherApps = false,
        )

        assertEquals(listOf("com.bank.app", "org.telegram.messenger"), result.map { it.packageName })
        assertEquals(AppRouteAssignment(AppRouteMode.Direct), result[0].routeAssignment())
        assertEquals(existingServer, result[1])
    }

    @Test
    fun `buildImportedAppAssignments is idempotent on repeated import`() {
        val installed = listOf(
            InstalledAppRecord("com.bank.app", profileId = 0, uid = 10_001),
            InstalledAppRecord("org.telegram.messenger", profileId = 0, uid = 10_002),
        )

        val first = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = emptyList(),
            matchedPackages = setOf("org.telegram.messenger"),
            targetAssignment = AppRouteAssignment(AppRouteMode.DefaultOutbound),
            replaceOtherApps = true,
        )
        val second = buildImportedAppAssignments(
            installedApps = installed,
            currentAssignments = first,
            matchedPackages = setOf("org.telegram.messenger"),
            targetAssignment = AppRouteAssignment(AppRouteMode.DefaultOutbound),
            replaceOtherApps = true,
        )

        assertEquals(first, second)
    }

    @Test
    fun `resolveImportTargetAssignment applies rootful server and bypass options and degrades safely in rootless mode`() {
        val serverOption = AppRouteOption(
            key = "server:42",
            title = AppRouteText.Raw("Server 42"),
            description = AppRouteText.Raw("example.com:443"),
            kind = AppRouteKind.SERVER,
            serverId = 42L,
        )
        val serverWithoutId = serverOption.copy(serverId = null)

        assertEquals(
            AppRouteAssignment(AppRouteMode.Server, serverId = 42L, alwaysProxied = true),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.Proxy,
                proxyOption = serverOption,
                alwaysProxied = true,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultSelected, alwaysProxied = true),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.Proxy,
                proxyOption = serverWithoutId,
                alwaysProxied = true,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultOutbound),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.Proxy,
                proxyOption = serverOption,
                alwaysProxied = true,
                useRootService = false,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultOutbound),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.Proxy,
                proxyOption = AppsViewModel.DEFAULT_ROUTE_OPTION,
                alwaysProxied = false,
                useRootService = true,
                defaultOutbound = XrayOutbound.Proxy,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultSelected),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.Proxy,
                proxyOption = AppsViewModel.DEFAULT_ROUTE_OPTION,
                alwaysProxied = false,
                useRootService = true,
                defaultOutbound = XrayOutbound.Direct,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.Direct),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.NotProxied,
                proxyOption = serverOption,
                alwaysProxied = true,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.Bypass),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.BypassTun,
                proxyOption = AppsViewModel.DEFAULT_ROUTE_OPTION,
                alwaysProxied = false,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.Direct),
            resolveImportTargetAssignment(
                action = AppClipboardImportAction.BypassTun,
                proxyOption = AppsViewModel.DEFAULT_ROUTE_OPTION,
                alwaysProxied = false,
                useRootService = false,
            ),
        )
    }

    private fun appItem(
        packageName: String,
        routeKind: AppRouteKind,
        alwaysProxied: Boolean = false,
        profileId: Int = 0,
    ): AppItem = AppItem(
        appKey = appKey(profileId, packageName),
        packageName = packageName,
        name = packageName,
        uid = profileId * 100_000 + 10_000,
        icon = null,
        systemApp = false,
        profileId = profileId,
        workProfile = profileId != 0,
        routeKey = routeKind.name,
        routeKind = routeKind,
        alwaysProxied = alwaysProxied,
        customRouted = routeKind != AppRouteKind.DEFAULT || alwaysProxied,
        routeTitle = AppRouteText.Raw(""),
        routeDescription = AppRouteText.Raw(""),
    )
}
