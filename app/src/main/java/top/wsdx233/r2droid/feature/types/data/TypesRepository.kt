package top.wsdx233.r2droid.feature.types.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.radare.r2pipe.kotlin.R2PipeSession
import top.wsdx233.r2droid.feature.project.data.EditRecorder
import top.wsdx233.r2droid.feature.project.data.ProjectEdit
import top.wsdx233.r2droid.feature.project.data.ProjectEdit.Kind
import top.wsdx233.r2droid.util.R2PipeManager
import top.wsdx233.r2droid.util.suspendRunCatching
import java.io.File
import java.util.UUID

/**
 * Captured command runner scoped to one active radare2 session.
 * Mirrors [top.wsdx233.r2droid.feature.annotations.AnnotationSession] so type operations
 * never accidentally bleed across drawer switches or reconnects, and stay 100% unit-testable.
 */
internal interface TypesCommandSession {
    suspend fun <T> transaction(operation: String, markDirty: Boolean, block: ((String) -> String) -> T): T
    suspend fun executeRaw(command: String, markDirty: Boolean = false, includeStderr: Boolean = false): String
    suspend fun <T> edit(operation: String, block: ((String) -> String, EditRecorder) -> T): T =
        transaction(operation, true) { block(it, EditRecorder(null)) }

    companion object {
        fun capture(expected: R2PipeSession? = null): TypesCommandSession? {
            val target = R2PipeManager.captureActiveTarget(expected) ?: return null
            return object : TypesCommandSession {
                override suspend fun <T> transaction(
                    operation: String,
                    markDirty: Boolean,
                    block: ((String) -> String) -> T
                ): T = target.checkedTransaction(operation, markDirty, block)

                override suspend fun <T> edit(operation: String, block: ((String) -> String, EditRecorder) -> T): T =
                    target.checkedTransaction(operation, markDirty = true) { command ->
                        block(command, EditRecorder(target.analysisIndex, target::markDirty))
                    }

                override suspend fun executeRaw(
                    command: String,
                    markDirty: Boolean,
                    includeStderr: Boolean
                ): String = target.execute(command, markDirty = markDirty, includeStderr = includeStderr).getOrThrow()
            }
        }
    }
}

internal object TypesRepository {

    private val typeNamePattern = Regex("^[^;@~|`'\"<>\\$()#\\r\\n\\u0000-\\u001f\\u007f]{1,256}$")
    private val deleteTargetPattern = Regex("^[^;@~|`'\"<>\\$()#\\*\\r\\n\\u0000-\\u001f\\u007f]{1,256}$")
    private val whitespaceRuns = Regex("\\s+")

    suspend fun loadSnapshot(session: TypesCommandSession): LocalTypesSnapshot =
        withContext(Dispatchers.Default) {
            val (tsj, tej, tuj, ttj, tl, tj) = session.transaction("Load local types", markDirty = false) { cmd ->
                RawTypesPayload(
                    tsj = cmd("tsj").ifBlank { "[]" },
                    tej = cmd("tej").ifBlank { "{}" },
                    tuj = cmd("tuj").ifBlank { "[]" },
                    ttj = cmd("ttj").ifBlank { "{}" },
                    tl = cmd("tl"),
                    tj = cmd("tj").ifBlank { "{}" }
                )
            }
            LocalTypesSnapshot(
                structs = TypesJsonParser.parseTsj(tsj),
                enums = TypesJsonParser.parseTej(tej),
                unions = TypesJsonParser.parseTuj(tuj),
                typedefs = TypesJsonParser.parseTtj(ttj),
                links = TypesJsonParser.parseTl(tl),
                primitives = TypesJsonParser.parseTj(tj)
            )
        }

    suspend fun getTypeCDefinition(
        session: TypesCommandSession,
        kind: EditableTypeKind,
        name: String
    ): String {
        val trimmed = name.trim()
        require(deleteTargetPattern.matches(trimmed)) { "Invalid type name." }
        val cmdName = when (kind) {
            EditableTypeKind.STRUCT -> "tsc"
            EditableTypeKind.UNION -> "tuc"
            EditableTypeKind.ENUM -> "tec"
            EditableTypeKind.TYPEDEF -> "ttc"
        }
        return session.transaction("Read C definition", markDirty = false) { cmd ->
            cmd("$cmdName $trimmed").trim()
        }
    }

