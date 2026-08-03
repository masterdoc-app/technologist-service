package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("pro.masterdoc.technologist.agents")

@Serializable
data class DocumentValidationRequest(val documentId: String, val siteId: String, val assetId: String? = null)

@Serializable
sealed class DocumentValidationResult {
    @Serializable
    data object Ok : DocumentValidationResult()

    @Serializable
    data class Reject(val explanation: String) : DocumentValidationResult()

    @Serializable
    data class NeedsReplace(val explanation: String, val obsoleteDocumentIds: List<String>) : DocumentValidationResult()
}

@Serializable
data class ReplaceConfirmationRequest(val documentId: String, val obsoleteDocumentIds: List<String>)

@Serializable
data class EquipmentCardRequest(val documentId: String, val siteId: String, val assetId: String)

@Serializable
data class EquipmentCardResult(val draftAssetId: String, val asset: JsonObject)

interface McpToolClient {
    suspend fun call(orgId: String, tool: String, argumentsJson: String): String
}

private val documentMcpTools =
    setOf(
        "get_document_meta",
        "get_document",
        "get_document_text",
        "list_asset_documents",
        "get_asset",
        "find_documents_by_sha256",
        "delete_document",
    )

private val maintenanceMcpTools =
    setOf(
        "create_draft_maintenance_map",
        "update_draft_maintenance_map",
    )

/** Routes document, maintenance-map, and asset tools to their owning MCP services. */
class RoutingMcpToolClient(
    private val technologist: McpToolClient,
    private val document: McpToolClient,
    private val maintenance: McpToolClient,
) : McpToolClient {
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        val client =
            when (tool) {
                in documentMcpTools -> document
                in maintenanceMcpTools -> maintenance
                else -> technologist
            }
        return client.call(orgId, tool, argumentsJson)
    }
}

class HttpMcpToolClient(private val http: HttpClient, private val baseUrl: String) : McpToolClient {
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        val argsJson = argumentsJson.ifBlank { "{}" }
        log.info("event=mcp_call orgId={} tool={} baseUrl={}", orgId, tool, baseUrl)
        val response =
            http.post("$baseUrl/mcp/tools/call") {
                header("X-Org-Id", orgId)
                contentType(ContentType.Application.Json)
                setBody("""{"name":${JsonPrimitive(tool)},"arguments":$argsJson}""")
            }
        val body = response.bodyAsText()
        val ok = response.status.value in 200..299 && !body.contains("\"ok\":false")
        if (ok) {
            log.info("event=mcp_ok orgId={} tool={} httpStatus={} bodyChars={}", orgId, tool, response.status.value, body.length)
        } else {
            log.warn(
                "event=mcp_fail orgId={} tool={} httpStatus={} body={}",
                orgId,
                tool,
                response.status.value,
                body.take(400),
            )
        }
        return body
    }
}

internal fun mcpCallSucceeded(body: String): Boolean =
    runCatching {
        val obj = Json.parseToJsonElement(body).jsonObject
        obj["ok"]?.jsonPrimitive?.contentOrNull != "false" && !body.contains("\"ok\":false")
    }.getOrDefault(!body.contains("\"ok\":false"))


data class LlmToolCall(val name: String, val arguments: String, val id: String = name)
data class LlmRequest(
    val system: String,
    val tools: Set<String> = emptySet(),
    val toolResults: List<String> = emptyList(),
)
data class LlmResponse(val content: String, val toolCalls: List<LlmToolCall> = emptyList())

interface LlmClient {
    suspend fun complete(request: LlmRequest): LlmResponse
}

