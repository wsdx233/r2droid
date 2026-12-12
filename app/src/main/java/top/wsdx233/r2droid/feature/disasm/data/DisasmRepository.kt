package top.wsdx233.r2droid.feature.disasm.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.wsdx233.r2droid.core.data.model.DisasmInstruction
import top.wsdx233.r2droid.core.data.model.FunctionDetailInfo
import top.wsdx233.r2droid.core.data.model.FunctionVariable
import top.wsdx233.r2droid.core.data.model.FunctionVariablesData
import top.wsdx233.r2droid.core.data.model.FunctionXref
import top.wsdx233.r2droid.core.data.model.Xref
import top.wsdx233.r2droid.core.data.model.XrefWithDisasm
import top.wsdx233.r2droid.core.data.model.XrefsData
import top.wsdx233.r2droid.core.data.source.R2DataSource
import top.wsdx233.r2droid.feature.project.data.EditRecorder
import top.wsdx233.r2droid.feature.project.data.EditJournal
import top.wsdx233.r2droid.feature.project.data.ProjectEdit
import top.wsdx233.r2droid.feature.project.data.ProjectEdit.Kind
import top.wsdx233.r2droid.feature.project.data.editedFunction
import top.wsdx233.r2droid.feature.project.data.entryAddress
import top.wsdx233.r2droid.feature.project.data.prepareIndexedReferences
import top.wsdx233.r2droid.util.ProgressiveAnalysis
import top.wsdx233.r2droid.util.R2PipeManager
import top.wsdx233.r2droid.util.R2Sanitizer
import top.wsdx233.r2droid.util.optUnsignedLong
import top.wsdx233.r2droid.util.suspendRunCatching

import javax.inject.Inject
class DisasmRepository @Inject constructor(private val r2DataSource: R2DataSource) {

    suspend fun getDisassembly(offset: Long, count: Int): Result<List<DisasmInstruction>> =
        getDisassembly(offset, count, r2DataSource::executeJson, r2DataSource::execute)

    internal suspend fun getDisassembly(session: R2PipeManager.R2Session, offset: Long, count: Int, annotations: DisasmAnnotations): Result<List<DisasmInstruction>> =
        getDisassembly(offset, count,
            { R2PipeManager.execute(session, it, markDirty = false) },
            { R2PipeManager.execute(session, it, markDirty = false) }, annotations)

    internal suspend fun loadAnnotations(session: R2PipeManager.R2Session): DisasmAnnotations = withContext(Dispatchers.Default) {
        DisasmAnnotations.load { R2PipeManager.execute(session, it, markDirty = false).getOrDefault("") }
    }

