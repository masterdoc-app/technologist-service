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
    fun mentorReplyUsesPrefetchedDocsAndPinsAssetId() = runBlocking {
        val tools =
            RecordingTools(
                """{"ok":true,"result":{"items":[{"id":"doc-1","title":"Pump manual"}],"text":"Torque bolts to 40Nm"}}""",
            )
        val llm =
            SequencingLlm(
                listOf(
                    LlmResponse(
                        "",
                        listOf(LlmToolCall("get_document_text", """{"documentId":"doc-1"}""")),
                    ),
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
        assertTrue(tools.arguments.first().contains("\"assetId\":\"asset-pinned\""))
        assertTrue(tools.arguments.any { it.contains("\"assetId\":\"asset-pinned\"") && it.contains("get_asset").not() })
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
