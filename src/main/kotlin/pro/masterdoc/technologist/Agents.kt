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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String =
        http.post("$baseUrl/mcp/tools/call") {
            header("X-Org-Id", orgId)
            contentType(ContentType.Application.Json)
            setBody("""{"name":${JsonPrimitive(tool)},"arguments":$argumentsJson}""")
        }.bodyAsText()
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
                                            put("description", "Call $name using its MCP arguments.")
                                            put("parameters", buildJsonObject { put("type", "object") })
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
        require(response.status.value in 200..299) { "OpenRouter returned ${response.status.value}: ${response.bodyAsText()}" }
        val message = json.parseToJsonElement(response.bodyAsText()).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
        val calls =
            message["tool_calls"]?.jsonArray?.map { call ->
                val function = call.jsonObject["function"]!!.jsonObject
                LlmToolCall(function["name"]!!.jsonPrimitive.content, function["arguments"]!!.jsonPrimitive.content, call.jsonObject["id"]!!.jsonPrimitive.content)
            }.orEmpty()
        return LlmResponse(message["content"]?.jsonPrimitive?.content.orEmpty(), calls)
    }
}

class DocumentValidatorAgent(private val llm: LlmClient, private val mcp: McpToolClient? = null) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun validate(
        request: DocumentValidationRequest,
        orgId: String,
        pdf: ByteArray = ByteArray(0),
    ): DocumentValidationResult {
        val tools =
            setOf(
                "get_document_meta",
                "list_asset_documents",
                "get_asset",
                "find_documents_by_sha256",
            )
        val assetHint =
            request.assetId?.let { "Existing assetId=$it — document must match that equipment; use list_asset_documents/get_asset." }
                ?: "No asset yet — document must be a self-contained equipment manual suitable for a new card."
        val prompt =
            """
            You are the document validator for ТОиР.
            DocumentId=${request.documentId}, siteId=${request.siteId}. $assetHint
            Use MCP tools as needed to inspect meta, asset, and existing docs (duplicate sha256 / older revision).
            After tools, reply with JSON ONLY (no markdown):
            {"status":"ok"} OR
            {"status":"reject","explanation":"...full reason..."} OR
            {"status":"needs_replace","explanation":"...","obsoleteDocumentIds":["..."]}
            """.trimIndent()
        val content =
            if (mcp == null || pdf.isEmpty()) {
                llm.complete(LlmRequest(system = prompt, pdf = pdf.takeIf { it.isNotEmpty() })).content
            } else {
                runToolLoopUntilContent(
                    llm,
                    mcp,
                    orgId,
                    LlmRequest(system = prompt, pdf = pdf, tools = tools),
                )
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
): String {
    var current = request
    repeat(8) {
        val response = llm.complete(current)
        if (response.toolCalls.isEmpty()) {
            return response.content
        }
        val results = mutableListOf<String>()
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            results += mcp.call(orgId, call.name, call.arguments)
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
): List<Pair<LlmToolCall, String>> {
    val results = mutableListOf<Pair<LlmToolCall, String>>()
    var current = request
    repeat(8) {
        val response = llm.complete(current)
        if (response.toolCalls.isEmpty()) return results
        response.toolCalls.forEach { call ->
            require(call.name in current.tools) { "Tool ${call.name} is not permitted" }
            results += call to mcp.call(orgId, call.name, call.arguments)
        }
        current = current.copy(toolResults = results.map { it.second })
    }
    throw IllegalStateException("LLM tool loop exceeded 8 iterations")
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
            )
        val result = calls.lastOrNull { it.first.name == "create_draft_maintenance_map" }?.second
            ?: throw IllegalStateException("LLM did not create a draft maintenance map")
        val map = json.parseToJsonElement(result).jsonObject.let { it["result"]?.jsonObject ?: it }
        return map["id"]!!.jsonPrimitive.content
    }
}
