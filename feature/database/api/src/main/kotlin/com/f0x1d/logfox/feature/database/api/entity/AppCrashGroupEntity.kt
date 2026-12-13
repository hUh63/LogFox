package com.f0x1d.logfox.feature.database.api.entity

/**
 * The newest crash of one package together with how many that package has.
 *
 * The crashes screen only ever needs this: grouping the whole table in memory meant reading
 * the metadata of every crash ever collected just to draw one row per app.
 */
data class AppCrashGroupEntity(
    val crash: AppCrashEntity,
    val count: Int,
)
