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

class ValidatorRouteTest {
    @Test
    fun rejectRemovesOnlyNewSkeletonAndReturnsDraftAssetId() = testApplication {
        var rejectPath: String? = null
        val catalogHttp =
            HttpClient(
                MockEngine { request ->
                    rejectPath = request.url.encodedPath
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            )
        val mcp = SkeletonMcp()
        application {
            module(
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    http = catalogHttp,
                    llm = RejectLlm(),
                    mcp = mcp,
                    documentMcp = mcp,
                ),
                jobs = TestDb.jobs(),
                scope = CoroutineScope(Dispatchers.Unconfined),
            )
        }

        val response =
            client.post("/ai/document-validator") {
                header("X-Org-Id", "org-1")
                contentType(ContentType.Application.Json)
                setBody("""{"documentId":"doc-1","siteId":"site-1"}""")
            }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains(""""draftAssetId":"asset-skeleton""""))
        assertEquals(listOf("create_draft_asset", "get_document_text"), mcp.calls)
        assertEquals("/assets/asset-skeleton/reject", rejectPath)
    }
}

private class RejectLlm : LlmClient {
    override suspend fun complete(request: LlmRequest) = LlmResponse("""{"status":"reject","explanation":"bad document"}""")
}

private class SkeletonMcp : McpToolClient {
    val calls = mutableListOf<String>()
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        calls += tool
        return """{"result":{"id":"asset-skeleton"}}"""
    }
}