class OpenRouterClient(
    private val http: HttpClient,
    private val apiKey: String,
    private val model: String,
) : LlmClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun complete(request: LlmRequest): LlmResponse {
        require(apiKey.isNotBlank()) { "OPENROUTER_API_KEY is not configured" }
        log.info(
            "event=openrouter_request model={} tools={} priorToolResults={}",
            model,
            request.tools.joinToString(","),
            request.toolResults.size,
        )
        val body =
            buildJsonObject {
                put("model", model)
                put(
                    "messages",
                    buildJsonArray {
                        add(buildJsonObject { put("role", "user"); put("content", request.system) })
                        request.toolResults.forEach { result ->
                            add(buildJsonObject { put("role", "user"); put("content", "MCP tool result: $result. Continue with the task.") })
                        }
                    },
                )
                put(
                    "tools",
                    buildJsonArray {
                        request.tools.forEach { name ->
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", name)
                                            put("description", toolDescription(name))
                                            put("parameters", toolParameters(name))
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
            }
        val response =
            http.post("https://openrouter.ai/api/v1/chat/completions") {
                header("Authorization", "Bearer $apiKey")
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        val responseText = response.bodyAsText()
        if (response.status.value !in 200..299) {
            log.error("event=openrouter_fail httpStatus={} body={}", response.status.value, responseText.take(500))
            error("OpenRouter returned ${response.status.value}: $responseText")
        }
        val message = json.parseToJsonElement(responseText).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
        val calls =
            message["tool_calls"]?.jsonArray?.map { call ->
                val function = call.jsonObject["function"]!!.jsonObject
                LlmToolCall(function["name"]!!.jsonPrimitive.content, function["arguments"]!!.jsonPrimitive.content, call.jsonObject["id"]!!.jsonPrimitive.content)
            }.orEmpty()
        val contentText = messageContentText(message["content"])
        log.info(
            "event=openrouter_ok httpStatus={} toolCalls={} contentChars={}",
            response.status.value,
            calls.joinToString(",") { it.name }.ifEmpty { "-" },
            contentText.length,
        )
        return LlmResponse(contentText, calls)
    }
}

private fun messageContentText(content: JsonElement?): String =
    when (content) {
        null, JsonNull -> ""
        is JsonPrimitive -> content.contentOrNull.orEmpty().let { if (it == "null") "" else it }
        else -> content.toString()
    }

private fun toolDescription(name: String): String =
    when (name) {
        "get_document_meta", "get_document" -> "Read metadata for a document by documentId."
        "get_document_text" -> "Read extracted text for a document by documentId; use offset and limit for chunks."
        "list_asset_documents" -> "List documents attached to an asset by assetId."
        "get_asset" -> "Read an asset card by assetId."
        "find_documents_by_sha256" -> "Find documents in the org by sha256 hex digest."
        "create_draft_asset" -> "Create a draft equipment asset (name, siteId, documentIds required)."
        "update_draft_asset" -> "Update an existing draft equipment asset by assetId."
        "create_draft_maintenance_map" -> "Create a draft PPR maintenance map for an existing assetId."
        "delete_document" -> "Delete a document by documentId."
        else -> "Call $name using its MCP arguments."
    }

private fun toolParameters(name: String): JsonObject =
    when (name) {
        "get_document_meta", "get_document", "delete_document" ->
            objectParams(required = listOf("documentId"), props = mapOf("documentId" to "string"))
        "get_document_text" ->
            objectParams(
                required = listOf("documentId"),
                props = mapOf("documentId" to "string", "offset" to "integer", "limit" to "integer"),
            )
        "list_asset_documents", "get_asset" ->
            objectParams(required = listOf("assetId"), props = mapOf("assetId" to "string"))
        "find_documents_by_sha256" ->
            objectParams(required = listOf("sha256"), props = mapOf("sha256" to "string"))
        "create_draft_asset" ->
            objectParams(
                required = listOf("name", "siteId", "documentIds"),
                props = mapOf("name" to "string", "siteId" to "string", "documentIds" to "array"),
            )
        "update_draft_asset" ->
            objectParams(
                required = listOf("assetId"),
                props = mapOf(
                    "assetId" to "string",
                    "name" to "string",
                    "inventoryNo" to "string",
                    "category" to "string",
                    "description" to "string",
                    "documentIds" to "array",
                ),
            )
        "create_draft_maintenance_map" ->
            objectParams(
                required = listOf("assetId", "title", "items"),
                props = mapOf("assetId" to "string", "title" to "string", "items" to "array"),
            )
        else -> buildJsonObject { put("type", "object") }
    }

private fun objectParams(required: List<String>, props: Map<String, String>): JsonObject =
    buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                props.forEach { (key, type) ->
                    put(key, buildJsonObject { put("type", type) })
                }
            },
        )
        put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
    }

