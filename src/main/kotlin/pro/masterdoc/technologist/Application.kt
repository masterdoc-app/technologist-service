package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientCN
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8095
    val deps =
        TechnologistDeps(
            documentBaseUrl = System.getenv("DOCUMENT_BASE_URL") ?: "http://127.0.0.1:8093",
            mcpBaseUrl = System.getenv("MCP_BASE_URL") ?: "http://127.0.0.1:8094",
            catalogBaseUrl = System.getenv("CATALOG_BASE_URL") ?: "http://127.0.0.1:8091",
            dashboardBaseUrl = System.getenv("DASHBOARD_BASE_URL") ?: "http://127.0.0.1:8092",
        )
    embeddedServer(Netty, port = port, host = "0.0.0.0") { module(deps) }.start(wait = true)
}

data class TechnologistDeps(
    val documentBaseUrl: String,
    val mcpBaseUrl: String,
    val catalogBaseUrl: String,
    val dashboardBaseUrl: String,
    val extractor: ManualExtractor = HeuristicManualExtractor,
    val http: HttpClient =
        HttpClient(CIO) {
            install(ClientCN) { json(Json { ignoreUnknownKeys = true }) }
        },
)

fun Application.module(
    deps: TechnologistDeps,
    jobs: JobStore = JobStore(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respondText(cause.message ?: "Bad Request", status = HttpStatusCode.BadRequest)
        }
        exception<NoSuchElementException> { call, cause ->
            call.respondText(cause.message ?: "Not Found", status = HttpStatusCode.NotFound)
        }
    }
    val runner = TechnologistRunner(deps, jobs, scope)
    routing {
        get("/health") { call.respond(mapOf("status" to "ok")) }
        post("/ai/technologist") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<StartJobRequest>()
            val job = jobs.create(orgId, req.documentId, req.siteId ?: "default-site")
            if (job.status == JobStatus.queued) runner.enqueue(job.id)
            call.respond(HttpStatusCode.Accepted, job)
        }
        get("/ai/technologist/jobs/{id}") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            call.respond(jobs.get(orgId, call.parameters["id"]!!))
        }
        post("/ai/technologist/jobs/{id}/confirm-package") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val job = jobs.get(orgId, call.parameters["id"]!!)
            if (job.status != JobStatus.succeeded) throw IllegalArgumentException("Job not succeeded")
            val assetId = job.draftAssetId ?: throw IllegalArgumentException("No draft asset")
            val mapId = job.draftMapId ?: throw IllegalArgumentException("No draft map")
            deps.http.post("${deps.catalogBaseUrl}/assets/$assetId/confirm") { header("X-Org-Id", orgId) }
            deps.http.post("${deps.dashboardBaseUrl}/maintenance-maps/$mapId/confirm") { header("X-Org-Id", orgId) }
            call.respond(mapOf("status" to "confirmed", "assetId" to assetId, "mapId" to mapId))
        }
    }
}

@Serializable
data class StartJobRequest(val documentId: String, val siteId: String? = null)

@Serializable
enum class JobStatus { queued, running, succeeded, failed }

@Serializable
data class TechnologistJob(
    val id: String,
    val orgId: String,
    val documentId: String,
    val siteId: String,
    val status: JobStatus,
    val draftAssetId: String? = null,
    val draftMapId: String? = null,
    val error: String? = null,
)

class JobStore {
    private val byId = ConcurrentHashMap<String, TechnologistJob>()
    private val byDocument = ConcurrentHashMap<String, String>()

    fun create(orgId: String, documentId: String, siteId: String): TechnologistJob {
        byDocument["$orgId:$documentId"]?.let { existingId ->
            val existing = byId[existingId]
            if (existing != null && existing.status != JobStatus.failed) return existing
        }
        val job =
            TechnologistJob(
                id = UUID.randomUUID().toString(),
                orgId = orgId,
                documentId = documentId,
                siteId = siteId,
                status = JobStatus.queued,
            )
        byId[job.id] = job
        byDocument["$orgId:$documentId"] = job.id
        return job
    }

    fun get(orgId: String, id: String): TechnologistJob {
        val job = byId[id] ?: throw NoSuchElementException("Job not found")
        if (job.orgId != orgId) throw NoSuchElementException("Job not found")
        return job
    }

    fun getById(id: String): TechnologistJob =
        byId[id] ?: throw NoSuchElementException("Job not found")

    fun update(id: String, transform: (TechnologistJob) -> TechnologistJob) {
        val current = byId[id] ?: return
        byId[id] = transform(current)
    }
}

