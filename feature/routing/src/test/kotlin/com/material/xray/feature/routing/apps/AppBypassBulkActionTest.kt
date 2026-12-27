package com.material.xray.feature.routing.apps

import com.material.xray.core.data.app.AppInventorySource
import com.material.xray.core.data.app.RoutableAppSnapshot
import com.material.xray.core.data.repository.SubscriptionAppRoutingRepository
import com.material.xray.core.database.dao.AppBypassDao
import com.material.xray.core.database.dao.SubscriptionDao
import com.material.xray.core.database.entity.AppBypassEntity
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.SubscriptionEntity
import com.material.xray.core.database.entity.routeAssignment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBypassBulkActionTest {

    @Test
    fun `buildBypassAllAssignments marks all profiles direct and manual in sorted order`() {
        val assignments = buildBypassAllAssignments(
            listOf(
                InstalledAppRecord(packageName = "org.telegram.messenger", profileId = 10, uid = 1_010_005),
                InstalledAppRecord(packageName = "com.whatsapp", profileId = 0, uid = 10_002),
                InstalledAppRecord(packageName = "com.anthropic.claude", profileId = 0, uid = 10_001),
                InstalledAppRecord(packageName = "com.anthropic.claude", profileId = 0, uid = 10_001),
            ),
        )

        assertEquals(
            listOf(
                0 to "com.anthropic.claude",
                0 to "com.whatsapp",
                10 to "org.telegram.messenger",
            ),
            assignments.map { it.profileId to it.packageName },
        )
        assertTrue(assignments.all { it.manual })
        assertTrue(assignments.all { it.routeAssignment().mode == AppRouteMode.Direct })
        assertTrue(assignments.none { it.excluded })
    }

    @Test
    fun `bypass all routes survive clearing provider app routing`() = runTest {
        val dao = InMemoryAppBypassDao(
            buildBypassAllAssignments(
                listOf(
                    InstalledAppRecord(packageName = "com.whatsapp", profileId = 0, uid = 10_002),
                    InstalledAppRecord(packageName = "org.telegram.messenger", profileId = 0, uid = 10_003),
                ),
            ),
        )
        val repository = SubscriptionAppRoutingRepository(
            appBypassDao = dao,
            subscriptionDao = NoopSubscriptionDao(),
            appInventory = EmptyAppInventorySource(),
        )

        val changed = repository.clear()

        assertFalse(changed)
        assertEquals(
            listOf("com.whatsapp", "org.telegram.messenger"),
            dao.getAll().map { it.packageName },
        )
        assertTrue(dao.getAll().all { it.routeAssignment().mode == AppRouteMode.Direct && it.manual })
    }

    private class InMemoryAppBypassDao(
        initial: List<AppBypassEntity> = emptyList(),
    ) : AppBypassDao {
        private val rows = MutableStateFlow(initial)

        override fun observeAll(): Flow<List<AppBypassEntity>> = rows

        override suspend fun getAll(): List<AppBypassEntity> = rows.value

        override suspend fun upsert(entity: AppBypassEntity) {
            rows.value = rows.value
                .filterNot { it.profileId == entity.profileId && it.packageName == entity.packageName }
                .plus(entity)
                .sortedWith(compareBy(AppBypassEntity::profileId, AppBypassEntity::packageName))
        }

        override suspend fun updateServerId(oldServerId: Long, newServerId: Long) = Unit

        override suspend fun delete(profileId: Int, packageName: String) {
            rows.value = rows.value.filterNot { it.profileId == profileId && it.packageName == packageName }
        }

        override suspend fun deleteAll() {
            rows.value = emptyList()
        }

        override suspend fun insertAll(entities: List<AppBypassEntity>) {
            rows.value = entities.toList()
        }
    }

    private class NoopSubscriptionDao : SubscriptionDao {
        override fun observeAll(): Flow<List<SubscriptionEntity>> = flowOf(emptyList())
        override suspend fun getAll(): List<SubscriptionEntity> = emptyList()
        override suspend fun getById(id: Long): SubscriptionEntity? = null
        override suspend fun getLocal(): SubscriptionEntity? = null
        override fun observeRequiresHardwareIdForServer(serverId: Long): Flow<Boolean?> = flowOf(null)
        override fun observeUseProfileDnsOverrideForServer(serverId: Long): Flow<Boolean?> = flowOf(null)
        override suspend fun setUseProfileDnsOverrideForServer(serverId: Long, value: Boolean?) = Unit
        override suspend fun insert(sub: SubscriptionEntity): Long = 0L
        override suspend fun getMaxSortOrder(): Int? = null
        override suspend fun update(sub: SubscriptionEntity) = Unit
        override suspend fun updateAutoUpdateInterval(id: Long, intervalHours: Int) = Unit
        override suspend fun updateAutoUpdateIntervalSeconds(id: Long, hours: Int, seconds: Int) = Unit
        override suspend fun recordAutoRefreshFailure(id: Long, failedAt: Long) = Unit
        override suspend fun updateDescriptionHidden(id: Long, hidden: Boolean) = Unit
        override suspend fun updateSortOrder(id: Long, sortOrder: Int) = Unit
        override suspend fun delete(sub: SubscriptionEntity) = Unit
        override suspend fun deleteAll() = Unit
    }

    private class EmptyAppInventorySource : AppInventorySource {
        override suspend fun loadRoutingSnapshot(): RoutableAppSnapshot = RoutableAppSnapshot(
            apps = emptyList(),
            profileIds = setOf(0),
        )
    }
}