class DocumentValidatorAgent(private val llm: LlmClient, private val mcp: McpToolClient? = null) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun validate(
        request: DocumentValidationRequest,
        orgId: String,
    ): DocumentValidationResult {
        val tools =
            setOf(
                "get_document_meta",
                "get_document_text",
                "list_asset_documents",
                "get_asset",
                "find_documents_by_sha256",
            )
        val known =
            buildMap {
                put("documentId", request.documentId)
                put("siteId", request.siteId)
                request.assetId?.takeIf { it.isNotBlank() }?.let { put("assetId", it) }
            }
        val assetHint =
            request.assetId?.let {
                "Existing assetId=$it may be a NEW skeleton draft named «Черновик…» — that placeholder name is expected and must NOT cause reject. " +
                    "Validate that the uploaded document itself is usable as an equipment/manual source for a new card (or matches real equipment if the asset is already enriched)."
            }
                ?: "No asset yet — document must be a self-contained equipment manual suitable for a new card."
        val prompt =
            """
            You are the document validator for ТОиР.
            DocumentId=${request.documentId}, siteId=${request.siteId}. $assetHint
            A first chunk of get_document_text is already provided below as an MCP tool result — use it.
            Optionally call list_asset_documents / get_asset / find_documents_by_sha256 / more get_document_text chunks.
            Do NOT call get_document_meta repeatedly. Prefer deciding quickly.
            Reject only if the document is unreadable, empty, unrelated to equipment/ТОиР, or clearly not a manual/passport/instruction.
            A bridge/road construction maintenance instruction IS valid equipment documentation — reply ok.
            needs_replace is unused for replay — one equipment has one document; to re-upload, delete the equipment first.
            Unattached org-wide duplicates with the same sha256 must be reject: tell the user to delete the existing equipment.
            After tools, reply with JSON ONLY (no markdown, no null):
            {"status":"ok"} OR
            {"status":"reject","explanation":"...full reason..."} OR
            {"status":"needs_replace","explanation":"...","obsoleteDocumentIds":["..."]}
            """.trimIndent()
        var content =
            if (mcp == null) {
                llm.complete(LlmRequest(system = prompt)).content
            } else {
                val textChunk =
                    mcp.call(
                        orgId,
                        "get_document_text",
                        """{"documentId":${JsonPrimitive(request.documentId)},"offset":0,"limit":12000}""",
                    )
                runToolLoopUntilContent(
                    llm,
                    mcp,
                    orgId,
                    LlmRequest(system = prompt, tools = tools, toolResults = listOf(textChunk)),
                    agent = "validator",
                    knownArgs = known,
                )
            }
        if (!hasJsonObject(content)) {
            log.warn("event=validator_retry_empty_json orgId={} preview={}", orgId, content.take(80))
            content =
                llm.complete(
                    LlmRequest(
                        system =
                            """
                            Previous reply was invalid ("$content").
                            DocumentId=${request.documentId}. Decide from the tool results already provided.
                            Reply with JSON ONLY (no tools, no markdown):
                            {"status":"ok"} OR {"status":"reject","explanation":"..."} OR
                            {"status":"needs_replace","explanation":"...","obsoleteDocumentIds":["..."]}
                            """.trimIndent(),
                    ),
                ).content
        }
        val jsonText = extractJsonObject(content)
        val result = json.parseToJsonElement(jsonText).jsonObject
        return when (result["status"]?.jsonPrimitive?.content) {
            "ok" -> DocumentValidationResult.Ok
            "reject" -> DocumentValidationResult.Reject(result["explanation"]!!.jsonPrimitive.content)
            "needs_replace" ->
                DocumentValidationResult.NeedsReplace(
                    result["explanation"]!!.jsonPrimitive.content,
                    result["obsoleteDocumentIds"]!!.jsonArray.map { it.jsonPrimitive.content },
                )
            else -> throw IllegalArgumentException("Invalid validator response: $content")
        }
    }

    suspend fun confirmReplace(request: ReplaceConfirmationRequest, orgId: String) {
        val client = requireNotNull(mcp) { "Document MCP client is not configured" }
        request.obsoleteDocumentIds.forEach { id ->
            client.call(orgId, "delete_document", """{"documentId":${JsonPrimitive(id)}}""")
        }
    }
}

internal fun hasJsonObject(content: String): Boolean {
    val start = content.indexOf('{')
    val end = content.lastIndexOf('}')
    return start >= 0 && end > start
}

private fun extractJsonObject(content: String): String {
    val start = content.indexOf('{')
    val end = content.lastIndexOf('}')
    require(start >= 0 && end > start) { "Expected JSON object in: $content" }
    return content.substring(start, end + 1)
}

/** Runs tool calls then returns the final assistant content. */
internal fun oneLinePreview(text: String, max: Int = 280): String =
    text.replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim().take(max)

internal fun mcpResultTextChars(body: String): Int =
    runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        val result = root["result"]?.jsonObject ?: root
        result["text"]?.jsonPrimitive?.contentOrNull?.length
            ?: result["documents"]?.jsonArray?.size
            ?: body.length
    }.getOrDefault(body.length)