fun interface ManualExtractor {
    fun extract(manualText: String, siteId: String, documentId: String): ExtractedPackage
}

data class ExtractedPackage(
    val assetName: String,
    val category: String?,
    val mapTitle: String,
    val itemsJson: String,
)

object HeuristicManualExtractor : ManualExtractor {
    override fun extract(manualText: String, siteId: String, documentId: String): ExtractedPackage {
        val name =
            Regex("""компрессор[^\n]*""", RegexOption.IGNORE_CASE).find(manualText)?.value?.trim()
                ?: "Оборудование из руководства"
        val items =
            buildJsonArray {
                add(item("Визуальный осмотр утечек хладагента и масла", "inspection", 1, "days", "high", "ежедневно"))
                add(item("Проверка перепада давления на фильтре-осушителе", "inspection", 30, "days", "medium", "30 дней"))
                add(item("Замена фильтра-осушителя", "service", 365, "days", "medium", "раз в год"))
            }
        return ExtractedPackage(
            assetName = name.take(120),
            category = "refrigeration",
            mapTitle = "Карта обслуживания: $name",
            itemsJson = items.toString(),
        )
    }

    private fun item(
        title: String,
        kind: String,
        every: Int,
        unit: String,
        criticality: String,
        sourceRef: String,
    ) = buildJsonObject {
        put("title", title)
        put("kind", kind)
        put("interval", buildJsonObject { put("every", every); put("unit", unit) })
        put("criticality", criticality)
        put("sourceRef", sourceRef)
    }
}

class TechnologistRunner(
    private val deps: TechnologistDeps,
    private val jobs: JobStore,
    private val scope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun enqueue(jobId: String) {
        scope.launch { run(jobId) }
    }

    suspend fun run(jobId: String) {
        val job = jobs.getById(jobId)
        jobs.update(jobId) { it.copy(status = JobStatus.running) }
        try {
            val textResponse =
                deps.http.get("${deps.documentBaseUrl}/documents/${job.documentId}/text") {
                    header("X-Org-Id", job.orgId)
                }
            val text =
                if (textResponse.status == HttpStatusCode.OK) {
                    runCatching {
                        json.parseToJsonElement(textResponse.bodyAsText()).jsonObject["text"]?.jsonPrimitive?.content
                    }.getOrNull() ?: textResponse.bodyAsText()
                } else {
                    ""
                }
            val extracted = deps.extractor.extract(text.ifBlank { "компрессор" }, job.siteId, job.documentId)

            val assetArgs =
                buildJsonObject {
                    put("name", extracted.assetName)
                    put("siteId", job.siteId)
                    extracted.category?.let { put("category", it) }
                    put("documentIds", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(job.documentId)) })
                }
            val assetCall =
                deps.http.post("${deps.mcpBaseUrl}/mcp/tools/call") {
                    header("X-Org-Id", job.orgId)
                    contentType(ContentType.Application.Json)
                    setBody(
                        buildJsonObject {
                            put("name", "create_draft_asset")
                            put("arguments", assetArgs)
                        }.toString(),
                    )
                }
            val assetBody = json.parseToJsonElement(assetCall.bodyAsText()).jsonObject
            require(assetBody["ok"]?.jsonPrimitive?.content == "true") {
                assetBody["error"]?.toString() ?: "asset tool failed"
            }
            val draftAssetId = assetBody["result"]!!.jsonObject["id"]!!.jsonPrimitive.content

            val mapArgs =
                buildJsonObject {
                    put("assetId", draftAssetId)
                    put("title", extracted.mapTitle)
                    put("items", json.parseToJsonElement(extracted.itemsJson))
                }
            val mapCall =
                deps.http.post("${deps.mcpBaseUrl}/mcp/tools/call") {
                    header("X-Org-Id", job.orgId)
                    contentType(ContentType.Application.Json)
                    setBody(
                        buildJsonObject {
                            put("name", "create_draft_maintenance_map")
                            put("arguments", mapArgs)
                        }.toString(),
                    )
                }
            val mapBody = json.parseToJsonElement(mapCall.bodyAsText()).jsonObject
            require(mapBody["ok"]?.jsonPrimitive?.content == "true") {
                mapBody["error"]?.toString() ?: "map tool failed"
            }
            val draftMapId = mapBody["result"]!!.jsonObject["id"]!!.jsonPrimitive.content

            jobs.update(jobId) {
                it.copy(status = JobStatus.succeeded, draftAssetId = draftAssetId, draftMapId = draftMapId, error = null)
            }
        } catch (e: Exception) {
            jobs.update(jobId) { it.copy(status = JobStatus.failed, error = e.message) }
        }
    }
}
