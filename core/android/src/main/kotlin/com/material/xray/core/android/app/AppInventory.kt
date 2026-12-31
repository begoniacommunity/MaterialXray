package com.material.xray.core.android.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.data.app.AppInventorySource
import com.material.xray.core.data.app.RoutableApp
import com.material.xray.core.data.app.RoutableAppSnapshot
import com.material.xray.core.model.appKey
import com.material.xray.core.model.isApplicationUid
import com.material.xray.core.model.profileIdForUid
import com.material.xray.core.model.uidForProfile
import com.material.xray.core.root.RootShell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

data class InstalledApp(
    val appKey: String,
    val packageName: String,
    val name: String,
    val uid: Int,
    val icon: Drawable?,
    val systemApp: Boolean,
    val profileId: Int,
    val workProfile: Boolean,
    val firstInstallTime: Long = 0,
)

data class AppInventorySnapshot(
    val apps: List<InstalledApp>,
    val profileIds: Set<Int>,
    val profileNames: Map<Int, String> = emptyMap(),
)

@Singleton(binds = [AppInventorySource::class])
class AppInventory(
    private val context: Context,
    private val log: LogBuffer,
    private val rootShell: RootShell,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AppInventorySource {
    suspend fun loadInstalledApps(): List<InstalledApp> = loadSnapshot().apps

    suspend fun loadSnapshot(): AppInventorySnapshot = loadSnapshot(includeUiMetadata = true)

    suspend fun loadSnapshotWithProgress(
        includeRootProfileNames: Boolean = false,
        onProgress: (processed: Int, total: Int) -> Unit,
    ): AppInventorySnapshot = loadSnapshot(
        includeUiMetadata = true,
        includeRootProfileNames = includeRootProfileNames,
        onProgress = onProgress,
    )

    override suspend fun loadRoutingSnapshot(): RoutableAppSnapshot = withContext(ioDispatcher) {
        val snapshot = loadSnapshot(includeUiMetadata = false)
        val portalPackages = resolveCaptivePortalLoginPackages(context.packageManager)
        val matchedPackages = mutableSetOf<String>()
        val portalUids = buildSet {
            snapshot.apps.forEach { app ->
                if (app.systemApp && app.packageName in portalPackages && app.uid > 0) {
                    add(app.uid)
                    matchedPackages += app.packageName
                }
            }
            (portalPackages - matchedPackages).forEach { packageName ->
                systemApplicationInfo(context.packageManager, packageName)?.uid?.takeIf { it > 0 }?.let(::add)
            }
        }
        RoutableAppSnapshot(
            apps = snapshot.apps.map { RoutableApp(packageName = it.packageName, profileId = it.profileId, uid = it.uid) },
            profileIds = snapshot.profileIds,
            captivePortalLoginUids = portalUids,
        )
    }

    override suspend fun captivePortalLoginPackages(): Set<String> = withContext(ioDispatcher) {
        resolveCaptivePortalLoginPackages(context.packageManager)
    }

    private fun resolveCaptivePortalLoginPackages(pm: PackageManager): Set<String> {
        val intent = Intent(ConnectivityManager.ACTION_CAPTIVE_PORTAL_SIGN_IN)
        val resolved = runCatching {
            @Suppress("DEPRECATION")
            val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong()),
                )
            } else {
                pm.queryIntentActivities(intent, PackageManager.MATCH_SYSTEM_ONLY)
            }
            activities.mapNotNull { it.activityInfo?.packageName?.takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
        val knownInstalled = KNOWN_CAPTIVE_PORTAL_LOGIN_PACKAGES.filter { systemApplicationInfo(pm, it) != null }
        return (resolved + knownInstalled).toSet()
    }

    private fun systemApplicationInfo(pm: PackageManager, packageName: String): ApplicationInfo? = runCatching {
        @Suppress("DEPRECATION")
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            pm.getApplicationInfo(packageName, 0)
        }
        info.takeIf { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
    }.getOrNull()

    private suspend fun loadSnapshot(
        includeUiMetadata: Boolean,
        includeRootProfileNames: Boolean = false,
        onProgress: ((processed: Int, total: Int) -> Unit)? = null,
    ): AppInventorySnapshot = withContext(ioDispatcher) {
        val pm = context.packageManager
        val currentProfileId = profileIdForUid(context.applicationInfo.uid)
        val profiles = userProfiles()
        val profileIds = (profiles.mapNotNull { it.identifierOrNull() } + currentProfileId).toSet()
        val profileNames = if (includeUiMetadata) {
            resolveProfileNames(
                pm = pm,
                profiles = profiles,
                currentProfileId = currentProfileId,
                includeRootProfileNames = includeRootProfileNames,
            )
        } else {
            emptyMap()
        }
        val appsByKey = linkedMapOf<String, InstalledApp>()
        val snapshotContext = currentCoroutineContext()

        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val personalApps = personalApplications(launcherApps).filter { info ->
            info.packageName != context.packageName && isApplicationUid(info.uid)
        }
        val profileActivities = if (launcherApps == null) {
            emptyList()
        } else {
            profiles
                .filter { it.identifierOrNull() != currentProfileId }
                .flatMap { profile ->
                    snapshotContext.ensureActive()
                    runCatching { launcherApps.getActivityList(null, profile) }
                        .getOrDefault(emptyList())
                        .filter { info ->
                            val profileId = profile.identifierOrNull() ?: profileIdForUid(info.applicationInfo.uid)
                            info.applicationInfo.packageName != context.packageName &&
                                isApplicationUid(uidForProfile(profileId, info.applicationInfo.uid))
                        }
                        .map { profile to it }
                }
                .distinctBy { (profile, activity) -> profile to activity.applicationInfo.packageName }
        }
        val total = personalApps.size + profileActivities.size
        var processed = 0
        onProgress?.invoke(processed, total)

        personalApps.forEach { info ->
            snapshotContext.ensureActive()
            val app = info.toInstalledApp(
                rawLabel = if (includeUiMetadata) info.loadLabel(pm) else info.packageName,
                icon = if (includeUiMetadata) runCatching { info.loadIcon(pm) }.getOrNull() else null,
                currentProfileId = currentProfileId,
                includeUiMetadata = includeUiMetadata,
            )
            appsByKey[app.appKey] = app
            onProgress?.invoke(++processed, total)
        }

        profileActivities.forEach { (profile, activity) ->
            snapshotContext.ensureActive()
            val info = activity.applicationInfo
            val app = info.toInstalledApp(
                rawLabel = if (includeUiMetadata) activity.label else info.packageName,
                icon = if (includeUiMetadata) runCatching { activity.getIcon(0) }.getOrNull() else null,
                userHandle = profile,
                firstInstallTime = if (includeUiMetadata) activity.firstInstallTime else 0L,
                currentProfileId = currentProfileId,
                includeUiMetadata = includeUiMetadata,
            )
            appsByKey.putIfAbsent(app.appKey, app)
            onProgress?.invoke(++processed, total)
        }

        AppInventorySnapshot(
            apps = appsByKey.values.sortedWith(
                compareBy<InstalledApp> { it.name.lowercase() }
                    .thenBy { it.profileId }
                    .thenBy { it.packageName },
            ),
            profileIds = profileIds,
            profileNames = profileNames,
        )
    }

    // Some vendor ROMs (Unisoc CTA builds) throw from getInstalledApplications. Connecting needs a
    // snapshot, so fall back to launcher apps, then to none: assignments keep their stored uids.
    private fun personalApplications(launcherApps: LauncherApps?): List<ApplicationInfo> = runCatching {
        context.packageManager.getInstalledApplications(0)
    }.recoverCatching { error ->
        log.append(LogSource.APP, "Installed app list unavailable, using launcher apps: $error")
        launcherApps?.getActivityList(null, Process.myUserHandle()).orEmpty()
            .map { it.applicationInfo }
            .distinctBy { it.packageName }
    }.getOrElse { error ->
        log.append(LogSource.APP, "Launcher app list unavailable: $error")
        emptyList()
    }

    private fun ApplicationInfo.toInstalledApp(
        rawLabel: CharSequence,
        icon: Drawable?,
        userHandle: UserHandle = Process.myUserHandle(),
        currentProfileId: Int,
        includeUiMetadata: Boolean,
        firstInstallTime: Long = if (includeUiMetadata) {
            runCatching { context.packageManager.getPackageInfo(packageName, 0).firstInstallTime }.getOrDefault(0L)
        } else {
            0L
        },
    ): InstalledApp {
        val profileId = userHandle.identifierOrNull() ?: profileIdForUid(uid)
        val profileUid = uidForProfile(profileId, uid)
        val workProfile = profileId != currentProfileId
        val label = if (includeUiMetadata) {
            rawLabel.toString().ifBlank { packageName }
        } else {
            packageName
        }
        val badgedIcon = if (includeUiMetadata) {
            icon?.let { context.packageManager.getUserBadgedIcon(it, userHandle) }
        } else {
            null
        }
        return InstalledApp(
            appKey = appKey(profileId, packageName),
            packageName = packageName,
            name = label,
            uid = profileUid,
            icon = badgedIcon,
            systemApp = flags and ApplicationInfo.FLAG_SYSTEM != 0,
            profileId = profileId,
            workProfile = workProfile,
            firstInstallTime = firstInstallTime,
        )
    }

    private suspend fun resolveProfileNames(
        pm: PackageManager,
        profiles: List<UserHandle>,
        currentProfileId: Int,
        includeRootProfileNames: Boolean,
    ): Map<Int, String> {
        val resolved = linkedMapOf<Int, String>()
        readCurrentUserName()
            ?.let { resolved[currentProfileId] = normalizeProfileDisplayName(it, workProfile = false) }

        profiles.forEach { handle ->
            val id = handle.identifierOrNull() ?: return@forEach
            if (id == currentProfileId) return@forEach
            val badged = runCatching { pm.getUserBadgedLabel(PROFILE_BADGE_SENTINEL, handle).toString() }.getOrNull()
            val extracted = badged?.let { extractBadgedProfileName(it, PROFILE_BADGE_SENTINEL) }
            if (extracted != null) {
                resolved[id] = normalizeProfileDisplayName(extracted, workProfile = true)
            }
        }

        if (includeRootProfileNames) {
            val result = runCatching { rootShell.execute("pm list users") }.getOrNull()
            if (result?.isSuccess == true) {
                parseSystemUserNames(result.output).forEach { (id, rawName) ->
                    resolved[id] = normalizeProfileDisplayName(rawName, workProfile = id != currentProfileId)
                }
            }
        }
        return resolved
    }

    @SuppressLint("MissingPermission")
    private fun readCurrentUserName(): String? {
        val userManager = context.getSystemService(UserManager::class.java)
        // UserManager.getUserName() is optional display metadata that may require privileged user
        // permissions; fall back cleanly to the localized profile label when unavailable.
        return runCatching { userManager?.userName?.trim()?.takeIf(String::isNotEmpty) }.getOrNull()
    }

    private fun userProfiles(): List<UserHandle> = runCatching {
        context.getSystemService(UserManager::class.java)?.userProfiles.orEmpty()
    }.getOrDefault(emptyList())
        .ifEmpty { listOf(Process.myUserHandle()) }

    private fun UserHandle.identifierOrNull(): Int? = runCatching {
        javaClass.getMethod("getIdentifier").invoke(this) as? Int
    }.getOrNull()

    private companion object {
        const val PROFILE_BADGE_SENTINEL = "__mxray_profile__"
        val KNOWN_CAPTIVE_PORTAL_LOGIN_PACKAGES = setOf(
            "com.google.android.captiveportallogin",
            "com.android.captiveportallogin",
        )
    }
}

