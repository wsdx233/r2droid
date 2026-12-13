package top.wsdx233.r2droid.feature.project.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update
import top.wsdx233.r2droid.R
import top.wsdx233.r2droid.core.data.model.ProjectMode
import top.wsdx233.r2droid.core.data.model.RestoreFallback
import top.wsdx233.r2droid.core.data.model.RestoreMetrics
import org.json.JSONArray
import org.json.JSONObject
import top.wsdx233.r2droid.core.data.model.SavedProject
import top.wsdx233.r2droid.feature.annotations.replayableFormatDeclarations
import top.wsdx233.r2droid.util.AndroidR2PipeSupport
import top.wsdx233.r2droid.util.ProjectFileUtils
import top.wsdx233.r2droid.util.R2CommandConsole
import top.wsdx233.r2droid.util.R2PipeManager
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.Writer
import java.util.UUID

/**
 * Repository for managing saved projects.
 * Projects are saved in: filesDir/projects/[projectId]/
 *   - project.r2: R2 script file (analysis data)
 *   - project.json: Metadata file
 */
import javax.inject.Inject
import dagger.hilt.android.qualifiers.ApplicationContext
import top.wsdx233.r2droid.core.data.prefs.SettingsManager

class SavedProjectRepository @Inject constructor(@ApplicationContext private val context: Context) {
    
    companion object {
        private const val TAG = "SavedProjectRepo"
        private const val PROJECTS_DIR = "projects"
        private const val SCRIPT_FILENAME = "project.r2"
        internal const val LEGACY_SCRIPT_BACKUP_FILENAME = "project.legacy.r2"
        private const val RESTORE_TEMP_DIR = "r2-restore"
        private const val METADATA_FILENAME = "project.json"
        private const val INDEX_FILENAME = "index.json"
        // Home and Project may each have a repository instance; serialize index mutations.
        private val projectFilesMutex = Mutex()
    }

    private val projectsDir: File
        get() {
            val customHome = SettingsManager.projectHome
            val base = if (customHome != null) {
                val dir = File(customHome, PROJECTS_DIR)
                if (dir.exists() || dir.mkdirs()) dir
                else File(context.filesDir, PROJECTS_DIR)
            } else {
                File(context.filesDir, PROJECTS_DIR)
            }
            if (!base.exists()) base.mkdirs()
            return base
        }