    /**
     * Parses C type declarations via `'td ...`, falling back to a temporary `.h` file
     * with `'to <path>` when the input contains C preprocessor directives (`#define`, `#include`, etc.).
     */
    suspend fun defineFromC(
        session: TypesCommandSession,
        cCode: String,
        cacheDir: File? = null
    ) {
        val trimmed = cCode.trim()
        require(trimmed.isNotEmpty()) { "Enter a C type declaration." }

        if (TypesJsonParser.hasPreprocessorDirectives(trimmed) && cacheDir != null) {
            val tmpDir = File(cacheDir, "types_tmp").apply { mkdirs() }
            val tmpFile = File(tmpDir, "decl_${UUID.randomUUID().toString().take(8)}.h")
            try {
                withContext(Dispatchers.IO) { tmpFile.writeText(trimmed) }
                importHeaderFile(session, tmpFile.absolutePath)
            } finally {
                runCatching { tmpFile.delete() }
            }
            return
        }

        val command = TypesJsonParser.buildTdCommand(trimmed)
        val edit = ProjectEdit(Kind.TYPE_DEFINE, value = command.removePrefix("'td "))
        session.edit("Define C type") { cmd, journal ->
            cmd(if (journal.enabled) edit.literalCommand() else command)
            journal.record(edit)
        }
    }

    suspend fun importHeaderFile(session: TypesCommandSession, filePath: String) {
        val cleanPath = filePath.trim()
        require(cleanPath.isNotEmpty()) { "Header file path cannot be empty." }
        require(cleanPath.none { it == '\n' || it == '\r' || it.isISOControl() }) {
            "Header file path contains invalid characters."
        }
        session.edit("Import header file") { cmd, journal ->
            val before = if (journal.enabled) exportedDeclarations(cmd) else emptySet()
            cmd("'to $cleanPath")
            if (journal.enabled) journal.recordAll(importedDeclarations(cmd, before))
        }
    }

    /**
     * Replaces an existing type definition atomically: deletes old definition, parses new C code,
     * and automatically restores the previous C declaration if radare2 reports a parse error.
     */
    suspend fun updateTypeCDefinition(
        session: TypesCommandSession,
        originalName: String,
        previousC: String,
        newC: String,
        cacheDir: File? = null
    ) {
        val trimmedName = originalName.trim()
        require(deleteTargetPattern.matches(trimmedName)) { "Invalid type name." }
        val trimmedNew = newC.trim()
        require(trimmedNew.isNotEmpty()) { "C definition cannot be empty." }

        var tmpFile: File? = null
        try {
            val applyCmd = if (cacheDir != null && TypesJsonParser.hasPreprocessorDirectives(trimmedNew)) {
                val tmpDir = File(cacheDir, "types_tmp").apply { mkdirs() }
                File(tmpDir, "edit_${UUID.randomUUID().toString().take(8)}.h").also { file ->
                    tmpFile = file
                    withContext(Dispatchers.IO) { file.writeText(trimmedNew) }
                }.let { "'to ${it.absolutePath}" }
            } else {
                TypesJsonParser.buildTdCommand(trimmedNew)
            }

            val delete = ProjectEdit(Kind.TYPE_DELETE, value = trimmedName)
            session.edit("Edit type $trimmedName") { cmd, journal ->
                val definition = if (tmpFile == null) ProjectEdit(Kind.TYPE_DEFINE, value = applyCmd.removePrefix("'td ")) else null
                val command = if (definition != null && journal.enabled) definition.literalCommand() else applyCmd
                cmd(if (journal.enabled) delete.literalCommand() else "t- $trimmedName")
                val before = try {
                    val previous = if (definition == null && journal.enabled) exportedDeclarations(cmd) else emptySet()
                    cmd(command)
                    previous
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Best-effort rollback so syntax errors never destroy an existing type.
                    if (previousC.isNotBlank()) {
                        runCatching { cmd(TypesJsonParser.buildTdCommand(previousC)) }
                    }
                    throw e
                }
                if (journal.enabled) journal.recordAll(listOf(delete) +
                    if (definition != null) listOf(definition) else importedDeclarations(cmd, before))
            }
        } finally {
            tmpFile?.let { runCatching { it.delete() } }
        }
    }