private val USER_INFO_PATTERN = Regex("""UserInfo\{(\d+):(.+):[0-9a-fA-F]+\}""")
private val WORK_PROFILE_SUFFIX = Regex("""[\s\-–—]+(?:profile|профиль)$""", RegexOption.IGNORE_CASE)
private val COLLAPSE_WHITESPACE = Regex("""\s+""")

internal fun parseSystemUserNames(output: String): Map<Int, String> = buildMap {
    output.lineSequence().forEach { line ->
        val match = USER_INFO_PATTERN.find(line) ?: return@forEach
        val id = match.groupValues[1].toIntOrNull() ?: return@forEach
        val name = match.groupValues[2].trim()
        if (name.isNotEmpty()) put(id, name)
    }
}

internal fun extractBadgedProfileName(badged: String, sentinel: String): String? {
    if (badged == sentinel || !badged.contains(sentinel)) return null
    val cleaned = badged
        .replace(sentinel, " ")
        .trim { it.isWhitespace() || it in "()[]{}•-–—:" }
        .replace(COLLAPSE_WHITESPACE, " ")
    return cleaned.takeIf { it.isNotEmpty() }
}

internal fun normalizeProfileDisplayName(raw: String, workProfile: Boolean): String {
    val trimmed = raw.trim()
    if (!workProfile) return trimmed
    val stripped = WORK_PROFILE_SUFFIX.replace(trimmed, "").trim()
    return stripped.ifEmpty { trimmed }
}
