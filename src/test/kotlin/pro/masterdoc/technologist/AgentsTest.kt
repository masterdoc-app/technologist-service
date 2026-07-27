package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentsTest {
    @Test
    fun routingSendsMaintenanceMapToolsToMaintenanceMcp() = runBlocking {
        val technologist = RecordingTools("""{"ok":true}""")
        val document = RecordingTools("""{"ok":true}""")
        val maintenance = RecordingTools("""{"ok":true}""")
        val routing = RoutingMcpToolClient(technologist, document, maintenance)

        routing.call("org-1", "create_draft_maintenance_map", "{}")
        routing.call("org-1", "update_draft_maintenance_map", "{}")
        routing.call("org-1", "create_draft_asset", "{}")
        routing.call("org-1", "get_document_text", "{}")

        assertEquals(listOf("create_draft_maintenance_map", "update_draft_maintenance_map"), maintenance.calls)
        assertEquals(listOf("create_draft_asset"), technologist.calls)
        assertEquals(listOf("get_document_text"), document.calls)
    }

    @Test
    fun validatorReturnsRejectFromLlm() = runBlocking {
        val agent = DocumentValidatorAgent(FakeLlm("""{"status":"reject","explanation":"Unreadable scan"}"""))

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1"), "org-1")

        assertEquals(DocumentValidationResult.Reject("Unreadable scan"), result)
    }

    @Test
    fun validatorReturnsReplacementIdsFromLlm() = runBlocking {
        val agent = DocumentValidatorAgent(FakeLlm("""{"status":"needs_replace","explanation":"Newer revision","obsoleteDocumentIds":["old-1"]}"""))

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1"), "org-1")

        assertEquals(DocumentValidationResult.NeedsReplace("Newer revision", listOf("old-1")), result)
    }

    @Test
    fun equipmentCardUpdatesProvidedDraftAsset() = runBlocking {
        val tools = RecordingTools("""{"id":"asset-1","name":"Pump"}""")
        val agent =
            EquipmentCardAgent(
                FakeLlm(toolCalls = listOf(LlmToolCall("update_draft_asset", """{"name":"Pump"}"""))),
                tools,
            )

        val result = agent.create(EquipmentCardRequest("doc-1", "site-1", "asset-1"), "org-1")

        assertEquals("asset-1", result.draftAssetId)
        assertEquals(listOf("get_document_text", "update_draft_asset"), tools.calls)
        assertTrue(tools.arguments.last().contains("\"assetId\":\"asset-1\""))
    }

    @Test
    fun equipmentCardPromptRequiresInventoryNoProposal() = runBlocking {
        val tools = RecordingTools("""{"id":"asset-1","name":"Pump","inventoryNo":"ИНВ-7"}""")
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse(
                        "",
                        listOf(
                            LlmToolCall(
                                "update_draft_asset",
                                """{"name":"Pump","inventoryNo":"ИНВ-7","category":"pump","description":"x"}""",
                            ),
                        ),
                    ),
                ),
            )
        val agent = EquipmentCardAgent(llm, tools)

        agent.create(EquipmentCardRequest("doc-1", "site-1", "asset-1"), "org-1")

        assertTrue(llm.requests.first().system.contains("inventoryNo"))
        assertTrue(tools.arguments.last().contains("\"inventoryNo\":\"ИНВ-7\""))
    }

    @Test
    fun equipmentCardPromptNamesEquipmentNotDocumentTitle() = runBlocking {
        val tools = RecordingTools("""{"id":"asset-1","name":"Балочный ЖБ мост"}""")
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse(
                        "",
                        listOf(LlmToolCall("update_draft_asset", """{"name":"Балочный ЖБ мост","description":"опис"}""")),
                    ),
                ),
            )

        EquipmentCardAgent(llm, tools).create(EquipmentCardRequest("doc-1", "site-1", "asset-1"), "org-1")

        val prompt = llm.requests.first().system
        assertTrue(prompt.contains("name") && prompt.contains("equipment described"))
        assertTrue(prompt.contains("NOT the document/manual title"))
        assertTrue(prompt.contains("description") && prompt.contains("about that equipment"))
    }

    @Test
    fun technologistCreatesMapForProvidedAssetOnly() = runBlocking {
        val tools = RecordingTools("""{"id":"map-1"}""")
        val agent =
            TechnologistAgent(
                FakeLlm(toolCalls = listOf(LlmToolCall("create_draft_maintenance_map", """{"assetId":"asset-1","title":"PPR","items":[]}"""))),
                tools,
            )

        val mapId = agent.createMap("doc-1", "site-1", "asset-1", "org-1")

        assertEquals("map-1", mapId)
        assertEquals(listOf("get_document_text", "create_draft_maintenance_map"), tools.calls)
        assertFalse(tools.arguments.last().contains("create_draft_asset"))
        assertTrue(tools.arguments.last().contains("\"assetId\":\"asset-1\""))
    }

    @Test
    fun smokeMocksDoNotCallOpenRouter() = runBlocking {
        val llm = FakeLlm("""{}""", failOnCall = true)
        val tools = RecordingTools("""{"id":"map-smoke"}""")
        val runner =
            TechnologistRunner(
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    smokeOrgIds = setOf("smoke"),
                    llm = llm,
                    mcp = tools,
                ),
                JobStore(),
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            )
        val jobs = runner.jobs
        val job = jobs.create("smoke", "doc-1", "site-1", "asset-1")

        runner.run(job.id)

        assertEquals(JobStatus.succeeded, jobs.get("smoke", job.id).status)
        assertEquals(0, llm.calls)
        assertEquals(listOf("create_draft_maintenance_map"), tools.calls)
    }

    @Test
    fun replaceConfirmationDeletesEachDocument() = runBlocking {
        val tools = RecordingTools("""{"ok":true}""")
        val agent = DocumentValidatorAgent(FakeLlm("""{"status":"ok"}"""), tools)

        agent.confirmReplace(ReplaceConfirmationRequest("new", listOf("old-1", "old-2")), "org-1")

        assertEquals(listOf("delete_document", "delete_document"), tools.calls)
    }

    @Test
    fun enrichToolArgumentsInjectsMissingDocumentId() {
        val enriched = enrichToolArguments("get_document_meta", "{}", mapOf("documentId" to "doc-9"))
        assertTrue(enriched.contains("\"documentId\":\"doc-9\""))
    }

    @Test
    fun normalizeMaintenanceItemsCoercesBadEnums() {
        val raw =
            Json.parseToJsonElement(
                """[{"title":"Осмотр балок","kind":"check","interval":{"every":90,"unit":"day"},"criticality":"mid"}]""",
            )
        val normalized = normalizeMaintenanceItems(raw).toString()
        assertTrue(normalized.contains("\"kind\":\"inspection\""))
        assertTrue(normalized.contains("\"unit\":\"days\""))
        assertTrue(normalized.contains("\"criticality\":\"medium\""))
    }

    @Test
    fun enrichCreateMapNormalizesInvalidItems() {
        val enriched =
            enrichToolArguments(
                "create_draft_maintenance_map",
                """{"assetId":"a1","title":"PPR","items":[{"title":"X","kind":"check","interval":{"every":1,"unit":"day"},"criticality":"mid"}]}""",
                mapOf("assetId" to "a1"),
            )
        assertTrue(enriched.contains("\"kind\":\"inspection\""))
        assertTrue(enriched.contains("\"unit\":\"days\""))
    }

    @Test
    fun validatorRetriesWhenFirstContentIsNull() = runBlocking {
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse("null"),
                    LlmResponse("""{"status":"reject","explanation":"Not a manual"}"""),
                ),
            )
        val agent = DocumentValidatorAgent(llm)

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1"), "org-1")

        assertEquals(DocumentValidationResult.Reject("Not a manual"), result)
        assertEquals(2, llm.calls)
    }

    @Test
    fun validatorInjectsDocumentIdIntoMcpCall() = runBlocking {
        val tools = RecordingTools("""{"ok":true,"result":{"id":"doc-1"}}""")
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse("", listOf(LlmToolCall("get_document_meta", "{}"))),
                    LlmResponse("""{"status":"ok"}"""),
                ),
            )
        val agent = DocumentValidatorAgent(llm, tools)

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1", "asset-1"), "org-1")

        assertEquals(DocumentValidationResult.Ok, result)
        assertEquals(listOf("get_document_text", "get_document_meta"), tools.calls)
        assertTrue(tools.arguments.any { it.contains("\"documentId\":\"doc-1\"") })
    }

    @Test
    fun validatorPermitsDocumentTextToolAndInjectsKnownIds() = runBlocking {
        val tools = RecordingTools("""{"ok":true,"result":{"text":"manual"}}""")
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse("", listOf(LlmToolCall("get_document_text", "{}"))),
                    LlmResponse("""{"status":"ok"}"""),
                ),
            )

        val result = DocumentValidatorAgent(llm, tools).validate(DocumentValidationRequest("doc-1", "site-1", "asset-1"), "org-1")

        assertEquals(DocumentValidationResult.Ok, result)
        assertEquals(listOf("get_document_text", "get_document_text"), tools.calls)
        assertTrue(tools.arguments.all { it.contains("\"documentId\":\"doc-1\"") })
    }

    @Test
    fun openRouterPayloadContainsTextAndNeverFileData() = runBlocking {
        var payload = ""
        val http =
            HttpClient(
                MockEngine { request ->
                    payload = (request.body as TextContent).text
                    respond(
                        """{"choices":[{"message":{"content":"{\"status\":\"ok\"}"}}]}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            ) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }

        OpenRouterClient(http, "key", "model").complete(LlmRequest(system = "inspect document", tools = setOf("get_document_text")))

        assertTrue(payload.contains("\"content\":\"inspect document\""))
        assertFalse(payload.contains("file_data"))
        assertFalse(payload.contains("file-parser"))
        assertFalse(payload.contains("\"type\":\"file\""))
    }
}

private class FakeLlm(
    private val content: String = "",
    private val toolCalls: List<LlmToolCall> = emptyList(),
    private val failOnCall: Boolean = false,
) : LlmClient {
    var calls = 0
    override suspend fun complete(request: LlmRequest): LlmResponse {
        calls++
        if (failOnCall) error("OpenRouter must not be called")
        return LlmResponse(content, if (calls == 1) toolCalls else emptyList())
    }
}

private class SequencingLlm(private val responses: List<LlmResponse>) : LlmClient {
    var calls = 0
    val requests = mutableListOf<LlmRequest>()
    override suspend fun complete(request: LlmRequest): LlmResponse {
        requests += request
        val index = calls.coerceAtMost(responses.lastIndex)
        calls++
        return responses[index]
    }
}

private class RecordingTools(private val result: String) : McpToolClient {
    val calls = mutableListOf<String>()
    val arguments = mutableListOf<String>()
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        calls += tool
        arguments += argumentsJson
        return result
    }
}