    /**
     * Get all saved projects
     */
    suspend fun getAllProjects(): List<SavedProject> = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            try {
                val root = projectsDir
                readIndex(root).map { resolveScriptPath(root, it) }
                    .filter { it.isScriptAccessible() }
                    .sortedByDescending { it.lastModified }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to load projects", e)
                emptyList()
            }
        }
    }

    internal suspend fun saveAnalysisScript(session: R2PipeManager.R2Session, scriptFile: File): Result<Unit> =
        R2PipeManager.exportProjectReplay(session) { replay, fd, formats ->
            writeAtomically(scriptFile) { writeProjectReplay(replay.bufferedReader(), it, fd, formats) }
        }

    private fun supportsIndex(session: R2PipeManager.R2Session, project: SavedProject) =
        session.supportsProjectDatabase && !project.writeCacheEnabled && File(project.binaryPath).isFile

    private fun openIndex(
        project: SavedProject, source: File, command: (String) -> String
    ): AnalysisIndex? {
        val version = command("?V").trim().takeIf { it.isNotEmpty() } ?: return null
        return AnalysisIndex.open(context, File(project.binaryPath), File(project.scriptPath), source, version,
            project.localCheckpoint)
    }

    private fun indexSave(session: R2PipeManager.R2Session, project: SavedProject, command: (String) -> String) {
        val attached = session.currentProjectId == project.id && session.projectPath == project.binaryPath
        if (attached) {
            session.replay = null
            session.analysisIndex?.close()
            session.analysisIndex = null
        }
        if (project.projectMode == ProjectMode.SCRIPT || !supportsIndex(session, project)) {
            AnalysisIndex.delete(context, File(project.scriptPath))
            return
        }
        try {
            val index = openIndex(project, File(project.scriptPath), command) ?: return
            try {
                if (attached) session.analysisIndex = index
                session.progressiveAnalysis.carryProgress(index)
                index.saveSnapshot(command)
            } finally {
                if (!attached) index.close()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Project saved without acceleration", e)
        }
    }

    internal suspend fun restore(session: R2PipeManager.R2Session, prepared: PreparedProjectReplay) =
        R2PipeManager.analysisTransaction(session) { command ->
            val started = System.nanoTime()
            val source = prepared.prepared.file
            require(source.absolutePath.none { it == '\n' || it == '\r' || it == '\u0000' })
            check(session.projectPath == prepared.project.binaryPath)
            val project = prepared.project
            session.projectMode.value = project.projectMode
            val indexed = project.projectMode != ProjectMode.SCRIPT && supportsIndex(session, project)
            val required = project.localCheckpoint.isNotEmpty()
            val index = if (indexed || required) openIndex(project, source, command) else null
            val indexMs = (System.nanoTime() - started) / 1_000_000
            check(!required || index != null) { context.getString(R.string.project_fast_data_missing) }
            var reason = when {
                project.projectMode == ProjectMode.SCRIPT -> null
                !indexed -> RestoreFallback.UNSUPPORTED
                index == null -> RestoreFallback.INDEX_UNAVAILABLE
                else -> null
            }
            if (indexed && index != null) {
                try {
                    val replay = index.restore(command)
                    session.analysisIndex = index
                    session.isDirtyAfterSave = index.hasPendingEdits()
                    session.progressiveAnalysis.startReplay(replay)
                    if (index.snapshotRejected) reason = RestoreFallback.SNAPSHOT_INVALID
                } catch (e: Exception) {
                    if (e is CancellationException) { index.close(); throw e }
                    reason = RestoreFallback.REPLAY_FAILED
                    Log.w(TAG, "Falling back to complete project replay", e)
                }
            }
            if (session.replay == null) {
                index.use {
                    R2PipeManager.replayProjectScript(session, source, command)
                    // A local checkpoint may be newer than PS. Never silently discard it when
                    // switching modes or recovering from a failed acceleration attempt.
                    if (it != null) {
                        val load: ((File) -> String)? = if (session.isHttpMode) {
                            { file -> R2PipeManager.replayProjectScript(session, file, command) }
                        } else null
                        SessionReplay(it, false, scriptBase = true, replayScript = load).mergeCheckpoint { cmd ->
                            R2PipeManager.replayProjectCommand(session, cmd, command)
                        }
                    }
                }
            }
            val ready = System.nanoTime()
            val replay = session.replay
            val metrics = RestoreMetrics(
                mode = if (replay == null) ProjectMode.SCRIPT else project.projectMode, indexMs = indexMs,
                bootstrapMs = if (replay != null) index!!.bootstrapMs else (ready - started) / 1_000_000 - indexMs,
                snapshotMs = index?.snapshotMs ?: 0L, foregroundMs = (ready - started) / 1_000_000,
                snapshotLoaded = replay?.nativeRefs == true, quickCheck = index?.quickCheck == true,
                fallback = reason, backgroundMs = if (replay?.active == true) null else 0L
            )
            session.restoreMetrics.value = metrics
            replay?.onComplete = {
                session.restoreMetrics.update { it?.copy(backgroundMs = (System.nanoTime() - ready) / 1_000_000) }
            }
            Unit
        }

    /**
     * Save current analysis as a new project.
     * Snapshot the open binary and its analysis under the same session lock.
     * 
     * @param name Display name for the project
     * @param analysisLevel The analysis level used (e.g., "aaa", "aaaa")
     * @return Result containing the saved project or error
     */
    internal suspend fun saveCurrentProject(
        session: R2PipeManager.R2Session,
        name: String,
        analysisLevel: String = "",
        copyBinary: Boolean = false,
        ownsCurrentBinaryCopy: Boolean = false,
        currentOwnedBinaryPath: String? = null
    ): Result<ProjectSave> = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            val root = projectsDir
            val projectDir = File(root, UUID.randomUUID().toString().take(8))
            var created = false
            var published = false
            try {
                val sourcePath = session.projectPath ?: session.customCommand
                    ?: error("No file is currently open")
                val source = File(sourcePath)
                val knownProjects = readIndex(root)
                val startupCopies = ProjectFileUtils.projectBinariesDir(context)
                val hasSavedReference = knownProjects.any { sameBinary(it.binaryPath, source) }
                // A project-home change may hide the source's ownership record. Do not make
                // the new project depend on that unknown file's lifecycle.
                val sourceProjectId = session.currentProjectId
                val missingSourceRecord = sourceProjectId != null && knownProjects.none { it.id == sourceProjectId }
                val inStartupCopies = canContain(startupCopies, source)
                val inProjectStorage = canContain(root, source) || canContain(File(context.filesDir, PROJECTS_DIR), source)
                val managed = missingSourceRecord || inStartupCopies || inProjectStorage ||
                    canContain(context.cacheDir, source) ||
                    context.externalCacheDirs.filterNotNull().any { canContain(it, source) } ||
                    (source.name.startsWith("r2_target_") && SettingsManager.projectHome?.let {
                        source.parentFile?.canonicalFile == File(it).canonicalFile
                    } == true) || knownProjects.any { it.ownsBinaryCopy && sameBinary(it.binaryPath, source) }
                val startupCopy = ownsCurrentBinaryCopy && sourcePath == currentOwnedBinaryPath
                val plan = planProjectSave(
                    hasSourceProject = sourceProjectId != null,
                    copyRequested = copyBinary,
                    managed = managed || startupCopy,
                    // A saved project must survive Android evicting the file-picker cache.
                    canAdopt = !hasSavedReference && (startupCopy || inStartupCopies)
                )
                check(projectDir.mkdir()) { "Could not create project directory" }
                created = true
                val script = File(projectDir, SCRIPT_FILENAME)
                val (arch, binType) = getFileInfo(session)

                R2PipeManager.exportProjectReplay(session, afterSave = { project: SavedProject, command ->
                    indexSave(session, project, command)
                }) { replay, fd, formats ->
                    writeAtomically(script) { writeProjectReplay(replay.bufferedReader(), it, fd, formats) }
                    // Hold the pipe mutex through the snapshot so no queued r2 write can slip
                    // between the analysis dump and the copy of the bytes on disk.
                    val binaryPath = if (plan.copyBinary) {
                        copyBinaryIntoProjectDir(projectDir, sourcePath)
                    } else {
                        sourcePath
                    }
                    val now = System.currentTimeMillis()
                    val project = SavedProject(
                        id = projectDir.name,
                        name = name.ifBlank { source.name },
                        binaryPath = binaryPath,
                        scriptPath = script.absolutePath,
                        createdAt = now,
                        lastModified = now,
                        fileSize = File(binaryPath).length(),
                        archType = arch,
                        binType = binType,
                        analysisLevel = if (session.progressiveAnalysis.enabled) {
                            top.wsdx233.r2droid.util.ProgressiveAnalysis.LEVEL
                        } else analysisLevel,
                        ownsBinaryCopy = plan.ownsBinary,
                        writeCacheEnabled = session.writeCacheEnabled,
                        projectMode = if (session.supportsProjectDatabase) session.projectMode.value else ProjectMode.SCRIPT
                    )
                    writeProject(root, project, knownProjects)
                    published = true
                    if (plan.attachToSession) R2PipeManager.recordProjectSave(session, project.id, binaryPath)
                    project
                }.getOrThrow().let { Result.success(ProjectSave(plan.attachToSession, it.writeCacheEnabled)) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to save project", e)
                Result.failure(e)
            } finally {
                // The only files we may remove on failure are files in the new project directory.
                if (created && !published) projectDir.deleteRecursively()
            }
        }
    }

    /**
     * Update existing project with current analysis
     */
    suspend fun updateProject(
        session: R2PipeManager.R2Session,
        projectId: String,
        newMode: ProjectMode? = null
    ): Result<SavedProject> =
        withContext(Dispatchers.IO) {
            projectFilesMutex.withLock {
                try {
                    val root = projectsDir
                    val knownProjects = readIndex(root)
                    val project = knownProjects.find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                        ?: error("Project not found: $projectId")
                    val binaryPath = session.projectPath ?: session.customCommand
                    check(session.currentProjectId == projectId && project.binaryPath == binaryPath) {
                        "Current file doesn't match project binary"
                    }
                    val mode = newMode ?: session.projectMode.value
                    if (newMode != null && mode != ProjectMode.SCRIPT) {
                        check(supportsIndex(session, project)) { context.getString(R.string.project_mode_database_unavailable) }
                    }
                    val scriptFile = File(project.scriptPath)
                    R2PipeManager.exportProjectReplay(session, afterSave = { updated: SavedProject, command ->
                        indexSave(session, updated, command)
                    }, checkpoint = {
                        val index = session.analysisIndex
                        if (mode != ProjectMode.FAST || index == null || !index.reliable ||
                            !supportsIndex(session, project)) null else {
                            val key = index.checkpointId()
                            if (key.isEmpty()) null else {
                                // Keep the last full snapshot. SessionReplay reads newer edges from
                                // SQLite; rebuilding it here would run a whole-project prj save
                                // while holding the same pipe the scanner and UI need.
                                val updated = project.copy(
                                    lastModified = System.currentTimeMillis(), localCheckpoint = key, projectMode = mode
                                )
                                index.publishCheckpoint { writeProject(root, updated, knownProjects) }
                                R2PipeManager.recordProjectSave(session, projectId, project.binaryPath)
                                updated
                            }
                        }
                    }) { replay, fd, formats ->
                        updateProjectScriptWithLegacyBackup(scriptFile) { target ->
                            writeAtomically(target) { writeProjectReplay(replay.bufferedReader(), it, fd, formats) }
                        }
                        val updated = project.copy(
                            lastModified = System.currentTimeMillis(),
                            writeCacheEnabled = session.writeCacheEnabled, localCheckpoint = "", projectMode = mode
                        )
                        writeProject(root, updated, knownProjects)
                        R2PipeManager.recordProjectSave(session, projectId, project.binaryPath)
                        updated
                    }.onSuccess { session.projectMode.value = it.projectMode }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Failed to update project", e)
                    Result.failure(e)
                }
            }
        }

    private fun copyBinaryIntoProjectDir(projectDir: File, sourcePath: String): String {
        val source = File(sourcePath)
        require(source.isFile && source.canRead()) { "Source file is not readable: $sourcePath" }
        val binDir = File(projectDir, "binary").apply { mkdirs() }
        val target = ProjectFileUtils.uniqueFile(binDir, source.name.ifBlank { "binary" })
        source.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setReadable(true, true)
        target.setWritable(true, true)
        return target.absolutePath
    }

    /**
     * Delete a saved project
     */
    suspend fun deleteProject(projectId: String): Result<Unit> = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            try {
                val root = projectsDir
                val projectDir = File(root, projectId)
                val projects = readIndex(root)
                val project = projects.find { it.id == projectId } ?: return@withLock Result.success(Unit)
                val remaining = projects.filterNot { it.id == projectId }
                val protectedPaths = remaining.flatMap { listOf(it.binaryPath, it.scriptPath) } +
                    R2PipeManager.openProjectBinaryPaths()
                val binary = File(project.binaryPath)

                // Commit removal from the index before touching files. A legacy project or an
                // open descriptor may still use a file inside this directory. Keep its path intact.
                writeIndexAtomically(root, JSONArray(remaining.map { it.toJson() }))
                AnalysisIndex.delete(context, File(project.scriptPath))
                if (canDeleteProjectDirectory(projectDir, protectedPaths)) projectDir.deleteRecursively()
                if (project.ownsBinaryCopy && !canContain(projectDir, binary) &&
                    isOwnedStorage(root, binary) && protectedPaths.none { sameBinary(it, binary) }
                ) {
                    binary.delete()
                }
                Result.success(Unit)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to delete project", e)
                Result.failure(e)
            }
        }
    }

    private fun isOwnedStorage(root: File, file: File): Boolean = canContain(root, file) ||
        canContain(ProjectFileUtils.projectBinariesDir(context), file)

    /**
     * Get project by ID
     */
    suspend fun getProjectById(projectId: String): SavedProject? = withContext(Dispatchers.IO) {
        getAllProjects().find { it.id == projectId }
    }

    /**
     * Lightweight pre-flight check before navigating to ProjectScreen.
     * Resolves the script path from the index and verifies the script header without scanning the
     * full replay script.
     */
    suspend fun resolveProjectForRestore(projectId: String): Result<SavedProject> = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            try {
                val root = projectsDir
                val project = readIndex(root).find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                    ?: error("Project not found: $projectId")
                val script = File(project.scriptPath)
                require(script.isFile && script.canRead()) {
                    "Project script is not readable: ${script.absolutePath}"
                }
                val header = script.bufferedReader().use { it.readLine() }
                check(header?.startsWith(PS_HEADER) == true) { "Failed to save analysis script" }
                Result.success(project)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to resolve project for restore", e)
                Result.failure(e)
            }
        }
    }

    internal data class PreparedProjectReplay(
        val project: SavedProject,
        val prepared: PreparedReplayScript
    )

    /**
     * Prepare a replay script for restoring [projectId]:
     * - Already-normalized scripts (carrying [DESCRIPTOR_NEUTRAL]) are reused directly with zero
     *   full-file scanning or copying.
     * - Legacy scripts are filtered into a temporary replay file without mutating the archive.
     *
     * Callers must invoke [PreparedReplayScript.cleanup] in a `finally` block.
     */
    internal suspend fun prepareReplayScript(projectId: String): Result<PreparedProjectReplay> =
        withContext(Dispatchers.IO) {
            projectFilesMutex.withLock {
                try {
                    val root = projectsDir
                    val found = readIndex(root).find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                        ?: error("Project not found: $projectId")
                    val script = File(found.scriptPath)
                    val tempDir = File(context.cacheDir, RESTORE_TEMP_DIR)
                    Result.success(PreparedProjectReplay(found, prepareReplayScript(script, tempDir)))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Failed to prepare project replay", e)
                    Result.failure(e)
                }
            }
        }

    /** Resolve by ID at load time. Never import a stale baseline when a checkpoint is required. */
    internal suspend fun <T> withSavedScript(projectId: String, consume: (File) -> T): T = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            val root = projectsDir
            val project = readIndex(root).find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                ?: error("Project not found: $projectId")
            val script = File(project.scriptPath)
            val temp = File(context.cacheDir, RESTORE_TEMP_DIR)
            val scratch = File(temp, UUID.randomUUID().toString())
            check(scratch.mkdirs()) { "Could not create project export directory" }
            try {
                val source = File(scratch, "static.r2")
                script.bufferedReader().use { input ->
                    source.bufferedWriter().use { writeProjectReplay(input, it, staticOnly = true) }
                }
                if (project.localCheckpoint.isEmpty()) return@withLock consume(source)
                val merged = File(scratch, SCRIPT_FILENAME)
                val job = currentCoroutineContext()
                val reader = AnalysisIndex.openSaved(context, File(project.binaryPath), script, project.localCheckpoint, scratch)
                    ?: error(context.getString(R.string.project_fast_data_missing))
                reader.use { index ->
                    // Keep this pipe out of the drawer and independent of the selected session.
                    val console = R2CommandConsole(AndroidR2PipeSupport.logger(TAG))
                    require(source.absolutePath.none { it.isISOControl() })
                    AndroidR2PipeSupport.openStdio(context, project.binaryPath, logger = console).use { pipe ->
                        pipe.cmd("e scr.color=false")
                        console.execute(pipe, "'. ${source.absolutePath}").checkedStdout()
                        SessionReplay(index, false, scriptBase = true).mergeCheckpoint { cmd ->
                            job.ensureActive()
                            console.execute(pipe, cmd).checkedStdout()
                        }
                        job.ensureActive()
                        val formats = pipe.cmd("pf.")
                        pipe.cmdStream("PS /dev/stdout").use { replay ->
                            merged.bufferedWriter().use {
                                writeProjectReplay(replay.bufferedReader(), it, formats = formats, staticOnly = true)
                            }
                        }
                    }
                }
                consume(merged)
            } finally {
                scratch.deleteRecursively()
            }
        }
    }

    /** Returns true if an original legacy project script (either untouched or backed up) is available. */
    suspend fun hasOriginalLegacyScript(projectId: String): Boolean = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            try {
                val root = projectsDir
                val project = readIndex(root).find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                    ?: return@withLock false
                resolveOriginalLegacyScript(File(project.scriptPath)) != null
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to inspect legacy project script", e)
                false
            }
        }
    }

    /** Export the untouched original legacy project script byte-for-byte without modifying storage. */
    suspend fun exportOriginalLegacyScript(
        projectId: String,
        openOutput: () -> OutputStream?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        projectFilesMutex.withLock {
            try {
                val root = projectsDir
                val project = readIndex(root).find { it.id == projectId }?.let { resolveScriptPath(root, it) }
                    ?: error("Project not found: $projectId")
                val source = resolveOriginalLegacyScript(File(project.scriptPath))
                    ?: error("Original legacy script is not available for this project")
                val output = openOutput() ?: error("Unable to open destination file")
                output.use { out ->
                    source.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    out.flush()
                }
                Result.success(Unit)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Failed to export original legacy script", e)
                Result.failure(e)
            }
        }
    }

    /**
     * Get file info from R2 (arch and bin type)
     */
    private suspend fun getFileInfo(session: R2PipeManager.R2Session): Pair<String, String> {
        return try {
            val result = R2PipeManager.execute(session, "ij", markDirty = false)
            if (result.isSuccess) {
                val json = JSONObject(result.getOrDefault("{}"))
                val bin = json.optJSONObject("bin") ?: JSONObject()
                val arch = bin.optString("arch", "unknown")
                val bintype = bin.optString("bintype", "unknown")
                Pair(arch, bintype)
            } else {
                Pair("unknown", "unknown")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to get file info", e)
            Pair("unknown", "unknown")
        }
    }

    /**
     * Update the index file with a project
     */
    private fun writeProject(root: File, project: SavedProject, knownProjects: List<SavedProject>) {
        val index = JSONArray()
        index.put(project.toJson())
        knownProjects.filterNot { it.id == project.id }.forEach { index.put(it.toJson()) }
        val metadata = File(File(project.scriptPath).parentFile, METADATA_FILENAME)
        writeAtomically(metadata) { it.write(project.toJson().toString(2)) }
        writeIndexAtomically(root, index)
    }

    private fun writeIndexAtomically(root: File, index: JSONArray) {
        writeAtomically(File(root, INDEX_FILENAME)) { it.write(index.toString(2)) }
    }

    private fun writeAtomically(file: File, write: (Writer) -> Unit) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            val writer = output.bufferedWriter()
            write(writer)
            writer.flush()
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    private fun readIndex(root: File): List<SavedProject> {
        val atomic = AtomicFile(File(root, INDEX_FILENAME))
        val json = try {
            JSONArray(atomic.openRead().bufferedReader().use { it.readText() })
        } catch (e: java.io.FileNotFoundException) {
            if (atomic.baseFile.exists()) throw e
            return emptyList()
        }
        return (0 until json.length()).mapNotNull { index -> json.optJSONObject(index)?.let { SavedProject.fromJson(it) } }
    }

    private fun resolveScriptPath(root: File, project: SavedProject): SavedProject {
        if (project.isScriptAccessible()) return project
        val localScript = File(root, "${project.id}/$SCRIPT_FILENAME")
        return if (localScript.isFile) project.copy(scriptPath = localScript.absolutePath) else project
    }
}

