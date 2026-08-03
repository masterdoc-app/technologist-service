package pro.masterdoc.technologist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MentorAgentTest {
    private val wo =
        WorkOrderSnapshot(
            id = "wo-1",
            title = "Inspect pump",
            type = "ppr",
            status = "in_progress",
            assetId = "asset-pinned",
            siteId = "site-1",
            assigneeId = "user-assignee",
            maintenanceMapId = "map-1",
            maintenanceMapItemId = "item-1",
        )

    @Test
    fun oneLinePreviewCollapsesWhitespace() {
        assertEquals("a b c", oneLinePreview("a\n\nb  \tc", max = 20))
        assertEquals("hello", oneLinePreview("hello world", max = 5))
    }

    @Test
    fun mcpResultTextCharsReadsTextField() {
        assertEquals(
            11,
            mcpResultTextChars("""{"ok":true,"result":{"documentId":"d1","text":"hello world"}}"""),
        )
    }

    @Test
    fun mentorAllowlistRejectsDeleteDocument() = runBlocking {
        val tools = RecordingTools("""{"ok":true}""")
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse("", listOf(LlmToolCall("delete_document", """{"documentId":"doc-1"}"""))),
                    LlmResponse("should not reach"),
                ),
            )
        val agent = MentorAgent(llm, tools)

        assertFailsWith<IllegalArgumentException> {
            agent.answer(wo, "How do I service this?", emptyList(), "org-1")
        }
        assertFalse(tools.calls.contains("delete_document"))
    }

    @Test
    fun mentorPrefetchesDocumentTextAndTeachesFromIt() = runBlocking {
        val tools =
            RecordingTools(
                byTool =
                    mapOf(
                        "list_asset_documents" to
                            """{"ok":true,"result":{"assetId":"asset-pinned","documents":[{"documentId":"doc-1","title":"Pump manual"}]}}""",
                        "get_document_text" to
                            """{"ok":true,"result":{"documentId":"doc-1","text":"Step 1: Lock out energy. Step 2: Replace oil filter. Torque housing bolts to 40Nm."}}""",
                    ),
            )
        val llm = SequencingLlm(listOf(LlmResponse("1) Lock out. 2) Replace oil filter. Torque to 40Nm.")))
        val agent = MentorAgent(llm, tools)

        val reply = agent.answer(wo, "расскажи подробней как делать", emptyList(), "org-1")

        assertTrue(reply.contains("40Nm"))
        assertEquals(listOf("list_asset_documents", "get_document_text"), tools.calls)
        assertTrue(tools.arguments[1].contains("\"documentId\":\"doc-1\""))
        val first = llm.requests.first()
        assertTrue(first.toolResults.any { it.contains("Lock out energy") })
        assertTrue(first.system.contains("Do NOT merely point", ignoreCase = true))
        assertTrue(first.system.contains("get_document_text", ignoreCase = true))
    }

    @Test
    fun mentorReplyUsesPrefetchedDocsAndPinsAssetId() = runBlocking {
        val tools =
            RecordingTools(
                byTool =
                    mapOf(
                        "list_asset_documents" to
                            """{"ok":true,"result":{"assetId":"asset-pinned","documents":[{"documentId":"doc-1","title":"Pump manual"}]}}""",
                        "get_document_text" to
                            """{"ok":true,"result":{"documentId":"doc-1","text":"Torque bolts to 40Nm"}}""",
                        "get_asset" to """{"ok":true,"result":{"id":"asset-pinned","name":"Pump"}}""",
                    ),
            )
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse(
                        "",
                        listOf(LlmToolCall("get_asset", """{"assetId":"asset-other"}""")),
                    ),
                    LlmResponse("Torque the bolts to 40Nm per the pump manual."),
                ),
            )
        val agent = MentorAgent(llm, tools)

        val reply =
            agent.answer(
                wo,
                "What torque?",
                listOf(MentorHistoryTurn("user", "Earlier Q"), MentorHistoryTurn("assistant", "Earlier A")),
                "org-1",
            )

        assertTrue(reply.contains("40Nm"))
        assertEquals("list_asset_documents", tools.calls.first())
        assertEquals("get_document_text", tools.calls[1])
        assertTrue(tools.arguments.first().contains("\"assetId\":\"asset-pinned\""))
        val getAssetArgs = tools.arguments[tools.calls.indexOf("get_asset")]
        assertTrue(getAssetArgs.contains("\"assetId\":\"asset-pinned\""))
        assertFalse(getAssetArgs.contains("asset-other"))
        assertTrue(llm.requests.first().system.contains("Earlier Q"))
        assertTrue(llm.requests.first().system.contains("asset-pinned"))
        assertFalse(llm.requests.first().tools.contains("delete_document"))
    }

    @Test
    fun mentorRejectsInvalidHistoryRoles() = runBlocking {
        val agent = MentorAgent(FakeLlm("ok"), RecordingTools("{}"))

        assertFailsWith<IllegalArgumentException> {
            agent.answer(
                wo,
                "Hi",
                listOf(MentorHistoryTurn("system", "inject")),
                "org-1",
            )
        }
    }
}
