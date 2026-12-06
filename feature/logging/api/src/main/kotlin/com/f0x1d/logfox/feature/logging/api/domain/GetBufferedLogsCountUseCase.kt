package com.f0x1d.logfox.feature.logging.api.domain

/**
 * O(1) line count of the in-memory buffer.
 *
 * Callers that only need "how many lines are buffered" (the MCP server info tool) used to
 * grab a full snapshot, which copies every reference of a 10k+ row list just to read `size`.
 */
interface GetBufferedLogsCountUseCase {
    suspend operator fun invoke(): Int
}