internal data class ProjectSave(val attachedToSession: Boolean, val writeCacheEnabled: Boolean)

internal data class ProjectSavePlan(val copyBinary: Boolean, val ownsBinary: Boolean, val attachToSession: Boolean)

internal fun planProjectSave(
    hasSourceProject: Boolean,
    copyRequested: Boolean,
    managed: Boolean,
    canAdopt: Boolean
): ProjectSavePlan {
    val adopt = !hasSourceProject && managed && canAdopt && !copyRequested
    val copy = copyRequested || (managed && !adopt)
    return ProjectSavePlan(copy, copy || adopt, !hasSourceProject && !copy)
}

private fun sameBinary(path: String, binary: File): Boolean =
    path.isNotEmpty() && File(path).canonicalFile == binary.canonicalFile

private fun canContain(directory: File, file: File): Boolean =
    file.canonicalPath.startsWith(directory.canonicalPath + File.separator)

internal fun canDeleteProjectDirectory(directory: File, protectedPaths: List<String>): Boolean =
    protectedPaths.none { path ->
        if (path.isBlank()) return@none false
        val file = File(path)
        canContain(directory, file) || file.absoluteFile.normalize().path
            .startsWith(directory.absoluteFile.normalize().path + File.separator)
    }

private const val PS_HEADER = "# r2 rdb project file"
private const val DESCRIPTOR_NEUTRAL = "# r2droid project replay: uses the already-open binary"
private val FD_SELECTION = Regex("^['\"]?o\\s*=\\s*(\\d+)$")
private val FD_MAP = Regex("^omu\\s+(\\d+)\\s+(.+)$")
private val REPLAY_OPEN = Regex("^['\"]?(?:o|o\\+|of|on|onn|onnu|on\\+|oo|oo\\+|ood)(?:\\s+.*)?$")
// Preserve ordinary cmd options, but not command strings that can run during or after replay.
private val REPLAY_HOOK = Regex(
    "^['\"]?e\\s+(?:cmd\\.(?!(?:depth|repeat|hitinfo|undo)\\s*=)[^\\s=]+|cfg\\.debug)\\s*=.*$"
)
private val REPLAY_SHELL = Regex("^['\"]?(?:!|#!|\\.!).*$")

