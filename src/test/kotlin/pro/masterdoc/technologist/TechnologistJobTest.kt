package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class TechnologistJobTest {
    @Test
    fun confirmPackageCallsMaintenanceService() = testApplication {
        var confirmedUrl: String? = null
        val engine =
            MockEngine { request ->
                if (request.url.encodedPath == "/maintenance-maps/map-1/confirm") {
                    confirmedUrl = request.url.toString()
                }
                respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        val upstream =
            HttpClient(engine) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }
        val jobs = TestDb.jobs()
        val job = jobs.create("org-1", "doc-1", "site-1", "asset-1")
        jobs.update(job.id) { it.copy(status = JobStatus.succeeded, draftMapId = "map-1") }
        application {
            module(
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://technologist-mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    http = upstream,
                ),
                jobs,
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            )
        }

        val response =
            client.post("/ai/technologist/jobs/${job.id}/confirm-package") {
                header("X-Org-Id", "org-1")
            }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("http://maintenance-service/maintenance-maps/map-1/confirm", confirmedUrl)
    }

    @Test
    fun runnerCreatesMapForExistingAssetWithoutConfirm() =
        runBlocking {
            var confirmCalled = false
            val fixture =
                this::class.java.classLoader.getResource("fixtures/sample-manual.txt")!!.readText()
            val engine =
                MockEngine { request ->
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("/content") ->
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
                            assertTrue(body.contains("create_draft_maintenance_map"))
                            assertTrue(!body.contains("create_draft_asset"))
                            respond(
                                """{"ok":true,"result":{"id":"map-draft-1","status":"draft","source":"ai_generated"}}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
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
            val jobs = TestDb.jobs()
            val deps =
                TechnologistDeps(
                    documentBaseUrl = "http://document",
                    documentMcpBaseUrl = "http://document-mcp",
                    mcpBaseUrl = "http://mcp",
                    maintenanceMcpBaseUrl = "http://maintenance-mcp",
                    catalogBaseUrl = "http://catalog",
                    maintenanceServiceBaseUrl = "http://maintenance-service",
                    http = http,
                    smokeOrgIds = setOf("org-1"),
                )
            val job = jobs.create("org-1", "doc-1", "site-1", "asset-1")
            TechnologistRunner(deps, jobs, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
                .run(job.id)
            val done = jobs.get("org-1", job.id)
            assertEquals(JobStatus.succeeded, done.status)
            assertEquals(null, done.draftAssetId)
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
