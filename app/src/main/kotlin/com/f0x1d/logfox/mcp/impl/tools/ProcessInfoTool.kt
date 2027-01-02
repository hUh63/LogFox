package com.f0x1d.logfox.mcp.impl.tools

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsSnapshotUseCase
import com.f0x1d.logfox.mcp.api.McpTool
import com.f0x1d.logfox.mcp.api.ToolResult
import com.f0x1d.logfox.mcp.impl.intOrNull
import com.f0x1d.logfox.mcp.impl.stringOrNull
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * `process_info` tool: maps a pid to its uid, process name and packages (or a package name to
 * its uid and running pids).
 *
 * Why it is needed: log lines carry `pid` and `uid` as raw strings, and the assistant ends up
 * guessing "u0_a234 is which app?". Since Android 5.1 `ActivityManager.runningAppProcesses`
 * only returns the caller's own process, so the answer is assembled from three sources:
 * `/proc/<pid>/status`, the buffered log lines (their `uid` column) and the package manager.
 */
class ProcessInfoTool(
    private val context: Context,
    private val getLogsSnapshotUseCase: GetLogsSnapshotUseCase,
) : McpTool {

    override val name: String = "process_info"

    override val description: String =
        "Resolve pids, uids and package names: process_info(pid=...) gives uid, process name, " +
            "packages and importance; process_info(package=...) gives the package uid and its " +
            "running pids; no arguments lists the app's own process and the processes visible " +
            "through ActivityManager. Falls back to /proc/<pid>/status and the log buffer when " +
            "the platform hides other processes."

    override val inputSchema: JsonObject = JsonObject().apply {
        addProperty("type", "object")

        add(
            "properties",
            JsonObject().apply {
                add(
                    "pid",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Process id to resolve")
                    },
                )
                add(
                    "package",
                    JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Package name to resolve to uid and running pids")
                    },
                )
                add(
                    "max",
                    JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "Maximum number of processes to return (default $DEFAULT_MAX, max $MAX_MAX)")
                        addProperty("default", DEFAULT_MAX)
                    },
                )
            },
        )
    }

    override val outputSchema: JsonObject = objectSchema(
        "processes" to arraySchema(),
        "count" to prop("integer"),
        "source" to prop("string"),
    )

    override suspend fun call(params: JsonObject): ToolResult = try {
        val pid = params.intOrNull("pid")
        val packageName = params.stringOrNull("package")?.trim()?.takeIf { it.isNotEmpty() }
        val max = (params.intOrNull("max") ?: DEFAULT_MAX).coerceIn(1, MAX_MAX)

        if (pid != null && pid <= 0) {
            return ToolResult.Error("pid must be a positive integer", badRequest = true)
        }

        val result = withContext(Dispatchers.IO) {
            when {
                pid != null -> Resolved(listOf(describePid(pid, runningProcesses().firstOrNull { it.pid == pid })), "pid")
                packageName != null -> resolvePackage(packageName, max)
                else -> Resolved(visibleProcesses(max), "running")
            }
        }

        if (result.processes.isEmpty()) {
            val message = when {
                pid != null -> "No information found for pid $pid (process may have exited)"
                packageName != null -> "Package $packageName not found or has no running process"
                else -> "No running processes visible"
            }

            return ToolResult.text(
                message,
                JsonObject().apply {
                    addProperty("count", 0)
                    addProperty("source", result.source)
                    add("processes", JsonArray())
                },
            )
        }

        val json = JsonObject().apply {
            addProperty("count", result.processes.size)
            addProperty("source", result.source)
            add(
                "processes",
                JsonArray().apply { result.processes.forEach { add(it.toJson()) } },
            )
        }

        val text = buildString {
            result.processes.forEachIndexed { index, info ->
                if (index > 0) append('\n')
                append("pid=").append(info.pid)
                info.uid?.let { append(" uid=").append(it) }
                info.processName?.let { append(" name=").append(it) }
                if (info.packages.isNotEmpty()) append(" packages=").append(info.packages.joinToString(","))
                info.appLabel?.let { append(" label=\"").append(it).append('"') }
                if (info.isSelf) append(" [self]")
                info.importance?.let { append(" importance=").append(it) }
                if (info.foreground) append(" foreground")
            }
        }

        ToolResult.text(text, json)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // Parameter validation errors are client faults (HTTP 400 on REST, not 500).
        ToolResult.Error(e.message ?: "Invalid arguments", badRequest = true)
    } catch (e: Exception) {
        Timber.e(e, "MCP process_info failed")
        ToolResult.Error("Failed to resolve process info: ${e.message}")
    }

    private suspend fun describePid(pid: Int, running: RunningProcess?): ProcessInfo {
        val status = readProcStatus(pid)

        var uid = status?.uid ?: running?.uid

        if (uid == null) uid = uidFromLogs(pid)

        val packages = uid?.let { packagesForUid(it) }.orEmpty()

        return ProcessInfo(
            pid = pid,
            uid = uid,
            processName = running?.processName ?: status?.name ?: packages.firstOrNull(),
            packages = packages,
            appLabel = packages.firstOrNull()?.let { labelFor(it) },
            isSelf = pid == Process.myPid(),
            importance = running?.importance,
            foreground = running?.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
        )
    }

    private suspend fun resolvePackage(packageName: String, max: Int): Resolved {
        val packageManager = context.packageManager

        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                packageManager.getPackageUid(packageName, 0)
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(packageName, 0).uid
            }
        } catch (e: PackageManager.NameNotFoundException) {
            return Resolved(emptyList(), "package")
        }

        val pids = LinkedHashSet<Int>()

        // One binder round-trip for the whole call: `runningProcess(pid)` used to ask the
        // ActivityManager again for every pid, i.e. N binder calls for an N-process package
        val running = runningProcesses()
        val runningByPid = running.associateBy { it.pid }

        running.filter { it.uid == uid }.forEach { pids.add(it.pid) }

        if (pids.size < max) {
            for (pid in procPidsForUid(uid, max - pids.size)) pids.add(pid)
        }

        if (pids.size < max) {
            // Last resort: pids that logged under this uid
            val uidText = uid.toString()
            for (line in getLogsSnapshotUseCase()) {
                if (line.uid == uidText) {
                    val linePid = line.pid.toIntOrNull() ?: continue
                    if (linePid > 0) pids.add(linePid)
                    if (pids.size >= max) break
                }
            }
        }

        val label = labelFor(packageName)

        val processes = pids.take(max).map { pid ->
            val info = runningByPid[pid]
            val status = readProcStatus(pid)

            ProcessInfo(
                pid = pid,
                uid = uid,
                processName = info?.processName ?: status?.name ?: packageName,
                packages = listOf(packageName),
                appLabel = label,
                isSelf = pid == Process.myPid(),
                importance = info?.importance,
                foreground = info?.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
            )
        }

        if (processes.isEmpty()) {
            return Resolved(
                listOf(
                    ProcessInfo(
                        pid = -1,
                        uid = uid,
                        processName = packageName,
                        packages = listOf(packageName),
                        appLabel = label,
                        isSelf = uid == Process.myUid(),
                        importance = null,
                        foreground = false,
                    ),
                ),
                "package",
            )
        }

        return Resolved(processes, "package")
    }

    private suspend fun visibleProcesses(max: Int): List<ProcessInfo> {
        val list = ArrayList<ProcessInfo>()

        // One ActivityManager round-trip, reused for the self entry as well
        val running = runningProcesses()
        val runningByPid = running.associateBy { it.pid }

        list.add(describePid(Process.myPid(), runningByPid[Process.myPid()]))

        running
            .filter { it.pid != Process.myPid() }
            .take(max - 1)
            .forEach { info ->
                val uid = info.uid
                val packages = uid?.let { packagesForUid(it) }.orEmpty()

                list.add(
                    ProcessInfo(
                        pid = info.pid,
                        uid = uid,
                        processName = info.processName,
                        packages = packages,
                        appLabel = packages.firstOrNull()?.let { labelFor(it) },
                        isSelf = false,
                        importance = info.importance,
                        foreground = info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
                    ),
                )
            }

        return list
    }

    private fun runningProcesses(): List<RunningProcess> = try {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

        activityManager
            ?.runningAppProcesses
            ?.map { RunningProcess(it.pid, it.uid, it.processName, it.importance) }
            .orEmpty()
    } catch (e: Exception) {
        Timber.w(e, "MCP process_info: runningAppProcesses failed")
        emptyList()
    }

    private fun readProcStatus(pid: Int): ProcStatus? = try {
        val file = File("/proc/$pid/status")

        if (!file.canRead()) {
            null
        } else {
            var name: String? = null
            var uid: Int? = null

            // Read line by line and stop as soon as both fields are known: `forEachLine` walked
            // the whole file (40+ lines, with a regex split for Uid) for every pid of every scan
            file.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break

                    if (name == null && line.startsWith("Name:")) {
                        name = line.substringAfter("Name:").trim()
                    } else if (uid == null && line.startsWith("Uid:")) {
                        // First token after "Uid:" without allocating a split List (kernel pads
                        // the columns with tabs and/or spaces)
                        val rawUid = line.substringAfter("Uid:").trim()
                        uid = rawUid.substringBefore(' ').substringBefore('\t').trim().toIntOrNull()
                    }

                    if (name != null && uid != null) break
                }
            }

            ProcStatus(name, uid)
        }
    } catch (e: Exception) {
        null
    }

    private suspend fun procPidsForUid(uid: Int, remaining: Int): List<Int> {
        if (remaining <= 0) return emptyList()

        val result = ArrayList<Int>(minOf(remaining, 16))

        try {
            val entries = File("/proc").listFiles() ?: return emptyList()
            // `visited` caps how many /proc/<pid>/status files are opened (hard budget), while
            // `remaining` caps how many matching pids we still need. The old code used
            // `return@forEach` on a size limit that kept walking every /proc entry to the end.
            var visited = 0

            for (entry in entries) {
                if (result.size >= remaining || visited >= MAX_PROC_SCAN) break

                val pid = entry.name.toIntOrNull() ?: continue

                if ((visited and 0x1F) == 0) currentCoroutineContext().ensureActive()
                visited++

                val status = readProcStatus(pid)
                if (status?.uid == uid) result.add(pid)
            }

            return result
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            return result
        }
    }

    private suspend fun uidFromLogs(pid: Int): Int? = try {
        val pidText = pid.toString()

        getLogsSnapshotUseCase()
            .lastOrNull { it.pid == pidText && it.uid.toIntOrNull() != null }
            ?.uid
            ?.toIntOrNull()
    } catch (e: Exception) {
        null
    }

    private fun packagesForUid(uid: Int): List<String> = try {
        context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    private fun labelFor(packageName: String): String? = try {
        val packageManager = context.packageManager
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString().takeIf { it.isNotEmpty() && it != packageName }
    } catch (e: Exception) {
        null
    }

    private data class ProcStatus(val name: String?, val uid: Int?)

    private data class RunningProcess(
        val pid: Int,
        val uid: Int?,
        val processName: String?,
        val importance: Int?,
    )

    private data class Resolved(val processes: List<ProcessInfo>, val source: String)

    private data class ProcessInfo(
        val pid: Int,
        val uid: Int?,
        val processName: String?,
        val packages: List<String>,
        val appLabel: String?,
        val isSelf: Boolean,
        val importance: Int?,
        val foreground: Boolean,
    ) {
        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("pid", pid)
            uid?.let { addProperty("uid", it) }
            processName?.let { addProperty("process_name", it) }
            if (packages.isNotEmpty()) {
                add(
                    "packages",
                    JsonArray().apply { packages.forEach { add(it) } },
                )
            }
            appLabel?.let { addProperty("app_label", it) }
            addProperty("is_self", isSelf)
            addProperty("foreground", foreground)
            importance?.let { addProperty("importance", it) }
        }
    }

    private companion object {
        const val DEFAULT_MAX = 20
        const val MAX_MAX = 100
        const val MAX_PROC_SCAN = 512
    }
}