internal data class ProjectReplayReport(
    val isLegacyScript: Boolean,
    val filteredLegacyPatches: Boolean,
    val filteredLegacyCacheOptions: Boolean
)

internal data class PreparedReplayScript(
    val file: File,
    val report: ProjectReplayReport,
    val isTemporary: Boolean = true
) {
    fun cleanup() {
        if (isTemporary) runCatching { file.delete() }
    }
}

internal fun legacyScriptBackupFile(scriptFile: File): File {
    val parent = checkNotNull(scriptFile.absoluteFile.parentFile) {
        "Project script has no parent directory: ${scriptFile.absolutePath}"
    }
    return File(parent, SavedProjectRepository.LEGACY_SCRIPT_BACKUP_FILENAME)
}

internal fun isLegacyProjectScript(scriptFile: File): Boolean {
    if (!scriptFile.isFile || !scriptFile.canRead()) return false
    return scriptFile.bufferedReader().use { reader ->
        val header = reader.readLine()
        header?.startsWith(PS_HEADER) == true && reader.readLine()?.trim() != DESCRIPTOR_NEUTRAL
    }
}

internal fun resolveOriginalLegacyScript(scriptFile: File): File? {
    val backup = legacyScriptBackupFile(scriptFile)
    if (backup.isFile && backup.canRead()) return backup
    if (isLegacyProjectScript(scriptFile)) return scriptFile
    return null
}

