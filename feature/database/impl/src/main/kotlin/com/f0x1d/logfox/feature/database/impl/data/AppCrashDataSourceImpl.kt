package com.f0x1d.logfox.feature.database.impl.data

import com.f0x1d.logfox.feature.database.api.data.AppCrashDataSource
import com.f0x1d.logfox.feature.database.api.entity.AppCrashEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashFilterEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashGroupEntity
import com.f0x1d.logfox.feature.database.api.entity.AppCrashPageEntity
import com.f0x1d.logfox.feature.database.impl.data.dao.AppCrashDao
import com.f0x1d.logfox.feature.database.impl.mapper.toData
import com.f0x1d.logfox.feature.database.impl.mapper.toRoom
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

internal class AppCrashDataSourceImpl @Inject constructor(
    private val dao: AppCrashDao,
) : AppCrashDataSource {

    override fun getAllAsFlow(deleted: Boolean): Flow<List<AppCrashEntity>> =
        dao.getAllAsFlow(deleted).map { list -> list.map { it.toData() } }

    override fun searchWindowAsFlow(
        query: String,
        limit: Int,
        deleted: Boolean,
    ): Flow<List<AppCrashEntity>> =
        dao.searchWindowAsFlow(query = query, limit = limit.coerceAtLeast(1), deleted = deleted)
            .map { list -> list.map { it.toData() } }

    override fun getAllByPackageAsFlow(packageName: String, deleted: Boolean): Flow<List<AppCrashEntity>> =
        dao.getAllByPackageAsFlow(packageName, deleted).map { list -> list.map { it.toData() } }

    override fun getByPackageWindowAsFlow(
        packageName: String,
        limit: Int,
        deleted: Boolean,
    ): Flow<List<AppCrashEntity>> =
        dao.getByPackageWindowAsFlow(
            packageName = packageName,
            limit = limit.coerceAtLeast(1),
            deleted = deleted,
        ).map { list -> list.map { it.toData() } }

    override fun getGroupsAsFlow(deleted: Boolean): Flow<List<AppCrashGroupEntity>> =
        dao.getGroupsAsFlow(deleted).map { rows -> rows.map { AppCrashGroupEntity(it.crash.toData(), it.crashCount) } }

    override fun getGroupsWindowAsFlow(limit: Int, deleted: Boolean): Flow<List<AppCrashGroupEntity>> =
        dao.getGroupsWindowAsFlow(limit = limit.coerceAtLeast(1), deleted = deleted)
            .map { rows -> rows.map { AppCrashGroupEntity(it.crash.toData(), it.crashCount) } }

    override suspend fun getFilteredPage(
        filter: AppCrashFilterEntity,
        limit: Int,
        offset: Int,
        oldestFirst: Boolean,
    ): AppCrashPageEntity {
        val wanted = limit.coerceAtLeast(1)

        // One row more than asked for: a row past the page is what "has more" means, so no
        // COUNT(*) has to run to know whether the list can grow
        val rows = if (oldestFirst) {
            dao.getFilteredPageOldest(
                packageQuery = filter.packageQuery,
                crashType = filter.crashType?.ordinal,
                since = filter.since,
                until = filter.until,
                limit = wanted + 1,
                offset = offset.coerceAtLeast(0),
            )
        } else {
            dao.getFilteredPageNewest(
                packageQuery = filter.packageQuery,
                crashType = filter.crashType?.ordinal,
                since = filter.since,
                until = filter.until,
                limit = wanted + 1,
                offset = offset.coerceAtLeast(0),
            )
        }

        val hasMore = rows.size > wanted

        return AppCrashPageEntity(
            crashes = (if (hasMore) rows.take(wanted) else rows).map { it.toData() },
            hasMore = hasMore,
        )
    }

    override suspend fun countFiltered(filter: AppCrashFilterEntity): Int = dao.countFiltered(
        packageQuery = filter.packageQuery,
        crashType = filter.crashType?.ordinal,
        since = filter.since,
        until = filter.until,
    )

    override suspend fun getAll(deleted: Boolean): List<AppCrashEntity> =
        dao.getAll(deleted).map { it.toData() }

    override fun getByIdAsFlow(id: Long): Flow<AppCrashEntity?> =
        dao.getByIdAsFlow(id).map { it?.toData() }

    override suspend fun getById(id: Long): AppCrashEntity? = dao.getById(id)?.toData()

    override suspend fun getAllByPackageName(packageName: String): List<AppCrashEntity> =
        dao.getAllByPackageName(packageName).map { it.toData() }

    override suspend fun getAllByDateAndTime(dateAndTime: Long, packageName: String): List<AppCrashEntity> =
        dao.getAllByDateAndTime(dateAndTime, packageName).map { it.toData() }

    override suspend fun insert(appCrash: AppCrashEntity): Long = dao.insert(appCrash.toRoom())

    override suspend fun update(appCrash: AppCrashEntity) = dao.update(appCrash.toRoom())

    override suspend fun delete(appCrash: AppCrashEntity) = dao.delete(appCrash.toRoom())

    override suspend fun markDeleted(id: Long, time: Long) = dao.markDeleted(id, time)

    override suspend fun deleteByPackageName(packageName: String, time: Long) =
        dao.deleteByPackageName(packageName, time)

    override suspend fun deleteAll(time: Long) = dao.deleteAll(time)

    override suspend fun existsByDateAndTime(dateAndTime: Long, packageName: String): Boolean =
        dao.existsByDateAndTime(dateAndTime, packageName)

    override suspend fun clearIfNeeded() = dao.clearIfNeeded()
}