private suspend fun runToolLoopUntilContent(
    llm: LlmClient,
    mcp: McpToolClient,
    orgId: String,
    request: LlmRequest,
    agent: String,
    knownArgs: Map<String, String> = emptyMap(),
    forceKeys: Set<String> = emptySet(),
    finalizeInstruction: String = "Stop calling tools. Reply with the required JSON ONLY.",
    workOrderId: String? = null,
): String {
    var current = request
    var metaOnlyStreak = 0
    val wo = workOrderId ?: "-"
    repeat(8) { iteration ->
        log.info(
            "event=agent_loop_llm agent={} orgId={} workOrderId={} iteration={} priorToolResults={} toolsAllowed={}",
            agent,
            orgId,
            wo,
            iteration + 1,
            current.toolResults.size,
            current.tools.joinToString(","),
        )
        val response = llm.complete(current)
        if (response.toolCalls.isEmpty()) {
            log.info(
                "event=agent_loop_done agent={} orgId={} workOrderId={} iterations={} replyChars={} replyPreview={}",
                agent,
                orgId,
                wo,
                iteration + 1,
                response.content.length,
                oneLinePreview(response.content),
            )
            return response.content
        }
        log.info(
            "event=agent_loop_tools agent={} orgId={} workOrderId={} iteration={} tools={}",
            agent,
            orgId,
            wo,
            iteration + 1,
            response.toolCalls.joinToString(",") { "${it.name}(${oneLinePreview(it.arguments, 120)})" },
        )
        metaOnlyStreak =
            if (response.toolCalls.all { it.name == "get_document_meta" }) metaOnlyStreak + 1 else 0
        val results = mutableListOf<String>()
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            val args = enrichToolArguments(call.name, call.arguments, knownArgs, forceKeys)
            log.info(
                "event=agent_loop_tool_call agent={} orgId={} workOrderId={} iteration={} tool={} args={}",
                agent,
                orgId,
                wo,
                iteration + 1,
                call.name,
                oneLinePreview(args, 200),
            )
            val body = mcp.call(orgId, call.name, args)
            log.info(
                "event=agent_loop_tool_result agent={} orgId={} workOrderId={} iteration={} tool={} ok={} bodyChars={} preview={}",
                agent,
                orgId,
                wo,
                iteration + 1,
                call.name,
                mcpCallSucceeded(body),
                body.length,
                oneLinePreview(body, 220),
            )
            results += body
        }
        current = current.copy(toolResults = current.toolResults + results)
        if (metaOnlyStreak >= 2 || iteration >= 5) {
            log.warn(
                "event=agent_loop_finalize agent={} orgId={} workOrderId={} iteration={} metaOnlyStreak={}",
                agent,
                orgId,
                wo,
                iteration + 1,
                metaOnlyStreak,
            )
            val finalized =
                llm.complete(
                    current.copy(
                        system = current.system + "\n\n$finalizeInstruction",
                        tools = emptySet(),
                    ),
                ).content
            log.info(
                "event=agent_loop_done agent={} orgId={} workOrderId={} iterations={} reason=finalize replyChars={} replyPreview={}",
                agent,
                orgId,
                wo,
                iteration + 1,
                finalized.length,
                oneLinePreview(finalized),
            )
            return finalized
        }
    }
    log.warn("event=agent_loop_finalize agent={} orgId={} workOrderId={} reason=max_iterations", agent, orgId, wo)
    val finalized =
        llm.complete(
            current.copy(
                system = current.system + "\n\n$finalizeInstruction",
                tools = emptySet(),
            ),
        ).content
    log.info(
        "event=agent_loop_done agent={} orgId={} workOrderId={} reason=max_iterations replyChars={} replyPreview={}",
        agent,
        orgId,
        wo,
        finalized.length,
        oneLinePreview(finalized),
    )
    return finalized
}

private suspend fun runToolLoop(
    llm: LlmClient,
    mcp: McpToolClient,
    orgId: String,
    request: LlmRequest,
    agent: String,
    knownArgs: Map<String, String> = emptyMap(),
): List<Pair<LlmToolCall, String>> {
    val results = mutableListOf<Pair<LlmToolCall, String>>()
    var current = request
    var metaOnlyStreak = 0
    repeat(8) { iteration ->
        val response = llm.complete(current)
        if (response.toolCalls.isEmpty()) {
            log.info("event=agent_loop_done agent={} orgId={} iterations={} toolCalls={}", agent, orgId, iteration + 1, results.size)
            return results
        }
        log.info(
            "event=agent_loop_tools agent={} orgId={} iteration={} tools={}",
            agent,
            orgId,
            iteration + 1,
            response.toolCalls.joinToString(",") { it.name },
        )
        metaOnlyStreak =
            if (response.toolCalls.all { it.name == "get_document_meta" || it.name == "list_asset_documents" }) {
                metaOnlyStreak + 1
            } else {
                0
            }
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            val args = enrichToolArguments(call.name, call.arguments, knownArgs)
            val body = mcp.call(orgId, call.name, args)
            results += call.copy(arguments = args) to body
            if (call.name in setOf("update_draft_asset", "create_draft_maintenance_map") && mcpCallSucceeded(body)) {
                log.info("event=agent_loop_mutate_ok agent={} orgId={} tool={}", agent, orgId, call.name)
                return results
            }
        }
        current = current.copy(toolResults = results.map { it.second })
        // Leave room for mutating tools; break read-only stalls early.
        if (metaOnlyStreak >= 3 && results.none { it.first.name == "update_draft_asset" || it.first.name == "create_draft_maintenance_map" }) {
            log.warn("event=agent_loop_break_readonly agent={} orgId={} iteration={}", agent, orgId, iteration + 1)
            return results
        }
    }
    log.warn("event=agent_loop_max_iterations agent={} orgId={} toolCalls={}", agent, orgId, results.size)
    return results
}