/**
 * Copy an unmigrated legacy project script byte-for-byte into [legacyScriptBackupFile] before the
 * first explicit overwrite. Fails without touching [scriptFile] if backup cannot be verified.
 */
internal fun backupLegacyScriptBeforeOverwrite(scriptFile: File): File? {
    if (!scriptFile.exists()) return null
    require(scriptFile.isFile && scriptFile.canRead()) {
        "Cannot inspect existing project script before update: ${scriptFile.absolutePath}"
    }
    if (!isLegacyProjectScript(scriptFile)) return null
    val backup = legacyScriptBackupFile(scriptFile)
    val expectedBytes = scriptFile.length()
    if (backup.exists()) {
        check(backup.isFile && backup.canRead() && backup.length() == expectedBytes) {
            "Existing legacy script backup does not match the original script: ${backup.absolutePath}"
        }
        return backup
    }
    val parent = checkNotNull(backup.absoluteFile.parentFile) {
        "Legacy script backup has no parent directory: ${backup.absolutePath}"
    }
    check(parent.exists() || parent.mkdirs()) {
        "Could not create directory for legacy script backup: ${parent.absolutePath}"
    }
    val temp = File(parent, ".${backup.name}.${UUID.randomUUID()}.tmp")
    try {
        var copied = 0L
        scriptFile.inputStream().use { input ->
            FileOutputStream(temp).use { output ->
                copied = input.copyTo(output)
                output.flush()
                output.fd.sync()
            }
        }
        check(copied == expectedBytes && temp.length() == expectedBytes) {
            "Incomplete legacy script backup ($copied of $expectedBytes bytes)."
        }
        check(temp.renameTo(backup)) {
            "Could not commit legacy script backup to ${backup.absolutePath}"
        }
        check(backup.isFile && backup.length() == expectedBytes) {
            "Could not verify legacy script backup at ${backup.absolutePath}"
        }
        return backup
    } catch (e: Exception) {
        runCatching { temp.delete() }
        throw e
    }
}