    suspend fun deleteType(session: TypesCommandSession, name: String) {
        val trimmed = name.trim()
        require(deleteTargetPattern.matches(trimmed)) { "Invalid type name." }
        val edit = ProjectEdit(Kind.TYPE_DELETE, value = trimmed)
        session.edit("Delete type $trimmed") { cmd, journal ->
            cmd(edit.literalCommand())
            journal.record(edit)
        }
    }

    /**
     * Links a loaded type to an address using `tl <typename> = 0x<hex>`.
     * Note: radare2's `tl` handler logs `ERROR: Cannot find any function here` to stderr
     * when linking at a data address even after `r_anal_types_set_link` has succeeded.
     * We therefore execute raw and verify actual failure messages / link state instead.
     */
    suspend fun linkTypeToAddress(
        session: TypesCommandSession,
        typeName: String,
        address: Long
    ) {
        val cleanType = typeName.trim()
        require(typeNamePattern.matches(cleanType)) { "Choose a valid type name." }
        val hexAddr = "0x${address.toULong().toString(16)}"
        val edit = ProjectEdit(Kind.TYPE_LINK, address, cleanType)
        session.edit("Link type at $hexAddr") { cmd, journal ->
            val output = try {
                cmd(edit.literalCommand())
            } catch (e: IllegalStateException) {
                val diagnostic = e.message.orEmpty()
                // Native tl commits the link before attempting function type propagation.
                if (!diagnostic.endsWith("Cannot find any function here") && !diagnostic.endsWith("Multiple functions found in here")) throw e
                ""
            }
            val lowered = output.lowercase()
            if ("unknown type" in lowered) error("Unknown type '$cleanType'. Define or import it first.")
            if ("address is invalid" in lowered) error("Invalid target address $hexAddr.")
            val normalizedTarget = cleanType.replace(whitespaceRuns, " ").replace(" *", "*")
            val links = TypesJsonParser.parseTl(cmd("tl"))
            check(links.any {
                it.address == address && it.typeName.replace(whitespaceRuns, " ").replace(" *", "*") == normalizedTarget
            }) { "Radare2 could not link '$cleanType' at $hexAddr." }
            journal.record(edit)
        }
    }

    suspend fun unlinkAddress(session: TypesCommandSession, address: Long) {
        val hexAddr = "0x${address.toULong().toString(16)}"
        val edit = ProjectEdit(Kind.TYPE_UNLINK, address)
        session.edit("Unlink type at $hexAddr") { cmd, journal ->
            cmd(edit.literalCommand())
            journal.record(edit)
        }
    }

    suspend fun previewTypeAtAddress(
        session: TypesCommandSession,
        typeName: String,
        address: Long
    ): String {
        val cleanType = typeName.trim()
        require(typeNamePattern.matches(cleanType)) { "Invalid type name." }
        val hexAddr = "0x${address.toULong().toString(16)}"
        return session.executeRaw("tp $cleanType @ $hexAddr", markDirty = false).trimIndent().trimEnd()
    }

    suspend fun loadCallingConventions(session: TypesCommandSession): List<CallingConventionInfo> {
        val rawJson = suspendRunCatching {
            session.executeRaw("tccj", markDirty = false)
        }.getOrDefault("")
        val parsed = TypesJsonParser.parseTccj(rawJson)
        if (parsed.isNotEmpty()) return parsed
        val rawList = suspendRunCatching {
            session.executeRaw("afcl", markDirty = false)
        }.getOrDefault("")
        return TypesJsonParser.parseAfclFallback(rawList)
    }

    private fun exportedDeclarations(command: (String) -> String): Set<String> = TypesJsonParser.splitExportedDeclarations(command("tc"))

    private fun importedDeclarations(command: (String) -> String, before: Set<String>): List<ProjectEdit> {
        val added = exportedDeclarations(command).filterNot(before::contains)
        if (added.isEmpty()) return emptyList()
        // Store the resolved declarations, not the header path or its preprocessor directives.
        // Keep all related declarations together so the same parser sees the complete import.
        return listOf(ProjectEdit(Kind.TYPE_DEFINE, value = added.joinToString(" ")).also { it.literalCommand() })
    }

    private data class RawTypesPayload(
        val tsj: String,
        val tej: String,
        val tuj: String,
        val ttj: String,
        val tl: String,
        val tj: String
    )
}
