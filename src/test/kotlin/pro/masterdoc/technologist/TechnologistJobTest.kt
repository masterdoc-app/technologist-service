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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class TechnologistJobTest {
    @Test
    fun runnerCreatesDraftsViaMcpWithoutConfirm() =
        runBlocking {
            var confirmCalled = false
            val fixture =
                this::class.java.classLoader.getResource("fixtures/sample-manual.txt")!!.readText()
            val engine =
                MockEngine { request ->
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("/text") ->
                            respond(
                                """{"text":${jsonString(fixture)}}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        path == "/mcp/tools/call" -> {
                            val body =
                                when (val content = request.body) {
                                    is TextContent -> content.text
                                    else -> ""
                                }
                            assertTrue(!body.contains("confirm"), "MCP must not confirm")
                            if (body.contains("create_draft_asset")) {
                                respond(
                                    """{"ok":true,"result":{"id":"asset-draft-1","status":"draft","source":"ai_generated"}}""",
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, "application/json"),
                                )
                            } else {
                                respond(
                                    """{"ok":true,"result":{"id":"map-draft-1","status":"draft","source":"ai_generated"}}""",
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, "application/json"),
                                )
                            }
                        }
                        path.contains("/confirm") -> {
                            confirmCalled = true
                            respond("{}", HttpStatusCode.OK)
                        }
                        else ->
                            respond(
                                "{}",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                    }
                }
            val http =
                HttpClient(engine) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            val jobs = JobStore()
            val deps =
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    mcpBaseUrl = "http://mcp",
                    catalogBaseUrl = "http://catalog",
                    dashboardBaseUrl = "http://dashboard",
                    http = http,
                )
            val job = jobs.create("org-1", "doc-1", "site-1")
            TechnologistRunner(deps, jobs, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
                .run(job.id)
            val done = jobs.get("org-1", job.id)
            assertEquals(JobStatus.succeeded, done.status)
            assertEquals("asset-draft-1", done.draftAssetId)
            assertEquals("map-draft-1", done.draftMapId)
            assertTrue(!confirmCalled)
        }
}

private fun jsonString(s: String): String =
    buildString {
        append('"')
        s.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        append('"')
    }
