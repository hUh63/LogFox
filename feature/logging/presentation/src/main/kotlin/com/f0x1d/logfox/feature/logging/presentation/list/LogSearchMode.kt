package com.f0x1d.logfox.feature.logging.presentation.list

/**
 * The search mode now lives in the api module (it is persisted in the shared search data source
 * and read by both the log list and the search bottom sheet). The alias keeps every existing
 * reference in this module compiling unchanged.
 */
internal typealias LogSearchMode = com.f0x1d.logfox.feature.logging.api.model.LogSearchMode