internal fun updateProjectScriptWithLegacyBackup(
    scriptFile: File,
    writeNewScript: (File) -> Unit
): File? {
    val backup = backupLegacyScriptBeforeOverwrite(scriptFile)
    writeNewScript(scriptFile)
    return backup
}

private const val REPLAY_STREAM_BUFFER_BYTES = 64 * 1024

/**
 * Reuse already-normalized scripts directly (reading only the first two header lines),
 * and fall back to [createTemporaryReplayScript] only for legacy scripts.
 */
internal fun prepareReplayScript(sourceScript: File, tempDir: File): PreparedReplayScript {
    require(sourceScript.isFile && sourceScript.canRead()) {
        "Project script is not readable: ${sourceScript.absolutePath}"
    }
    val isNormalized = sourceScript.bufferedReader().use { reader ->
        val header = reader.readLine()
        check(header?.startsWith(PS_HEADER) == true) { "Failed to save analysis script" }
        reader.readLine()?.trim() == DESCRIPTOR_NEUTRAL
    }
    if (isNormalized) {
        return PreparedReplayScript(
            file = sourceScript,
            report = ProjectReplayReport(
                isLegacyScript = false,
                filteredLegacyPatches = false,
                filteredLegacyCacheOptions = false
            ),
            isTemporary = false
        )
    }
    return createTemporaryReplayScript(sourceScript, tempDir)
}

