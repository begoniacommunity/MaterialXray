package com.material.xray.core.connection

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.data.app.AppInventorySource
import com.material.xray.core.data.app.RoutableApp
import com.material.xray.core.data.app.RoutableAppSnapshot
import com.material.xray.core.data.repository.ServerRepository
import com.material.xray.core.database.dao.AppBypassDao
import com.material.xray.core.database.dao.ServerDao
import com.material.xray.core.database.entity.AppBypassEntity
import com.material.xray.core.database.entity.ServerEntity
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.xray.ServerAddressResolver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutingPlannerTest {

    @Test
    fun `build creates direct default-selected and server-specific routes`() = runTest {
        val defaultServer = server("Default", "198.51.100.1")
        val serverSpecificConfig = server("Server route", "203.0.113.7")
        val serverRepository = ServerRepository(
            FakeServerDao(serverEntity(SERVER_ID, serverSpecificConfig)),
        )
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(
                    assignment("direct.app", uid = 11001, excluded = true),
                    assignment("default.selected", uid = 11002, excluded = false, routeMode = "default_selected"),
                    assignment("server.specific", uid = 11003, excluded = false, serverId = SERVER_ID),
                    assignment("default.outbound", uid = 11004, excluded = false, routeMode = "default_outbound"),
                    assignment("direct.mode", uid = 11006, excluded = false, routeMode = "direct"),
                    assignment("block.mode", uid = 11007, excluded = false, routeMode = "block"),
                    assignment("default.server", uid = 11008, excluded = false, serverId = SERVER_ID, routeMode = "default_outbound"),
                    assignment("system.daemon", uid = 1000, excluded = false, routeMode = "block"),
                ),
            ),
            serverRepository = serverRepository,
            appInventory = FakeAppInventory(
                apps = listOf(
                    app("direct.app", uid = 12001),
                    app("default.selected", uid = 12002),
                    app("server.specific", uid = 12003),
                    app("default.outbound", uid = 12004),
                    app("unassigned.app", uid = 12005),
                    app("direct.mode", uid = 12006),
                    app("block.mode", uid = 12007),
                    app("default.server", uid = 12008),
                    app("system.daemon", uid = 1000),
                ),
            ),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            defaultProxyServer = defaultServer,
        )

        assertEquals(setOf(12001, 12006), plan.directUids)
        assertEquals(setOf(12007), plan.blockedUids)
        assertEquals(
            listOf(Long.MIN_VALUE, SERVER_ID, AppRoutingPlanner.DEFAULT_OUTBOUND_SERVER_ROUTE_OFFSET + SERVER_ID),
            plan.proxyServerIds,
        )
        assertEquals(
            listOf(
                TunManager.AppTunRoute(index = 1, routeTable = 110, uids = setOf(12002)),
                TunManager.AppTunRoute(index = 2, routeTable = 111, uids = setOf(12003)),
                TunManager.AppTunRoute(index = 3, routeTable = 112, uids = setOf(12008)),
            ),
            plan.tunRoutes,
        )
        assertEquals(setOf(0), plan.routeProfileIds)

        val defaultRoute = plan.proxyRoutes.single { it.inboundTag == "app-in-default-selected" }
        assertEquals(1, defaultRoute.routeIndex)
        assertEquals("proxy", defaultRoute.outboundTag)
        assertEquals(defaultServer, defaultRoute.server)
        assertTrue(defaultRoute.applyRoutingRules)

        val serverRoute = plan.proxyRoutes.single { it.inboundTag == "app-in-$SERVER_ID" }
        assertEquals(2, serverRoute.routeIndex)
        assertEquals("app-proxy-$SERVER_ID", serverRoute.outboundTag)
        assertEquals(serverSpecificConfig, serverRoute.server)
        assertTrue(serverRoute.applyRoutingRules)

        val defaultServerRoute = plan.proxyRoutes.single { it.inboundTag == "app-in-default-$SERVER_ID" }
        assertEquals(3, defaultServerRoute.routeIndex)
        assertEquals("app-proxy-default-$SERVER_ID", defaultServerRoute.outboundTag)
        assertEquals(serverSpecificConfig, defaultServerRoute.server)
        assertTrue(defaultServerRoute.applyRoutingRules)
        assertTrue(defaultServerRoute.inheritDefaultFallback)
    }

    @Test
    fun `build folds default-selected apps into the base route when requested`() = runTest {
        val serverSpecificConfig = server("Server route", "203.0.113.7")
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(
                    assignment("default.selected", uid = 11001, excluded = false, routeMode = "default_selected"),
                    assignment("server.specific", uid = 11002, excluded = false, serverId = SERVER_ID),
                ),
            ),
            serverRepository = ServerRepository(
                FakeServerDao(serverEntity(SERVER_ID, serverSpecificConfig)),
            ),
            appInventory = FakeAppInventory(
                apps = listOf(
                    app("default.selected", uid = 12001),
                    app("server.specific", uid = 12002),
                    app("unassigned", uid = 12003),
                ),
            ),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            includeDefaultSelectedRoute = false,
        )

        assertEquals(listOf(SERVER_ID), plan.proxyServerIds)
        assertEquals(
            listOf(TunManager.AppTunRoute(index = 1, routeTable = 110, uids = setOf(12002))),
            plan.tunRoutes,
        )
        assertEquals(listOf("app-in-$SERVER_ID"), plan.proxyRoutes.map { it.inboundTag })
    }

    @Test
    fun `always proxied apps keep a dedicated proxy route when default apps use the base route`() = runTest {
        val defaultServer = server("Default", "198.51.100.1")
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(assignment("always.app", uid = 11001, excluded = false, routeMode = "default_selected", alwaysProxied = true)),
            ),
            serverRepository = ServerRepository(FakeServerDao()),
            appInventory = FakeAppInventory(apps = listOf(app("always.app", uid = 12001), app("regular.app", uid = 12002))),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            includeDefaultSelectedRoute = false,
            defaultProxyServer = defaultServer,
        )

        assertEquals(listOf(Long.MIN_VALUE + 1), plan.proxyServerIds)
        assertEquals(setOf(12001), plan.tunRoutes.single().uids)
        assertEquals("app-in-always-proxied", plan.proxyRoutes.single().inboundTag)
        assertEquals("proxy", plan.proxyRoutes.single().outboundTag)
        assertEquals(defaultServer, plan.proxyRoutes.single().server)
        assertTrue(!plan.proxyRoutes.single().applyRoutingRules)
    }

    @Test
    fun `specific server keeps separate rule-following and forced proxy groups`() = runTest {
        val serverConfig = server("Specific", "203.0.113.7")
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(
                    assignment("regular.app", uid = 11001, excluded = false, serverId = SERVER_ID),
                    assignment("forced.app", uid = 11002, excluded = false, serverId = SERVER_ID, alwaysProxied = true),
                ),
            ),
            serverRepository = ServerRepository(FakeServerDao(serverEntity(SERVER_ID, serverConfig))),
            appInventory = FakeAppInventory(apps = listOf(app("regular.app", 12001), app("forced.app", 12002))),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(BASE_TABLE, includeProxyRoutes = true, defaultProxyServer = serverConfig)

        assertEquals(listOf(SERVER_ID, -SERVER_ID), plan.proxyServerIds)
        assertEquals(setOf(12001), plan.tunRoutes[0].uids)
        assertEquals(setOf(12002), plan.tunRoutes[1].uids)
        assertTrue(plan.proxyRoutes[0].applyRoutingRules)
        assertTrue(!plan.proxyRoutes[1].applyRoutingRules)
        assertEquals("app-in-forced-$SERVER_ID", plan.proxyRoutes[1].inboundTag)
    }

    @Test
    fun `build omits proxy route configs when only live routing update is needed`() = runTest {
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(
                    assignment("server.specific", uid = 11003, excluded = false, serverId = SERVER_ID),
                ),
            ),
            serverRepository = ServerRepository(FakeServerDao()),
            appInventory = FakeAppInventory(apps = listOf(app("server.specific", uid = 12003))),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = false,
        )

        assertEquals(listOf(SERVER_ID), plan.proxyServerIds)
        assertEquals(
            listOf(TunManager.AppTunRoute(index = 1, routeTable = 110, uids = setOf(12003))),
            plan.tunRoutes,
        )
        assertTrue(plan.proxyRoutes.isEmpty())
    }

    @Test
    fun `missing server route does not consume proxy route cap`() = runTest {
        val validServerIds = 2L..65L
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(assignment("missing.server", uid = 11001, excluded = false, serverId = 1L)) +
                    validServerIds.map { id ->
                        assignment("server.$id", uid = 11000 + id.toInt(), excluded = false, serverId = id)
                    },
            ),
            serverRepository = ServerRepository(
                FakeServerDao(
                    servers = validServerIds.map { id -> serverEntity(id, server("Server $id", "203.0.113.$id")) },
                ),
            ),
            appInventory = FakeAppInventory(
                apps = listOf(app("missing.server", uid = 11001)) +
                    validServerIds.map { id -> app("server.$id", uid = 11000 + id.toInt()) },
            ),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
        )

        assertEquals(validServerIds.toList(), plan.proxyServerIds)
        assertEquals(64, plan.tunRoutes.size)
        assertEquals(64, plan.proxyRoutes.size)
    }

    @Test
    fun `default selected route occupies one proxy route cap slot`() = runTest {
        val serverIds = 1L..64L
        val defaultServer = server("Default", "198.51.100.1")
        val planner = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(assignment("default.selected", uid = 11001, excluded = false, routeMode = "default_selected")) +
                    serverIds.map { id ->
                        assignment("server.$id", uid = 12000 + id.toInt(), excluded = false, serverId = id)
                    },
            ),
            serverRepository = ServerRepository(
                FakeServerDao(
                    servers = serverIds.map { id -> serverEntity(id, server("Server $id", "203.0.113.$id")) },
                ),
            ),
            appInventory = FakeAppInventory(
                apps = listOf(app("default.selected", uid = 11001)) +
                    serverIds.map { id -> app("server.$id", uid = 12000 + id.toInt()) },
            ),
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
        )

        val plan = planner.build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            defaultProxyServer = defaultServer,
        )

        assertEquals(listOf(Long.MIN_VALUE) + (1L..63L).toList(), plan.proxyServerIds)
        assertEquals(64, plan.tunRoutes.size)
        assertEquals(64, plan.proxyRoutes.size)
        assertTrue(plan.proxyRoutes.none { it.inboundTag == "app-in-64" })
    }

    @Test
    fun `captive portal login app bypasses tunnel unless disabled or explicitly routed`() = runTest {
        val defaultServer = server("Default", "198.51.100.1")
        val inventory = FakeAppInventory(
            apps = listOf(
                app("com.google.android.captiveportallogin", uid = 10_050),
                app("ordinary.app", uid = 10_051),
            ),
            captivePortalLoginUids = setOf(10_050),
        )

        val enabledPlan = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(emptyList()),
            serverRepository = ServerRepository(FakeServerDao()),
            appInventory = inventory,
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
            bypassCaptivePortal = { true },
        ).build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            defaultProxyServer = defaultServer,
        )
        assertEquals(setOf(10_050), enabledPlan.directUids)
        assertTrue(enabledPlan.tunRoutes.isEmpty())

        val disabledPlan = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(emptyList()),
            serverRepository = ServerRepository(FakeServerDao()),
            appInventory = inventory,
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
            bypassCaptivePortal = { false },
        ).build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            defaultProxyServer = defaultServer,
        )
        assertEquals(emptySet<Int>(), disabledPlan.directUids)
        assertTrue(disabledPlan.tunRoutes.isEmpty())

        val explicitOverridePlan = AppRoutingPlanner(
            appBypassDao = FakeAppBypassDao(
                listOf(
                    assignment(
                        "com.google.android.captiveportallogin",
                        uid = 10_050,
                        excluded = false,
                        routeMode = "default_selected",
                    ),
                ),
            ),
            serverRepository = ServerRepository(FakeServerDao()),
            appInventory = inventory,
            serverAddressResolver = ServerAddressResolver(),
            log = LogBuffer(),
            bypassCaptivePortal = { true },
        ).build(
            baseRouteTable = BASE_TABLE,
            includeProxyRoutes = true,
            defaultProxyServer = defaultServer,
        )
        assertEquals(emptySet<Int>(), explicitOverridePlan.directUids)
        assertEquals(setOf(10_050), explicitOverridePlan.tunRoutes.single().uids)
    }

    private class FakeAppBypassDao(
        private val assignments: List<AppBypassEntity>,
    ) : AppBypassDao {
        override fun observeAll(): Flow<List<AppBypassEntity>> = flowOf(assignments)
        override suspend fun getAll(): List<AppBypassEntity> = assignments
        override suspend fun upsert(entity: AppBypassEntity) = Unit
        override suspend fun updateServerId(oldServerId: Long, newServerId: Long) = Unit
        override suspend fun delete(profileId: Int, packageName: String) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun insertAll(entities: List<AppBypassEntity>) = Unit
    }

    private class FakeServerDao(
        server: ServerEntity? = null,
        private val servers: List<ServerEntity> = server?.let(::listOf).orEmpty(),
    ) : ServerDao {
        override fun observeAll(): Flow<List<ServerEntity>> = flowOf(servers)
        override fun observeBySubscription(subId: Long): Flow<List<ServerEntity>> = observeAll()
        override suspend fun getBySubscription(subId: Long): List<ServerEntity> = servers
        override suspend fun getById(id: Long): ServerEntity? = servers.firstOrNull { it.id == id }
        override fun observeById(id: Long): Flow<ServerEntity?> = flowOf(servers.firstOrNull { it.id == id })
        override suspend fun getAll(): List<ServerEntity> = servers
        override suspend fun insertAll(servers: List<ServerEntity>): List<Long> = servers.map { it.id }
        override suspend fun deleteBySubscription(subId: Long) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun getMaxSortOrder(subId: Long): Int? = null
        override suspend fun moveToSubscription(id: Long, subId: Long, sortOrder: Int) = Unit
        override suspend fun rename(id: Long, name: String, configJson: String) = Unit
        override suspend fun updateLatency(id: Long, latency: Int) = Unit
        override suspend fun updateEditedConfig(
            id: Long,
            name: String,
            protocol: String,
            address: String,
            port: Int,
            configJson: String,
        ) = Unit
        override suspend fun updateGuarded(id: Long, guarded: Boolean) = Unit
        override suspend fun updateSortOrder(id: Long, sortOrder: Int) = Unit
        override suspend fun deleteAll() = Unit
    }

    private class FakeAppInventory(
        private val apps: List<RoutableApp>,
        private val captivePortalLoginUids: Set<Int> = emptySet(),
    ) : AppInventorySource {
        override suspend fun loadRoutingSnapshot(): RoutableAppSnapshot = RoutableAppSnapshot(
            apps = apps,
            profileIds = setOf(0),
            captivePortalLoginUids = captivePortalLoginUids,
        )
    }

    private companion object {
        const val BASE_TABLE = 100
        const val SERVER_ID = 7L

        fun assignment(
            packageName: String,
            uid: Int,
            excluded: Boolean,
            serverId: Long? = null,
            routeMode: String? = null,
            alwaysProxied: Boolean = false,
        ) = AppBypassEntity(
            packageName = packageName,
            uid = uid,
            excluded = excluded,
            serverId = serverId,
            routeMode = routeMode,
            alwaysProxied = alwaysProxied,
        )

        fun app(packageName: String, uid: Int) = RoutableApp(packageName = packageName, profileId = 0, uid = uid)

        fun server(name: String, address: String) = ServerConfig(
            protocol = Protocol.VLESS,
            name = name,
            address = address,
            port = 443,
            password = "uuid",
            transport = ServerConfig.Transport(type = "tcp"),
            security = ServerConfig.Security(type = "none"),
        )

        fun serverEntity(id: Long, config: ServerConfig) = ServerEntity(
            id = id,
            subscriptionId = 1,
            name = config.name,
            protocol = config.protocol.name,
            address = config.address,
            port = config.port,
            configJson = Json.encodeToString(config),
        )
    }
}
