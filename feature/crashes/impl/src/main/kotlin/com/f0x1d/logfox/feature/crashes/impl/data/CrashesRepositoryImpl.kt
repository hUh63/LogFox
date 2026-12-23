package com.f0x1d.logfox.feature.crashes.impl.data

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.crashes.api.data.CrashesRepository
import com.f0x1d.logfox.feature.crashes.api.model.AppCrash
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesCount
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesGroupsWindow
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQuery
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesQueryResult
import com.f0x1d.logfox.feature.crashes.api.model.AppCrashesWindow
import com.f0x1d.logfox.feature.crashes.impl.mapper.toDomainModel
import com.f0x1d.logfox.feature.crashes.impl.mapper.toEntity
import com.f0x1d.logfox.feature.crashes.impl.mapper.toEntityCrashType
import com.f0x1d.logfox.feature.database.api.data.AppCrashDataSource
import com.f0x1d.logfox.feature.database.api.entity.AppCrashFilterEntity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal class CrashesRepositoryImpl @Inject constructor(
    private val notificationsLocalDataSource: CrashesNotificationsLocalDataSource,
    private val appCrashDataSource: AppCrashDataSource,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : CrashesRepository {

    override fun getAllAsFlow(): Flow<List<AppCrash>> = appCrashDataSource.getAllAsFlow()
        .map { list -> list.map { it.toDomainModel() } }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)

    override fun getAllByPackageAsFlow(packageName: String): Flow<List<AppCrash>> =
        appCrashDataSource.getAllByPackageAsFlow(packageName)
        .map { list -> list.map { it.toDomainModel() } }
        .distinctUntilChanged()
        .flowOn(ioDispatcher)

    /**
     * Windowed read of one package's crashes.
     *
     * Same contract as [getGroupsWindowAsFlow]: one row more than asked for is what turns
     * `LIMIT` into "page + has more", so the per-app screen never counts the package's crashes
     * to find out whether the list can grow. No `distinctUntilChanged` on purpose - an emission
     * is what clears the screen's "loading more" flag.
     */
    override fun getByPackageWindowAsFlow(packageName: String, limit: Int): Flow<AppCrashesWindow> {
        val wanted = limit.coerceAtLeast(1)

        return appCrashDataSource.getByPackageWindowAsFlow(packageName = packageName, limit = wanted + 1)
            .map { rows ->
                val hasMore = rows.size > wanted

                AppCrashesWindow(
                    // A window snapshot is never merged with an older one: every emission is
                    // one query over a primary key, so the same crash cannot appear twice
                    crashes = (if (hasMore) rows.take(wanted) else rows)
                        .distinctBy { row -> row.id }
                        .map { it.toDomainModel() },
                    hasMore = hasMore,
                )
            }
            .flowOn(ioDispatcher)
    }

    override fun getGroupsAsFlow(): Flow<List<AppCrashesCount>> =
        appCrashDataSource.getGroupsAsFlow()
            .map { groups ->
                groups.map { group ->
                    AppCrashesCount(lastCrash = group.crash.toDomainModel(), count = group.count)
                }
            }
            .flowOn(ioDispatcher)

    /**
     * Windowed groups read.
     *
     * One row more than asked for is what turns `LIMIT` into "page + has more": when the database
     * answered with a row past the window there is another page, and the caller never counts the
     * table (or reads it) to find out.
     *
     * No `distinctUntilChanged` here on purpose: an emission is also what clears the list's
     * "loading more" flag, and equal snapshots are conflated by the state anyway.
     */
    override fun getGroupsWindowAsFlow(limit: Int): Flow<AppCrashesGroupsWindow> {
        val wanted = limit.coerceAtLeast(1)

        return appCrashDataSource.getGroupsWindowAsFlow(limit = wanted + 1)
            .map { groups ->
                val hasMore = groups.size > wanted

                AppCrashesGroupsWindow(
                    // `distinctBy`: one row per package is what the SQL grouping promises, and a
                    // window snapshot is never merged with an older one, so the list cannot show
                    // the same package twice. Kept as a guard on that promise
                    groups = (if (hasMore) groups.take(wanted) else groups)
                        .distinctBy { group -> group.crash.packageName }
                        .map { group ->
                            AppCrashesCount(lastCrash = group.crash.toDomainModel(), count = group.count)
                        },
                    hasMore = hasMore,
                )
            }
            .flowOn(ioDispatcher)
    }

    override fun searchWindowAsFlow(query: String, limit: Int): Flow<AppCrashesWindow> {
        val wanted = limit.coerceAtLeast(1)

        return appCrashDataSource.searchWindowAsFlow(query = query, limit = wanted + 1)
            .map { rows ->
                val hasMore = rows.size > wanted

                AppCrashesWindow(
                    // Same guarantee as the groups: a page is one query over a primary key, and
                    // nothing is appended to what was already read
                    crashes = (if (hasMore) rows.take(wanted) else rows)
                        .distinctBy { row -> row.id }
                        .map { it.toDomainModel() },
                    hasMore = hasMore,
                )
            }
            .flowOn(ioDispatcher)
    }

    override suspend fun query(query: AppCrashesQuery): AppCrashesQueryResult = withContext(ioDispatcher) {
        val filter = AppCrashFilterEntity(
            packageQuery = query.packageQuery,
            crashType = query.crashType?.toEntityCrashType(),
            since = query.sinceMs,
            until = query.untilMs,
        )

        val page = appCrashDataSource.getFilteredPage(
            filter = filter,
            limit = query.limit.coerceAtLeast(1),
            offset = query.offset.coerceAtLeast(0),
            oldestFirst = query.oldestFirst,
        )

        AppCrashesQueryResult(
            crashes = page.crashes.map { it.toDomainModel() },
            // Two COUNT(*) in SQLite instead of sizing the result by reading it: reporting
            // "3 of 12 matching (40 stored)" used to cost a full scan of the crash table
            matched = appCrashDataSource.countFiltered(filter),
            stored = appCrashDataSource.countFiltered(AppCrashFilterEntity()),
        )
    }

    override fun getByIdAsFlow(id: Long): Flow<AppCrash?> = appCrashDataSource.getByIdAsFlow(id)
        .map { it?.toDomainModel() }
        .flowOn(ioDispatcher)

    override suspend fun getAll(): List<AppCrash> = withContext(ioDispatcher) {
        appCrashDataSource.getAll().map { it.toDomainModel() }
    }

    override suspend fun getById(id: Long): AppCrash? = withContext(ioDispatcher) {
        appCrashDataSource.getById(id)?.toDomainModel()
    }

    override suspend fun getAllByDateAndTime(
        dateAndTime: Long,
        packageName: String,
    ): List<AppCrash> = withContext(ioDispatcher) {
        appCrashDataSource.getAllByDateAndTime(
            dateAndTime = dateAndTime,
            packageName = packageName,
        ).map { it.toDomainModel() }
    }

    override suspend fun insert(appCrash: AppCrash): Long = withContext(ioDispatcher) {
        appCrashDataSource.insert(appCrash.toEntity())
    }

    override suspend fun deleteAllByPackageName(packageName: String) = withContext(ioDispatcher) {
        val crashes = appCrashDataSource.getAllByPackageName(packageName)

        // Rows first, files second: deleting files first left rows pointing at logs that no
        // longer existed when the process died in between (empty detail screen, empty export)
        appCrashDataSource.deleteByPackageName(packageName)

        crashes.forEach {
            it.toDomainModel().deleteAssociatedFiles()
            notificationsLocalDataSource.cancelCrashNotificationFor(it.toDomainModel())
        }
    }

    override suspend fun update(item: AppCrash) = withContext(ioDispatcher) {
        appCrashDataSource.update(item.toEntity())
    }

    override suspend fun delete(item: AppCrash) = withContext(ioDispatcher) {
        // Targeted update instead of writing the whole row: the domain model has no `log`,
        // so a full @Update blanked the legacy crash body.
        // Marked before the files are removed: file deletion cannot be rolled back, so doing
        // it first left a visible crash whose log was already gone if the process died here
        appCrashDataSource.markDeleted(item.id)

        item.deleteAssociatedFiles()

        notificationsLocalDataSource.cancelCrashNotificationFor(item)
    }

    override suspend fun existsByDateAndTime(dateAndTime: Long, packageName: String): Boolean =
        withContext(ioDispatcher) {
            appCrashDataSource.existsByDateAndTime(dateAndTime, packageName)
        }

    override suspend fun clearDeletedIfNeeded() = withContext(ioDispatcher) {
        appCrashDataSource.clearIfNeeded()
    }

    override suspend fun clear() = withContext(ioDispatcher) {
        val crashes = getAll()

        appCrashDataSource.deleteAll()

        crashes.forEach {
            it.deleteAssociatedFiles()
        }

        notificationsLocalDataSource.cancelAllCrashNotifications()
    }
}
