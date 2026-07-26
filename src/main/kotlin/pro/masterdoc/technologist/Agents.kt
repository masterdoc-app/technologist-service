package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.util.Base64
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
data class EquipmentCardRequest(val documentId: String, val siteId: String)

@Serializable
data class EquipmentCardResult(val draftAssetId: String, val asset: JsonObject)

interface DocumentClient {
    suspend fun pdf(orgId: String, documentId: String): ByteArray
}

class HttpDocumentClient(private val http: HttpClient, private val baseUrl: String) : DocumentClient {
    override suspend fun pdf(orgId: String, documentId: String): ByteArray =
        http.get("$baseUrl/documents/$documentId/content") { header("X-Org-Id", orgId) }.bodyAsBytes()
}

interface McpToolClient {
    suspend fun call(orgId: String, tool: String, argumentsJson: String): String
}

class HttpMcpToolClient(private val http: HttpClient, private val baseUrl: String) : McpToolClient {
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        log.info("event=mcp_call orgId={} tool={} baseUrl={}", orgId, tool, baseUrl)
        val response =
            http.post("$baseUrl/mcp/tools/call") {
                header("X-Org-Id", orgId)
                contentType(ContentType.Application.Json)
                setBody("""{"name":${JsonPrimitive(tool)},"arguments":$argumentsJson}""")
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

data class LlmToolCall(val name: String, val arguments: String, val id: String = name)
data class LlmRequest(
    val system: String,
    val pdf: ByteArray? = null,
    val filename: String = "document.pdf",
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
            "event=openrouter_request model={} pdfBytes={} tools={} priorToolResults={}",
            model,
            request.pdf?.size ?: 0,
            request.tools.joinToString(","),
            request.toolResults.size,
        )
        val content =
            request.pdf?.let { pdf ->
                buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", request.system) })
                    add(
                        buildJsonObject {
                            put("type", "file")
                            put(
                                "file",
                                buildJsonObject {
                                    put("file_data", "data:application/pdf;base64,${Base64.getEncoder().encodeToString(pdf)}")
                                    put("filename", request.filename)
                                },
                            )
                        },
                    )
                }
            } ?: JsonPrimitive(request.system)
        val body =
            buildJsonObject {
                put("model", model)
                put(
                    "messages",
                    buildJsonArray {
                        add(buildJsonObject { put("role", "user"); put("content", content) })
                        request.toolResults.forEach { result ->
                            add(buildJsonObject { put("role", "user"); put("content", "MCP tool result: $result. Continue with the task.") })
                        }
                    },
                )
                put("plugins", buildJsonArray { add(buildJsonObject { put("id", "file-parser"); put("pdf", buildJsonObject { put("engine", "native") }) }) })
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
        "list_asset_documents" -> "List documents attached to an asset by assetId."
        "get_asset" -> "Read an asset card by assetId."
        "find_documents_by_sha256" -> "Find documents in the org by sha256 hex digest."
        "create_draft_asset" -> "Create a draft equipment asset (name, siteId, documentIds required)."
        "create_draft_maintenance_map" -> "Create a draft PPR maintenance map for an existing assetId."
        "delete_document" -> "Delete a document by documentId."
        else -> "Call $name using its MCP arguments."
    }

private fun toolParameters(name: String): JsonObject =
    when (name) {
        "get_document_meta", "get_document", "delete_document" ->
            objectParams(required = listOf("documentId"), props = mapOf("documentId" to "string"))
        "list_asset_documents", "get_asset" ->
            objectParams(required = listOf("assetId"), props = mapOf("assetId" to "string"))
        "find_documents_by_sha256" ->
            objectParams(required = listOf("sha256"), props = mapOf("sha256" to "string"))
        "create_draft_asset" ->
            objectParams(
                required = listOf("name", "siteId", "documentIds"),
                props = mapOf("name" to "string", "siteId" to "string", "documentIds" to "array"),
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
        pdf: ByteArray = ByteArray(0),
    ): DocumentValidationResult {
        if (pdf.isNotEmpty() && pdf.size < 256) {
            return DocumentValidationResult.Reject("PDF is empty or corrupt (${pdf.size} bytes).")
        }
        val tools =
            setOf(
                "get_document_meta",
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
            request.assetId?.let { "Existing assetId=$it — document must match that equipment; use list_asset_documents/get_asset." }
                ?: "No asset yet — document must be a self-contained equipment manual suitable for a new card."
        val prompt =
            """
            You are the document validator for ТОиР.
            DocumentId=${request.documentId}, siteId=${request.siteId}. $assetHint
            When calling get_document_meta always pass {"documentId":"${request.documentId}"}.
            Use MCP tools as needed to inspect meta, asset, and existing docs (duplicate sha256 / older revision).
            After tools, reply with JSON ONLY (no markdown, no null):
            {"status":"ok"} OR
            {"status":"reject","explanation":"...full reason..."} OR
            {"status":"needs_replace","explanation":"...","obsoleteDocumentIds":["..."]}
            """.trimIndent()
        var content =
            if (mcp == null || pdf.isEmpty()) {
                llm.complete(LlmRequest(system = prompt, pdf = pdf.takeIf { it.isNotEmpty() })).content
            } else {
                runToolLoopUntilContent(
                    llm,
                    mcp,
                    orgId,
                    LlmRequest(system = prompt, pdf = pdf, tools = tools),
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
                            DocumentId=${request.documentId}. Decide from the PDF already provided.
                            Reply with JSON ONLY (no tools, no markdown):
                            {"status":"ok"} OR {"status":"reject","explanation":"..."} OR
                            {"status":"needs_replace","explanation":"...","obsoleteDocumentIds":["..."]}
                            """.trimIndent(),
                        pdf = pdf.takeIf { it.isNotEmpty() },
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

/** Runs tool calls then returns the final assistant content (JSON). */
private suspend fun runToolLoopUntilContent(
    llm: LlmClient,
    mcp: McpToolClient,
    orgId: String,
    request: LlmRequest,
    agent: String,
    knownArgs: Map<String, String> = emptyMap(),
): String {
    var current = request
    repeat(8) { iteration ->
        val response = llm.complete(current)
        if (response.toolCalls.isEmpty()) {
            log.info("event=agent_loop_done agent={} orgId={} iterations={}", agent, orgId, iteration + 1)
            return response.content
        }
        log.info(
            "event=agent_loop_tools agent={} orgId={} iteration={} tools={}",
            agent,
            orgId,
            iteration + 1,
            response.toolCalls.joinToString(",") { it.name },
        )
        val results = mutableListOf<String>()
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            val args = enrichToolArguments(call.name, call.arguments, knownArgs)
            results += mcp.call(orgId, call.name, args)
        }
        current = current.copy(toolResults = current.toolResults + results)
    }
    throw IllegalStateException("LLM tool loop exceeded 8 iterations")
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
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            val args = enrichToolArguments(call.name, call.arguments, knownArgs)
            results += call.copy(arguments = args) to mcp.call(orgId, call.name, args)
        }
        current = current.copy(toolResults = results.map { it.second })
    }
    throw IllegalStateException("LLM tool loop exceeded 8 iterations")
}

internal fun enrichToolArguments(
    tool: String,
    argumentsJson: String,
    known: Map<String, String>,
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

    when (tool) {
        "get_document_meta", "get_document", "delete_document" -> putIfBlank("documentId")
        "list_asset_documents", "get_asset" -> putIfBlank("assetId")
        "create_draft_asset" -> {
            putIfBlank("siteId")
            if (!parsed.containsKey("documentIds") || parsed["documentIds"] is JsonNull) {
                known["documentId"]?.let { docId ->
                    parsed["documentIds"] = buildJsonArray { add(JsonPrimitive(docId)) }
                }
            }
        }
        "create_draft_maintenance_map" -> putIfBlank("assetId")
    }
    return JsonObject(parsed).toString()
}

class EquipmentCardAgent(private val llm: LlmClient, private val mcp: McpToolClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun create(request: EquipmentCardRequest, orgId: String, pdf: ByteArray): EquipmentCardResult {
        val calls =
            runToolLoop(
                llm,
                mcp,
                orgId,
                LlmRequest(
                    "Read this equipment PDF and create exactly one draft asset for site ${request.siteId}, attaching document ${request.documentId}.",
                    pdf,
                    tools = setOf("create_draft_asset"),
                ),
                agent = "equipment_card",
                knownArgs = mapOf("documentId" to request.documentId, "siteId" to request.siteId),
            )
        val result = calls.singleOrNull()?.second ?: throw IllegalStateException("LLM did not create a draft asset")
        val asset = json.parseToJsonElement(result).jsonObject.let { it["result"]?.jsonObject ?: it }
        return EquipmentCardResult(asset["id"]!!.jsonPrimitive.content, asset)
    }
}

class TechnologistAgent(private val llm: LlmClient, private val mcp: McpToolClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun createMap(documentId: String, siteId: String, assetId: String, orgId: String, pdf: ByteArray): String {
        val calls =
            runToolLoop(
                llm,
                mcp,
                orgId,
                LlmRequest(
                    "Read this PDF and create a PPR maintenance map for existing asset $assetId at site $siteId. Do not create an asset.",
                    pdf,
                    tools = setOf("create_draft_maintenance_map", "get_document_meta"),
                ),
                agent = "technologist",
                knownArgs = mapOf("documentId" to documentId, "siteId" to siteId, "assetId" to assetId),
            )
        val result = calls.lastOrNull { it.first.name == "create_draft_maintenance_map" }?.second
            ?: throw IllegalStateException("LLM did not create a draft maintenance map")
        val map = json.parseToJsonElement(result).jsonObject.let { it["result"]?.jsonObject ?: it }
        return map["id"]!!.jsonPrimitive.content
    }
}
