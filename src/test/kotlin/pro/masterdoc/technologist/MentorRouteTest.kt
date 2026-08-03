package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class MentorRouteTest {
    private val woJson =
        """
        {
          "id":"wo-1",
          "orgId":"org-1",
          "type":"ppr",
          "status":"in_progress",
          "title":"Inspect pump",
          "assetId":"asset-1",
          "siteId":"site-1",
          "dueAt":"2026-07-28",
          "durationHours":2,
          "assigneeId":"user-assignee",
          "source":"manual",
          "createdAt":"2026-07-28T00:00:00Z",
          "updatedAt":"2026-07-28T00:00:00Z"
        }
        """.trimIndent()

    @Test
    fun nonAssigneeGetsForbidden() = testApplication {
        val dashboardHttp =
            HttpClient(
                MockEngine { request ->
                    assertTrue(request.url.encodedPath.endsWith("/work-orders/wo-1"))
                    respond(woJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            )
        application {
            module(
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    dashboardBaseUrl = "http://dashboard",
                    http = dashboardHttp,
                    llm = FakeLlm("should not run"),
                    documentMcp = RecordingTools("{}"),
                ),
                jobs = TestDb.jobs(),
                scope = CoroutineScope(Dispatchers.Unconfined),
            )
        }

        val response =
            client.post("/ai/mentor") {
                header("X-Org-Id", "org-1")
                header("X-User-Id", "user-other")
                contentType(ContentType.Application.Json)
                setBody("""{"workOrderId":"wo-1","message":"Help"}""")
            }

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(response.bodyAsText().contains("assignee", ignoreCase = true))
    }

    @Test
    fun assigneeGetsGroundedReply() = testApplication {
        val dashboardHttp =
            HttpClient(
                MockEngine {
                    respond(woJson, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            )
        val mcp =
            RecordingTools(
                byTool =
                    mapOf(
                        "list_asset_documents" to
                            """{"ok":true,"result":{"assetId":"asset-1","documents":[{"documentId":"doc-1"}]}}""",
                        "get_document_text" to
                            """{"ok":true,"result":{"documentId":"doc-1","text":"Use grease grade NLGI-2"}}""",
                    ),
            )
        application {
            module(
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    dashboardBaseUrl = "http://dashboard",
                    http = dashboardHttp,
                    llm = FakeLlm("Grease with NLGI-2 as documented."),
                    documentMcp = mcp,
                ),
                jobs = TestDb.jobs(),
                scope = CoroutineScope(Dispatchers.Unconfined),
            )
        }

        val response =
            client.post("/ai/mentor") {
                header("X-Org-Id", "org-1")
                header("X-User-Id", "user-assignee")
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "workOrderId":"wo-1",
                      "message":"Which grease?",
                      "history":[{"role":"user","content":"Hi"},{"role":"assistant","content":"Hello"}]
                    }
                    """.trimIndent(),
                )
            }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("NLGI-2"))
        assertEquals(listOf("list_asset_documents", "get_document_text"), mcp.calls)
    }
}