internal fun createTemporaryReplayScript(sourceScript: File, tempDir: File): PreparedReplayScript {
    require(sourceScript.isFile && sourceScript.canRead()) {
        "Project script is not readable: ${sourceScript.absolutePath}"
    }
    check(tempDir.exists() || tempDir.mkdirs()) {
        "Could not create temporary replay directory: ${tempDir.absolutePath}"
    }
    val tempFile = File(tempDir, "restore-${UUID.randomUUID()}.r2")
    try {
        val report = sourceScript.bufferedReader(bufferSize = REPLAY_STREAM_BUFFER_BYTES).use { reader ->
            tempFile.bufferedWriter(bufferSize = REPLAY_STREAM_BUFFER_BYTES).use { writer ->
                writeProjectReplay(reader, writer)
            }
        }
        return PreparedReplayScript(tempFile, report, isTemporary = true)
    } catch (e: Exception) {
        runCatching { tempFile.delete() }
        throw e
    }
}

private fun firstNonWhitespaceIndex(line: String): Int {
    var index = 0
    val len = line.length
    while (index < len && line[index].isWhitespace()) index++
    return index
}

internal fun writeProjectReplay(
    reader: BufferedReader,
    writer: Writer,
    sourceFd: Int? = null,
    formats: String = "",
    staticOnly: Boolean = false
): ProjectReplayReport {
    val header = reader.readLine()
    check(header?.startsWith(PS_HEADER) == true) { "Failed to save analysis script" }
    writer.appendLine(header)
    writer.appendLine(DESCRIPTOR_NEUTRAL)
    replayableFormatDeclarations(formats).forEach { writer.appendLine(it) }

    val maps = mutableListOf<MatchResult>()
    fun writeMaps(fd: Int?) {
        if (maps.isEmpty()) return
        // Older cached saves omitted o= but retained numeric map lines. If every map uses the
        // same fd, rebind it to the already-open binary; don't guess across multiple fds.
        val onlyFd = maps.firstOrNull()?.groupValues?.get(1)
        val mappedFd = fd?.toString() ?: onlyFd?.takeIf { candidate -> maps.all { it.groupValues[1] == candidate } }
        // Startup has already opened the destination. Replay only maps of the primary binary,
        // using `.` (the current fd) rather than a descriptor number from the other process.
        maps.forEach { if (it.groupValues[1] == mappedFd) writer.appendLine("omu . ${it.groupValues[2]}") }
        maps.clear()
    }

    var firstBodyLine = true
    var isLegacyScript = true
    var filteredLegacyPatches = false
    var filteredLegacyCacheOptions = false
    var beforeAnalysis = true
    var skippingRegisters = false
    while (true) {
        val line = reader.readLine() ?: break
        // PS emits the source process's register flags and aer assignments (including
        // architecture-specific scratch registers). Never transfer those to a static
        // import pipe or the rebased destination. Ordinary project saves keep them.
        if (staticOnly) {
            if (line.startsWith("# ")) skippingRegisters = line == "# registers"
            if (skippingRegisters) continue
        }
        val isFirst = firstBodyLine
        if (firstBodyLine) firstBodyLine = false

        val start = firstNonWhitespaceIndex(line)
        if (start == line.length) {
            writer.appendLine(line)
            continue
        }

        // Fast-path by leading character: 99%+ of lines (f, af+, CCu, ax, s, etc.) cannot match
        // any replay filter or descriptor directive, avoiding trim() allocations and regex calls.
        val first = line[start]
        when (first) {
            '#' -> {
                val command = line.trim()
                if (command.startsWith("#!")) {
                    continue
                }
                if (command == DESCRIPTOR_NEUTRAL) {
                    if (isFirst) isLegacyScript = false
                    continue
                }
                if (command == "# functions") {
                    writeMaps(sourceFd)
                    beforeAnalysis = false
                }
                writer.appendLine(line)
            }
            '!' -> {
                continue
            }
            'w' -> {
                if (start + 2 < line.length && line[start + 1] == 'x' && line[start + 2].isWhitespace()) {
                    val command = line.trim()
                    if (CACHE_PATCH_COMMAND.matches(command)) {
                        filteredLegacyPatches = true
                        continue
                    }
                }
                writer.appendLine(line)
            }
            'e' -> {
                if (start + 1 < line.length && line[start + 1].isWhitespace()) {
                    val maybeCache = line.indexOf("io.cache", start + 2) >= 0
                    val maybeHook = line.indexOf("cmd.", start + 2) >= 0 || line.indexOf("cfg.debug", start + 2) >= 0
                    if (maybeCache || maybeHook) {
                        val command = line.trim()
                        if (maybeCache && CACHE_OPTION.matches(command)) {
                            filteredLegacyCacheOptions = true
                            continue
                        }
                        if (maybeHook && REPLAY_HOOK.matches(command)) {
                            continue
                        }
                    }
                }
                writer.appendLine(line)
            }
            '\'', '"' -> {
                val second = if (start + 1 < line.length) line[start + 1] else '\u0000'
                if (second == '!' || (second == '#' && start + 2 < line.length && line[start + 2] == '!')) {
                    continue
                } else if (second == 'w' && start + 3 < line.length && line[start + 2] == 'x' && line[start + 3].isWhitespace()) {
                    val command = line.trim()
                    if (CACHE_PATCH_COMMAND.matches(command)) {
                        filteredLegacyPatches = true
                        continue
                    }
                } else if (second == 'e' && start + 2 < line.length && line[start + 2].isWhitespace()) {
                    val maybeCache = line.indexOf("io.cache", start + 3) >= 0
                    val maybeHook = line.indexOf("cmd.", start + 3) >= 0 || line.indexOf("cfg.debug", start + 3) >= 0
                    if (maybeCache || maybeHook) {
                        val command = line.trim()
                        if (maybeCache && CACHE_OPTION.matches(command)) {
                            filteredLegacyCacheOptions = true
                            continue
                        }
                        if (maybeHook && REPLAY_HOOK.matches(command)) {
                            continue
                        }
                    }
                } else if (second == 'o') {
                    val command = line.trim()
                    if (beforeAnalysis) {
                        if (FD_SELECTION.matches(command) || REPLAY_OPEN.matches(command)) {
                            continue
                        }
                    } else {
                        check(!REPLAY_OPEN.matches(command) && !FD_SELECTION.matches(command)) {
                            "Project replay attempts to change descriptors after its analysis section starts"
                        }
                    }
                }
                writer.appendLine(line)
            }
            'o' -> {
                val second = if (start + 1 < line.length) line[start + 1] else '\u0000'
                if (second == '=' || second == 'n' || second == 'o' || second == 'm' || second == '+' || second == 'f' || second.isWhitespace()) {
                    val command = line.trim()
                    if (beforeAnalysis) {
                        val selectedFd = FD_SELECTION.matchEntire(command)
                        if (selectedFd != null) {
                            writeMaps(sourceFd ?: selectedFd.groupValues[1].toIntOrNull())
                            continue
                        }
                        val map = FD_MAP.matchEntire(command)
                        if (map != null) {
                            maps += map
                            continue
                        }
                        if (REPLAY_OPEN.matches(command) || command.startsWith("om \$d ")) {
                            continue
                        }
                    } else {
                        check(!REPLAY_OPEN.matches(command) && !FD_SELECTION.matches(command)) {
                            "Project replay attempts to change descriptors after its analysis section starts"
                        }
                    }
                }
                writer.appendLine(line)
            }
            'p' -> {
                if (beforeAnalysis && start + 3 < line.length) {
                    val second = line[start + 1]
                    if (second == 'u' || second == 'o') {
                        val command = line.trim()
                        if (command.startsWith("pushd ") || command == "popd") {
                            continue
                        }
                    }
                }
                writer.appendLine(line)
            }
            else -> {
                if (line.indexOf(';', start) >= 0) {
                    val chained = line.substring(start).split(';')
                    if (chained.drop(1).any { seg ->
                            val t = seg.trim()
                            REPLAY_SHELL.matches(t) || CACHE_PATCH_COMMAND.matches(t) ||
                                CACHE_OPTION.matches(t) || REPLAY_HOOK.matches(t) ||
                                REPLAY_OPEN.matches(t) || FD_SELECTION.matches(t)
                        }
                    ) {
                        continue
                    }
                }
                writer.appendLine(line)
            }
        }
    }
    writeMaps(sourceFd)
    return ProjectReplayReport(
        isLegacyScript = isLegacyScript,
        filteredLegacyPatches = filteredLegacyPatches,
        filteredLegacyCacheOptions = filteredLegacyCacheOptions
    )
}

private val CACHE_PATCH_COMMAND = Regex("^['\"]?wx\\s+.*$")
private val CACHE_OPTION = Regex("^['\"]?e\\s+io\\.cache(?:\\.[a-z]+)?\\s*=.*$")
