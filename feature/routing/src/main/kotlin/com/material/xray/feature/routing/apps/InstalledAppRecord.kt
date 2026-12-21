package com.material.xray.feature.routing.apps

import com.material.xray.core.database.entity.AppBypassEntity
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.toAppBypassEntity

internal data class InstalledAppRecord(
    val packageName: String,
    val profileId: Int,
    val uid: Int,
)

internal fun List<AppItem>.toInstalledRecords(): List<InstalledAppRecord> = map { app ->
    InstalledAppRecord(
        packageName = app.packageName,
        profileId = app.profileId,
        uid = app.uid,
    )
}

internal fun buildBypassAllAssignments(
    installedApps: List<InstalledAppRecord>,
): List<AppBypassEntity> = installedApps
    .distinctBy { it.profileId to it.packageName }
    .map { app ->
        AppRouteAssignment(AppRouteMode.Direct).toAppBypassEntity(
            packageName = app.packageName,
            profileId = app.profileId,
            uid = app.uid,
            manual = true,
        )
    }
    .sortedWith(compareBy(AppBypassEntity::profileId, AppBypassEntity::packageName))
