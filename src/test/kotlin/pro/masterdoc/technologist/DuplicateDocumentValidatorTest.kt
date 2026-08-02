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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class DuplicateDocumentValidatorTest {
    @Test
    fun sameSha256AlreadyOnEquipmentRejectsWithoutNewSkeleton() = testApplication {
        val mcp = RecordingMcp()
        val http =
            HttpClient(
                MockEngine { request ->
                    val path = request.url.encodedPath
                    val responseBody =
                        when {
                            path == "/documents/doc-new" ->
                                """{"id":"doc-new","sha256":"abc123","filename":"bridge.pdf","orgId":"org-1"}"""
                            path == "/documents" && request.url.parameters["sha256"] == "abc123" ->
                                """{"items":[{"id":"doc-old","sha256":"abc123"},{"id":"doc-new","sha256":"abc123"}]}"""
                            path == "/assets" ->
                                """{"items":[{"id":"asset-1","name":"Мост","documentIds":["doc-old"],"status":"active"}]}"""
                            else -> "{}"
                        }
                    respond(responseBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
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
                    http = http,
                    llm = OkLlm(),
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
                setBody("""{"documentId":"doc-new","siteId":"site-1"}""")
            }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains(""""status":"reject""""), body)
        assertTrue(body.contains("Удалите оборудование"), body)
        assertFalse(mcp.calls.contains("create_draft_asset"), "must not create a second skeleton")
    }
}

private class OkLlm : LlmClient {
    override suspend fun complete(request: LlmRequest) = LlmResponse("""{"status":"ok"}""")
}

private class RecordingMcp : McpToolClient {
    val calls = mutableListOf<String>()
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        calls += tool
        return """{"result":{"id":"asset-skeleton"}}"""
    }
}
