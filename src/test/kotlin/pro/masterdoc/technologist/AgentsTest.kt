package pro.masterdoc.technologist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentsTest {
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
    fun equipmentCardCallsDraftAssetTool() = runBlocking {
        val tools = RecordingTools("""{"id":"asset-1","name":"Pump"}""")
        val agent =
            EquipmentCardAgent(
                FakeLlm(toolCalls = listOf(LlmToolCall("create_draft_asset", """{"name":"Pump","siteId":"site-1","documentIds":["doc-1"]}"""))),
                tools,
            )

        val result = agent.create(EquipmentCardRequest("doc-1", "site-1"), "org-1", byteArrayOf(1, 2))

        assertEquals("asset-1", result.draftAssetId)
        assertEquals(listOf("create_draft_asset"), tools.calls)
    }

    @Test
    fun technologistCreatesMapForProvidedAssetOnly() = runBlocking {
        val tools = RecordingTools("""{"id":"map-1"}""")
        val agent =
            TechnologistAgent(
                FakeLlm(toolCalls = listOf(LlmToolCall("create_draft_maintenance_map", """{"assetId":"asset-1","title":"PPR","items":[]}"""))),
                tools,
            )

        val mapId = agent.createMap("doc-1", "site-1", "asset-1", "org-1", byteArrayOf(1))

        assertEquals("map-1", mapId)
        assertEquals(listOf("create_draft_maintenance_map"), tools.calls)
        assertFalse(tools.arguments.single().contains("create_draft_asset"))
        assertTrue(tools.arguments.single().contains("\"assetId\":\"asset-1\""))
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
                    catalogBaseUrl = "http://catalog",
                    dashboardBaseUrl = "http://dashboard",
                    smokeOrgIds = setOf("smoke"),
                    llm = llm,
                    mcp = tools,
                    documents = FakeDocuments(),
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
    fun validatorRejectsTinyPdfWithoutLlm() = runBlocking {
        val llm = FakeLlm("""{"status":"ok"}""", failOnCall = true)
        val agent = DocumentValidatorAgent(llm, RecordingTools("""{"ok":true}"""))

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1"), "org-1", ByteArray(45))

        assertTrue(result is DocumentValidationResult.Reject)
        assertEquals(0, llm.calls)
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

        val result = agent.validate(DocumentValidationRequest("doc-1", "site-1"), "org-1", ByteArray(512) { 1 })

        assertEquals(DocumentValidationResult.Ok, result)
        assertEquals(listOf("get_document_meta"), tools.calls)
        assertTrue(tools.arguments.single().contains("\"documentId\":\"doc-1\""))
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
    override suspend fun complete(request: LlmRequest): LlmResponse {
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

private class FakeDocuments : DocumentClient {
    override suspend fun pdf(orgId: String, documentId: String) = byteArrayOf(1, 2, 3)
}