internal fun enrichToolArguments(
    tool: String,
    argumentsJson: String,
    known: Map<String, String>,
    forceKeys: Set<String> = emptySet(),
): String {
    val parsed =
        runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()?.let {
            when (it) {
                is JsonObject -> it.toMutableMap()
                else -> mutableMapOf()
            }
        } ?: mutableMapOf()

    fun putIfBlank(key: String) {
        val value = known[key] ?: return
        val existing = parsed[key]
        val blank =
            existing == null ||
                existing is JsonNull ||
                (existing is JsonPrimitive && existing.contentOrNull.isNullOrBlank())
        if (blank) parsed[key] = JsonPrimitive(value)
    }

    fun putForced(key: String) {
        val value = known[key] ?: return
        parsed[key] = JsonPrimitive(value)
    }

    when (tool) {
        "get_document_meta", "get_document", "get_document_text", "delete_document" -> putIfBlank("documentId")
        "list_asset_documents", "get_asset" -> putIfBlank("assetId")
        "create_draft_asset" -> {
            putIfBlank("siteId")
            if (!parsed.containsKey("documentIds") || parsed["documentIds"] is JsonNull) {
                known["documentId"]?.let { docId ->
                    parsed["documentIds"] = buildJsonArray { add(JsonPrimitive(docId)) }
                }
            }
        }
        "create_draft_maintenance_map" -> {
            putIfBlank("assetId")
            if (!parsed.containsKey("title") || parsed["title"] is JsonNull ||
                (parsed["title"] is JsonPrimitive && parsed["title"]!!.jsonPrimitive.contentOrNull.isNullOrBlank())
            ) {
                parsed["title"] = JsonPrimitive("ППР")
            }
            parsed["items"] = normalizeMaintenanceItems(parsed["items"])
        }
        "update_draft_asset" -> putIfBlank("assetId")
    }
    forceKeys.forEach { putForced(it) }
    return JsonObject(parsed).toString()
}

private fun defaultMaintenanceItems() =
    buildJsonArray {
        add(
            buildJsonObject {
                put("title", "Визуальный осмотр")
                put("kind", "inspection")
                put("interval", buildJsonObject { put("every", 30); put("unit", "days") })
                put("criticality", "medium")
            },
        )
        add(
            buildJsonObject {
                put("title", "Плановое ТО")
                put("kind", "service")
                put("interval", buildJsonObject { put("every", 180); put("unit", "days") })
                put("criticality", "medium")
            },
        )
        add(
            buildJsonObject {
                put("title", "Капитальный ремонт")
                put("kind", "overhaul")
                put("interval", buildJsonObject { put("every", 1825); put("unit", "days") })
                put("criticality", "high")
            },
        )
    }