    private suspend fun getDisassembly(
        offset: Long, count: Int,
        executeJson: suspend (String) -> Result<String>,
        execute: suspend (String) -> Result<String>,
        annotations: DisasmAnnotations = DisasmAnnotations.Empty
    ): Result<List<DisasmInstruction>> = withContext(Dispatchers.Default) {
        try {
            // R2 serializes the pipe itself; only CPU parsing/model construction moves off Main.
            val start = annotations.rowStart(offset)
            val output = executeJson("pdj $count @ ${start.toHexAddr()}").getOrThrow()
            currentCoroutineContext().ensureActive()
            val list = if (output.isBlank()) emptyList() else {
                val jsonArray = R2Sanitizer.parseJsonArray(output)
                List(jsonArray.length()) { i ->
                    currentCoroutineContext().ensureActive()
                    DisasmInstruction.fromJson(jsonArray.getJSONObject(i))
                }
            }
            val annotated = annotations.render(list) { addr, size -> execute("p8 $size @ ${addr.toHexAddr()}").getOrThrow().trim() }
            Result.success(resolveStringRefs(annotated, execute))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /**
     * Resolve STRN refs: fetch string content at ref addresses and append to instruction comments.
     */
    private suspend fun resolveStringRefs(
        instructions: List<DisasmInstruction>,
        execute: suspend (String) -> Result<String>
    ): List<DisasmInstruction> {
        val strnAddrs = instructions.flatMap { instr ->
            instr.refs.filter { it.type == "STRN" }.map { it.addr }
        }.distinct()
        if (strnAddrs.isEmpty()) return instructions

        // Fetch string for each unique STRN address
        val stringMap = mutableMapOf<Long, String>()
        for (addr in strnAddrs) {
            try {
                currentCoroutineContext().ensureActive()
                val result = execute("ps @ ${addr.toHexAddr()}")
                val str = result.getOrThrow().trim()
                if (!str.isNullOrEmpty()) stringMap[addr] = str
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {}
        }
        if (stringMap.isEmpty()) return instructions

        return instructions.map { instr ->
            val strnRefs = instr.refs.filter { it.type == "STRN" && stringMap.containsKey(it.addr) }
            if (strnRefs.isEmpty()) return@map instr
            val refStr = strnRefs.joinToString(" ; ") { "\"${stringMap[it.addr]}\"" }
            val newComment = if (instr.comment.isNullOrEmpty()) refStr else "${instr.comment} ; $refStr"
            instr.copy(comment = newComment)
        }
    }

    suspend fun getXrefs(addr: Long): Result<XrefsData> {
        prepareIndexedReferences(addr)
        return runCatching {
            val hexAddr = addr.toHexAddr()
            // Get refs FROM current address (axfj)
            val axfResult = r2DataSource.executeJson("axfj @ $hexAddr")
            val refsFrom = mutableListOf<XrefWithDisasm>()
            if (axfResult.isSuccess) {
                val output = axfResult.getOrDefault("")
                if (output.isNotBlank()) {
                    val jsonArray = R2Sanitizer.parseJsonArray(output)
                    for (i in 0 until jsonArray.length()) {
                        val json = jsonArray.getJSONObject(i)
                        val toAddr = json.optUnsignedLong("to", 0L)
                        val fcnName = getFunctionNameForAddress(toAddr)
                        val xref = Xref(
                            type = json.optString("type", ""),
                            from = json.optUnsignedLong("from", 0L),
                            to = toAddr,
                            opcode = json.optString("opcode", ""),
                            fcnName = fcnName,
                            refName = ""
                        )
                        val disasmInfo = getDisasmForAddress(xref.to)
                        refsFrom.add(XrefWithDisasm(
                            xref = xref,
                            disasm = disasmInfo.first,
                            instrType = disasmInfo.second,
                            bytes = disasmInfo.third
                        ))
                    }
                }
            }
            
            // Get refs TO current address (axtj)
            val axtResult = r2DataSource.executeJson("axtj @ $hexAddr")
            val refsTo = mutableListOf<XrefWithDisasm>()
            if (axtResult.isSuccess) {
                val output = axtResult.getOrDefault("")
                if (output.isNotBlank()) {
                    val jsonArray = R2Sanitizer.parseJsonArray(output)
                    for (i in 0 until jsonArray.length()) {
                        val json = jsonArray.getJSONObject(i)
                        val xref = Xref(
                            type = json.optString("type", ""),
                            from = json.optUnsignedLong("from", 0L),
                            to = addr, 
                            opcode = json.optString("opcode", ""),
                            fcnName = json.optString("fcn_name", ""),
                            refName = json.optString("refname", "")
                        )
                        val disasmInfo = getDisasmForAddress(xref.from)
                        refsTo.add(XrefWithDisasm(
                            xref = xref,
                            disasm = disasmInfo.first,
                            instrType = disasmInfo.second,
                            bytes = disasmInfo.third
                        ))
                    }
                }
            }
            
            XrefsData(refsFrom = refsFrom, refsTo = refsTo)
        }
    }

    private suspend fun getDisasmForAddress(addr: Long): Triple<String, String, String> {
        return try {
            val result = r2DataSource.executeJson("pdj 1 @ ${addr.toHexAddr()}")
            if (result.isSuccess) {
                val output = result.getOrDefault("")
                if (output.isNotBlank()) {
                    val jsonArray = R2Sanitizer.parseJsonArray(output)
                    if (jsonArray.length() > 0) {
                        val json = jsonArray.getJSONObject(0)
                        return Triple(
                            json.optString("disasm", json.optString("opcode", "")),
                            json.optString("type", ""),
                            json.optString("bytes", "")
                        )
                    }
                }
            }
            Triple("", "", "")
        } catch (e: Exception) {
            Triple("", "", "")
        }
    }

    // === Function Operations ===

    internal suspend fun analyzeFunction(target: R2PipeManager.ActiveTarget, addr: Long): Result<String> = suspendRunCatching {
        val progressive = R2PipeManager.activeSession()?.progressiveAnalysis?.enabled == true
        target.checkedTransaction("Analyze function", markDirty = true) { command ->
            val index = target.analysisIndex
            val recreated = index != null && EditJournal.isFunctionDeleted(index, addr)
            if (recreated) target.ensureFunction(addr, command)
            val edit = ProjectEdit(Kind.FUNCTION_RECREATE, addr)
            val output = command(if (recreated || progressive) edit.literalCommand() else "af @ ${addr.toHexAddr()}")
            if (recreated) {
                val function = editedFunction(command, addr)
                check(function.entryAddress() == addr) { "Radare2 did not recreate the function at this address." }
                EditRecorder(index, target::markDirty).record(edit, name = function.getString("name"), size = function.getLong("size"))
            }
            output
        }
    }

    suspend fun getFunctionDetail(addr: Long): Result<FunctionDetailInfo?> {
        return r2DataSource.executeJson("afij @ ${addr.toHexAddr()}").mapCatching { output ->
            if (output.isBlank() || output == "[]") return@mapCatching null
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            if (jsonArray.length() > 0) {
                FunctionDetailInfo.fromJson(jsonArray.getJSONObject(0))
            } else null
        }
    }

    suspend fun getFunctionXrefs(addr: Long): Result<List<FunctionXref>> {
        return r2DataSource.executeJson("afxj @ ${addr.toHexAddr()}").mapCatching { output ->
            if (output.isBlank() || output == "[]") return@mapCatching emptyList()
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            val list = mutableListOf<FunctionXref>()
            for (i in 0 until jsonArray.length()) {
                list.add(FunctionXref.fromJson(jsonArray.getJSONObject(i)))
            }
            list
        }
    }

    suspend fun getFunctionVariables(addr: Long): Result<FunctionVariablesData> {
        return r2DataSource.executeJson("afvj @ ${addr.toHexAddr()}").mapCatching { output ->
            if (output.isBlank() || output == "{}") return@mapCatching FunctionVariablesData()
            val json = R2Sanitizer.parseJsonObject(output)
            fun parseVarArray(key: String, storage: String): List<FunctionVariable> {
                val arr = json.optJSONArray(key) ?: return emptyList()
                val list = mutableListOf<FunctionVariable>()
                for (i in 0 until arr.length()) {
                    list.add(FunctionVariable.fromJson(arr.getJSONObject(i), storage))
                }
                return list
            }
            FunctionVariablesData(
                reg = parseVarArray("reg", "reg"),
                sp = parseVarArray("sp", "sp"),
                bp = parseVarArray("bp", "bp")
            )
        }
    }

    internal suspend fun writeComment(target: R2PipeManager.ActiveTarget, addr: Long, comment: String): Result<String> =
        suspendRunCatching {
            val edit = ProjectEdit(Kind.COMMENT, addr, comment)
            val command = edit.literalCommand()
            target.checkedTransaction("Set comment", markDirty = true) { run ->
                val output = run(command)
                EditRecorder(target.analysisIndex, target::markDirty).record(edit)
                output
            }
        }

    internal suspend fun renameFunction(target: R2PipeManager.ActiveTarget, addr: Long, newName: String): Result<String> =
        editFunction(target, ProjectEdit(Kind.FUNCTION_NAME, addr, newName.trim()))

    internal suspend fun renameFunctionVariable(target: R2PipeManager.ActiveTarget, addr: Long, newName: String, oldName: String): Result<String> =
        editFunction(target, ProjectEdit(Kind.VARIABLE_NAME, addr, newName.trim(), oldName.trim()))

    internal suspend fun retypeFunctionVariable(target: R2PipeManager.ActiveTarget, addr: Long, varName: String, newType: String): Result<String> =
        editFunction(target, ProjectEdit(Kind.VARIABLE_TYPE, addr, varName.trim(), newType.trim().trim('"').trim()))

    internal suspend fun setFunctionSignature(target: R2PipeManager.ActiveTarget, addr: Long, signature: String): Result<String> =
        editFunction(target, ProjectEdit(Kind.SIGNATURE, addr, signature.replace('\r', ' ').replace('\n', ' ').trim().trimEnd(';').trim()))

    internal suspend fun setFunctionCallingConvention(target: R2PipeManager.ActiveTarget, addr: Long, callingConvention: String): Result<String> =
        editFunction(target, ProjectEdit(Kind.CALLING_CONVENTION, addr, callingConvention.trim()))

    suspend fun getAvailableCallingConventions(): Result<List<top.wsdx233.r2droid.feature.types.data.CallingConventionInfo>> {
        return top.wsdx233.r2droid.util.suspendRunCatching {
            val tccj = r2DataSource.executeJson("tccj").getOrDefault("")
            val parsed = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTccj(tccj)
            if (parsed.isNotEmpty()) return@suspendRunCatching parsed
            val afcl = r2DataSource.execute("afcl").getOrDefault("")
            top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseAfclFallback(afcl)
        }
    }

    suspend fun getAvailableTypeSuggestions(): Result<List<String>> {
        return top.wsdx233.r2droid.util.suspendRunCatching {
            val tsj = r2DataSource.executeJson("tsj").getOrDefault("[]")
            val tej = r2DataSource.executeJson("tej").getOrDefault("{}")
            val tuj = r2DataSource.executeJson("tuj").getOrDefault("[]")
            val ttj = r2DataSource.executeJson("ttj").getOrDefault("{}")
            val tj = r2DataSource.executeJson("tj").getOrDefault("{}")
            val snapshot = top.wsdx233.r2droid.feature.types.data.LocalTypesSnapshot(
                structs = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTsj(tsj),
                enums = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTej(tej),
                unions = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTuj(tuj),
                typedefs = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTtj(ttj),
                primitives = top.wsdx233.r2droid.feature.types.data.TypesJsonParser.parseTj(tj)
            )
            snapshot.allTypeSuggestions()
        }
    }

    private suspend fun editFunction(target: R2PipeManager.ActiveTarget, request: ProjectEdit): Result<String> = suspendRunCatching {
        target.checkedTransaction("Edit function", markDirty = true) { command ->
            target.ensureFunction(request.address, command)
            val entry = editedFunction(command, request.address).entryAddress()
            val edit = request.copy(address = entry)
            val output = command(edit.literalCommand())
            val currentName = when (edit.kind) {
                Kind.FUNCTION_NAME, Kind.SIGNATURE -> {
                    val actual = editedFunction(command, entry).optString("name")
                    if (edit.kind == Kind.FUNCTION_NAME) check(actual == edit.value) { "Radare2 did not rename the function." }
                    actual.takeIf(String::isNotEmpty)
                }
                Kind.VARIABLE_NAME -> {
                    val names = command("afvn @ ${entry.toHexAddr()}").lineSequence().map(String::trim).toSet()
                    check(edit.value in names && (edit.value == edit.extra || edit.extra !in names)) {
                        "Radare2 did not rename the variable."
                    }
                    null
                }
                else -> null
            }
            EditRecorder(target.analysisIndex, target::markDirty).record(edit, name = currentName)
            output
        }
    }

    private fun Long.toHexAddr(): String = "0x${toULong().toString(16)}"

    suspend fun getInstructionDetail(addr: Long): Result<top.wsdx233.r2droid.core.data.model.InstructionDetail?> {
        return r2DataSource.executeJson("aoj @ ${addr.toHexAddr()}").mapCatching { output ->
            if (output.isBlank() || output == "[]") return@mapCatching null
            val jsonArray = R2Sanitizer.parseJsonArray(output)
            if (jsonArray.length() > 0) {
                top.wsdx233.r2droid.core.data.model.InstructionDetail.fromJson(jsonArray.getJSONObject(0))
            } else null
        }
    }

    private suspend fun getFunctionNameForAddress(addr: Long): String {
        return try {
            val result = r2DataSource.executeJson("afij @ ${addr.toHexAddr()}")
            if (result.isSuccess) {
                val output = result.getOrDefault("")
                if (output.isNotBlank() && output != "[]") {
                    val jsonArray = R2Sanitizer.parseJsonArray(output)
                    if (jsonArray.length() > 0) {
                        val json = jsonArray.getJSONObject(0)
                        return json.optString("name", "")
                    }
                }
            }
            ""
        } catch (e: Exception) {
            ""
        }
    }
}
