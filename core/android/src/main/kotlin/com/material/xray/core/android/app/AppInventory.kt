package com.material.xray.core.android.app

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
import com.material.xray.core.model.profileIdForUid
import com.material.xray.core.model.uidForProfile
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
)

@Singleton(binds = [AppInventorySource::class])
class AppInventory(
    private val context: Context,
    private val log: LogBuffer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AppInventorySource {
    suspend fun loadInstalledApps(): List<InstalledApp> = loadSnapshot().apps

    suspend fun loadSnapshot(): AppInventorySnapshot = loadSnapshot(includeUiMetadata = true)

    suspend fun loadSnapshotWithProgress(onProgress: (processed: Int, total: Int) -> Unit): AppInventorySnapshot = loadSnapshot(includeUiMetadata = true, onProgress = onProgress)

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
        onProgress: ((processed: Int, total: Int) -> Unit)? = null,
    ): AppInventorySnapshot = withContext(ioDispatcher) {
        val pm = context.packageManager
        val currentProfileId = profileIdForUid(context.applicationInfo.uid)
        val profiles = userProfiles()
        val profileIds = (profiles.mapNotNull { it.identifierOrNull() } + currentProfileId).toSet()
        val appsByKey = linkedMapOf<String, InstalledApp>()
        val snapshotContext = currentCoroutineContext()

        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val personalApps = personalApplications(launcherApps).filterNot { it.packageName == context.packageName }
        val profileActivities = if (launcherApps == null) {
            emptyList()
        } else {
            profiles
                .filter { it.identifierOrNull() != currentProfileId }
                .flatMap { profile ->
                    snapshotContext.ensureActive()
                    runCatching { launcherApps.getActivityList(null, profile) }
                        .getOrDefault(emptyList())
                        .filterNot { it.applicationInfo.packageName == context.packageName }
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
            context.packageManager.getUserBadgedLabel(rawLabel, userHandle).toString()
                .ifBlank { packageName }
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

    private fun userProfiles(): List<UserHandle> = runCatching {
        context.getSystemService(UserManager::class.java)?.userProfiles.orEmpty()
    }.getOrDefault(emptyList())
        .ifEmpty { listOf(Process.myUserHandle()) }

    private fun UserHandle.identifierOrNull(): Int? = runCatching {
        javaClass.getMethod("getIdentifier").invoke(this) as? Int
    }.getOrNull()

    private companion object {
        val KNOWN_CAPTIVE_PORTAL_LOGIN_PACKAGES = setOf(
            "com.google.android.captiveportallogin",
            "com.android.captiveportallogin",
        )
    }
}
