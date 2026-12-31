package com.material.xray.core.database.entity

import androidx.room.Entity

@Entity(tableName = "app_bypass", primaryKeys = ["profileId", "packageName"])
data class AppBypassEntity(
    val packageName: String,
    val profileId: Int = 0,
    val uid: Int,
    val excluded: Boolean = true,
    val serverId: Long? = null,
    val manual: Boolean = true,
    val routeMode: String? = null,
    val alwaysProxied: Boolean = false,
)

enum class AppRouteMode(val persistedValue: String?) {
    DefaultSelected("default_selected"),
    DefaultOutbound("default_outbound"),
    AlwaysProxied("always_proxied"),
    Direct("direct"),
    Block("block"),
    Bypass("bypass"),
    Server("server"),
}

data class AppRouteAssignment(
    val mode: AppRouteMode,
    val serverId: Long? = null,
    val alwaysProxied: Boolean = false,
)

fun AppBypassEntity.routeAssignment(): AppRouteAssignment = when {
    excluded || routeMode == AppRouteMode.Bypass.persistedValue -> {
        AppRouteAssignment(AppRouteMode.Bypass)
    }

    routeMode == AppRouteMode.Direct.persistedValue -> {
        AppRouteAssignment(AppRouteMode.Direct)
    }

    routeMode == AppRouteMode.Block.persistedValue -> {
        AppRouteAssignment(AppRouteMode.Block)
    }

    routeMode == AppRouteMode.DefaultOutbound.persistedValue -> {
        AppRouteAssignment(AppRouteMode.DefaultOutbound, serverId = serverId)
    }

    routeMode == AppRouteMode.AlwaysProxied.persistedValue -> {
        AppRouteAssignment(AppRouteMode.DefaultSelected, alwaysProxied = true)
    }

    serverId != null -> {
        AppRouteAssignment(AppRouteMode.Server, serverId, alwaysProxied)
    }

    else -> {
        AppRouteAssignment(AppRouteMode.DefaultSelected, alwaysProxied = alwaysProxied)
    }
}

fun AppRouteAssignment.toAppBypassEntity(
    packageName: String,
    profileId: Int,
    uid: Int,
    manual: Boolean,
): AppBypassEntity = AppBypassEntity(
    packageName = packageName,
    profileId = profileId,
    uid = uid,
    excluded = mode == AppRouteMode.Bypass,
    serverId = serverId.takeIf { mode == AppRouteMode.Server || mode == AppRouteMode.DefaultOutbound },
    manual = manual,
    routeMode = if (mode == AppRouteMode.AlwaysProxied) AppRouteMode.DefaultSelected.persistedValue else mode.persistedValue,
    alwaysProxied = (alwaysProxied || mode == AppRouteMode.AlwaysProxied) &&
        (mode == AppRouteMode.DefaultSelected || mode == AppRouteMode.Server || mode == AppRouteMode.AlwaysProxied),
)