internal fun normalizeMaintenanceItems(raw: JsonElement?): JsonElement {
    val arr = raw?.let { runCatching { it.jsonArray }.getOrNull() }
    if (arr == null || arr.isEmpty()) return defaultMaintenanceItems()
    val kinds = setOf("inspection", "service", "overhaul")
    val units = setOf("days", "hours", "cycles")
    val crits = setOf("low", "medium", "high")
    val normalized =
        buildJsonArray {
            arr.forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
                val kindRaw = obj["kind"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                val kind =
                    when {
                        kindRaw in kinds -> kindRaw
                        kindRaw.contains("inspect") || kindRaw.contains("осмотр") || kindRaw.contains("check") -> "inspection"
                        kindRaw.contains("overhaul") || kindRaw.contains("капит") || kindRaw.contains("repair") -> "overhaul"
                        else -> "service"
                    }
                val intervalObj = obj["interval"] as? JsonObject
                val every =
                    intervalObj?.get("every")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: obj["every"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?: 30
                val unitRaw = intervalObj?.get("unit")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                val unit =
                    when {
                        unitRaw in units -> unitRaw
                        unitRaw.startsWith("day") || unitRaw.contains("дн") -> "days"
                        unitRaw.startsWith("hour") || unitRaw.contains("час") -> "hours"
                        unitRaw.contains("cycle") || unitRaw.contains("цикл") -> "cycles"
                        else -> "days"
                    }
                val critRaw = obj["criticality"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                val criticality =
                    when {
                        critRaw in crits -> critRaw
                        critRaw.contains("high") || critRaw.contains("выс") -> "high"
                        critRaw.contains("low") || critRaw.contains("низ") -> "low"
                        else -> "medium"
                    }
                add(
                    buildJsonObject {
                        put("title", title)
                        put("kind", kind)
                        put("interval", buildJsonObject { put("every", every.coerceAtLeast(1)); put("unit", unit) })
                        put("criticality", criticality)
                    },
                )
            }
        }
    return if (normalized.isEmpty()) defaultMaintenanceItems() else normalized
}

class EquipmentCardAgent(private val llm: LlmClient, private val mcp: McpToolClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun create(request: EquipmentCardRequest, orgId: String): EquipmentCardResult {
        val known = mapOf("documentId" to request.documentId, "siteId" to request.siteId, "assetId" to request.assetId)
        val tools = setOf("get_document_text", "list_asset_documents", "update_draft_asset")
        val textChunk =
            mcp.call(
                orgId,
                "get_document_text",
                """{"documentId":${JsonPrimitive(request.documentId)},"offset":0,"limit":16000}""",
            )
        val prompt =
            """
            You enrich an EXISTING draft asset. assetId=${request.assetId}, siteId=${request.siteId}, documentId=${request.documentId}.
            A get_document_text chunk is already provided as an MCP tool result.
            You MUST call update_draft_asset once with assetId=${request.assetId}, name, inventoryNo, category, description.
            Field meaning:
            - name = the equipment described in the document (unit/object being maintained), NOT the document/manual title (do not use «Инструкция…», «Паспорт…», «Руководство…» as name).
            - description («Что это») = short description about that equipment from the document (what it is / purpose / type), not a dump of the title page or OCR noise.
            Propose inventoryNo from the manual when present (заводской/инвентарный/учётный номер); otherwise invent a short plausible draft like "ИНВ-…" the user can edit.
            Do NOT invent fantasy categories. Do NOT create a new asset. Do NOT answer with plain text only.
            """.trimIndent()
        var calls =
            runToolLoop(
                llm,
                mcp,
                orgId,
                LlmRequest(prompt, tools = tools, toolResults = listOf(textChunk)),
                agent = "equipment_card",
                knownArgs = known,
            )
        if (calls.none { it.first.name == "update_draft_asset" }) {
            log.warn("event=equipment_card_retry_missing_update orgId={} assetId={}", orgId, request.assetId)
            calls = calls +
                runToolLoop(
                    llm,
                    mcp,
                    orgId,
                    LlmRequest(
                        """
                        Previous turn failed: you did not call update_draft_asset.
                        Call ONLY update_draft_asset for assetId=${request.assetId}, siteId=${request.siteId}:
                        name = equipment described in the document (NOT the document/manual title),
                        description = about that equipment from the document,
                        plus inventoryNo and category.
                        """.trimIndent(),
                        tools = setOf("update_draft_asset"),
                    ),
                    agent = "equipment_card_retry",
                    knownArgs = known,
                )
        }
        val result = calls.lastOrNull { it.first.name == "update_draft_asset" && mcpCallSucceeded(it.second) }?.second
            ?: throw IllegalStateException("LLM did not update the draft asset")
        val asset = json.parseToJsonElement(result).jsonObject.let { it["result"]?.jsonObject ?: it }
        return EquipmentCardResult(asset["id"]!!.jsonPrimitive.content, asset)
    }
}

@Serializable
data class MentorHistoryTurn(val role: String, val content: String)

@Serializable
data class MentorRequest(
    val workOrderId: String,
    val message: String,
    val history: List<MentorHistoryTurn> = emptyList(),
)

@Serializable
data class MentorResponse(val reply: String)

@Serializable
data class WorkOrderSnapshot(
    val id: String,
    val title: String,
    val type: String,
    val status: String,
    val assetId: String,
    val siteId: String,
    val assigneeId: String? = null,
    val maintenanceMapId: String? = null,
    val maintenanceMapItemId: String? = null,
)

interface WorkOrderClient {
    suspend fun get(orgId: String, workOrderId: String): WorkOrderSnapshot
}

class HttpWorkOrderClient(private val http: HttpClient, private val dashboardBaseUrl: String) : WorkOrderClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun get(orgId: String, workOrderId: String): WorkOrderSnapshot {
        val response =
            http.get("${dashboardBaseUrl.trimEnd('/')}/work-orders/$workOrderId") {
                header("X-Org-Id", orgId)
            }
        val body = response.bodyAsText()
        if (response.status.value == 404) throw NoSuchElementException("Work order not found")
        if (response.status.value !in 200..299) {
            error("Dashboard returned ${response.status.value} for work order $workOrderId")
        }
        return json.decodeFromString(WorkOrderSnapshot.serializer(), body)
    }
}

class MentorAgent(private val llm: LlmClient, private val mcp: McpToolClient) {
    private val allowedTools =
        setOf(
            "list_asset_documents",
            "get_document_text",
            "get_asset",
            "get_document_meta",
        )

    suspend fun answer(
        workOrder: WorkOrderSnapshot,
        message: String,
        history: List<MentorHistoryTurn>,
        orgId: String,
    ): String {
        require(message.isNotBlank()) { "message required" }
        require(workOrder.assetId.isNotBlank()) { "work order assetId required" }
        history.forEach { turn ->
            require(turn.role == "user" || turn.role == "assistant") {
                "history roles must be user|assistant"
            }
        }
        val known = mapOf("assetId" to workOrder.assetId, "siteId" to workOrder.siteId)
        val historyBlock =
            if (history.isEmpty()) {
                "(none)"
            } else {
                history.joinToString("\n") { "${it.role}: ${it.content}" }
            }
        val prompt =
            """
            You are the work-order mentor for a field engineer (ТОиР).
            Answer in plain text only (no JSON), preferably in the engineer's language (Russian if they wrote in Russian).
            Ground answers in the work order and asset documentation tool results already provided below.
            list_asset_documents and get_document_text chunks for assetId=${workOrder.assetId} are already provided — use that text.
            When the engineer asks what to do or how to do the work, extract concrete steps, values, and precautions from the document text and teach them clearly.
            Do NOT merely point the engineer to the passport/manual or say "see the documentation" — explain the procedure from the document contents.
            If documentation text is missing or empty, say you lack documentation for that; do not invent procedures.
            You may call get_document_text again for more chunks (offset/limit), get_asset, get_document_meta, or list_asset_documents again.
            Do NOT call delete_document or any mutating tools.
            Work order snapshot:
            - id=${workOrder.id}
            - title=${workOrder.title}
            - type=${workOrder.type}
            - status=${workOrder.status}
            - assetId=${workOrder.assetId} (PINNED — always use this assetId in tools; never another asset)
            - siteId=${workOrder.siteId}
            - maintenanceMapId=${workOrder.maintenanceMapId ?: "-"}
            - maintenanceMapItemId=${workOrder.maintenanceMapItemId ?: "-"}
            Conversation so far:
            $historyBlock
            Current question from the engineer:
            $message
            """.trimIndent()
        log.info(
            "event=mentor_question orgId={} workOrderId={} assetId={} historyTurns={} messageChars={} messagePreview={}",
            orgId,
            workOrder.id,
            workOrder.assetId,
            history.size,
            message.length,
            oneLinePreview(message),
        )
        val docs =
            mcp.call(
                orgId,
                "list_asset_documents",
                enrichToolArguments(
                    "list_asset_documents",
                    """{"assetId":${JsonPrimitive(workOrder.assetId)}}""",
                    known,
                    forceKeys = setOf("assetId"),
                ),
            )
        val documentIds = documentIdsFromListAssetDocuments(docs).take(2)
        log.info(
            "event=mentor_prefetch_list orgId={} workOrderId={} assetId={} ok={} bodyChars={} documentIds={} preview={}",
            orgId,
            workOrder.id,
            workOrder.assetId,
            mcpCallSucceeded(docs),
            docs.length,
            documentIds.joinToString(",").ifEmpty { "-" },
            oneLinePreview(docs, 220),
        )
        val toolResults = mutableListOf(docs)
        for (documentId in documentIds) {
            val textBody =
                mcp.call(
                    orgId,
                    "get_document_text",
                    """{"documentId":${JsonPrimitive(documentId)},"offset":0,"limit":16000}""",
                )
            toolResults += textBody
            log.info(
                "event=mentor_prefetch_text orgId={} workOrderId={} documentId={} ok={} bodyChars={} textChars={} preview={}",
                orgId,
                workOrder.id,
                documentId,
                mcpCallSucceeded(textBody),
                textBody.length,
                mcpResultTextChars(textBody),
                oneLinePreview(textBody, 260),
            )
        }
        if (documentIds.isEmpty()) {
            log.warn(
                "event=mentor_prefetch_empty orgId={} workOrderId={} assetId={} reason=no_document_ids",
                orgId,
                workOrder.id,
                workOrder.assetId,
            )
        }
        val reply =
            runToolLoopUntilContent(
                llm,
                mcp,
                orgId,
                LlmRequest(system = prompt, tools = allowedTools, toolResults = toolResults),
                agent = "mentor",
                knownArgs = known,
                forceKeys = setOf("assetId"),
                finalizeInstruction = "Stop calling tools. Reply with a plain-text answer for the engineer, teaching from the document text already provided.",
                workOrderId = workOrder.id,
            )
        log.info(
            "event=mentor_answer orgId={} workOrderId={} prefetchedDocs={} prefetchedToolResults={} replyChars={} replyPreview={}",
            orgId,
            workOrder.id,
            documentIds.size,
            toolResults.size,
            reply.length,
            oneLinePreview(reply),
        )
        return reply
    }
}

internal fun documentIdsFromListAssetDocuments(body: String): List<String> {
    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
    val result = root["result"]?.jsonObject ?: root
    val ids = linkedSetOf<String>()
    fun collectFromArray(key: String) {
        val arr = result[key]?.jsonArray ?: return
        for (el in arr) {
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let { ids += it }
                is JsonObject -> {
                    if (el.containsKey("error")) continue
                    val id =
                        el["documentId"]?.jsonPrimitive?.contentOrNull
                            ?: el["id"]?.jsonPrimitive?.contentOrNull
                    if (!id.isNullOrBlank()) ids += id
                }
                else -> Unit
            }
        }
    }
    collectFromArray("documents")
    collectFromArray("items")
    collectFromArray("documentIds")
    return ids.toList()
}

class TechnologistAgent(private val llm: LlmClient, private val mcp: McpToolClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun createMap(documentId: String, siteId: String, assetId: String, orgId: String): String {
        val known = mapOf("documentId" to documentId, "siteId" to siteId, "assetId" to assetId)
        val tools = setOf("get_document_text", "list_asset_documents", "create_draft_maintenance_map")
        val textChunk =
            mcp.call(
                orgId,
                "get_document_text",
                """{"documentId":${JsonPrimitive(documentId)},"offset":0,"limit":16000}""",
            )
        val prompt =
            """
            Create a PPR maintenance map for existing asset $assetId at site $siteId using document $documentId.
            A get_document_text chunk is already provided as an MCP tool result — extract real maintenance intervals from it.
            You MUST call create_draft_maintenance_map with JSON args including assetId=$assetId, title, and items[]
            where each item has title, kind (inspection|service|overhaul), interval {every, unit}, criticality.
            Example item: {"title":"Осмотр балок","kind":"inspection","interval":{"every":30,"unit":"days"},"criticality":"medium"}
            Do not create an asset. Do not answer with plain text only — use create_draft_maintenance_map with non-empty items.
            """.trimIndent()
        var calls =
            runToolLoop(
                llm,
                mcp,
                orgId,
                LlmRequest(prompt, tools = tools, toolResults = listOf(textChunk)),
                agent = "technologist",
                knownArgs = known,
            )
        if (calls.none { it.first.name == "create_draft_maintenance_map" && mcpCallSucceeded(it.second) }) {
            log.warn("event=technologist_retry_missing_map orgId={} assetId={}", orgId, assetId)
            calls = calls +
                runToolLoop(
                    llm,
                    mcp,
                    orgId,
                    LlmRequest(
                        """
                        Previous turn failed: create_draft_maintenance_map was missing or failed.
                        Call ONLY create_draft_maintenance_map for assetId=$assetId with title and at least 3 items.
                        Each item MUST use kind in [inspection,service,overhaul], interval.unit in [days,hours,cycles],
                        criticality in [low,medium,high]. Arguments must be a valid JSON object.
                        """.trimIndent(),
                        tools = setOf("create_draft_maintenance_map"),
                    ),
                    agent = "technologist_retry",
                    knownArgs = known,
                )
        }
        if (calls.none { it.first.name == "create_draft_maintenance_map" && mcpCallSucceeded(it.second) }) {
            log.warn("event=technologist_fallback_map orgId={} assetId={}", orgId, assetId)
            val fallback =
                mcp.call(
                    orgId,
                    "create_draft_maintenance_map",
                    enrichToolArguments(
                        "create_draft_maintenance_map",
                        """{"assetId":${JsonPrimitive(assetId)},"title":"ППР"}""",
                        known,
                    ),
                )
            require(mcpCallSucceeded(fallback)) { "Fallback create_draft_maintenance_map failed: $fallback" }
            calls = calls + (LlmToolCall("create_draft_maintenance_map", "{}") to fallback)
        }
        val result = calls.lastOrNull { it.first.name == "create_draft_maintenance_map" && mcpCallSucceeded(it.second) }?.second
            ?: throw IllegalStateException("LLM did not create a draft maintenance map")
        val map = json.parseToJsonElement(result).jsonObject.let { it["result"]?.jsonObject ?: it }
        return map["id"]!!.jsonPrimitive.content
    }
}
