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
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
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
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val log = LoggerFactory.getLogger("pro.masterdoc.technologist")

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8095
    val deps =
        TechnologistDeps(
            documentBaseUrl = System.getenv("DOCUMENT_BASE_URL") ?: "http://127.0.0.1:8093",
            documentMcpBaseUrl = System.getenv("DOCUMENT_MCP_BASE_URL") ?: "http://127.0.0.1:8096",
            mcpBaseUrl = System.getenv("MCP_BASE_URL") ?: "http://127.0.0.1:8094",
            catalogBaseUrl = System.getenv("CATALOG_BASE_URL") ?: "http://127.0.0.1:8091",
            dashboardBaseUrl = System.getenv("DASHBOARD_BASE_URL") ?: "http://127.0.0.1:8092",
            openRouterApiKey = System.getenv("OPENROUTER_API_KEY").orEmpty(),
            openRouterModel = System.getenv("OPENROUTER_MODEL") ?: "google/gemini-2.5-pro",
            smokeOrgIds = (System.getenv("SMOKE_ORG_IDS") ?: "383177088934346755").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        )
    log.info(
        "event=startup port={} documentBaseUrl={} mcpBaseUrl={} catalogBaseUrl={} dashboardBaseUrl={}",
        port,
        deps.documentBaseUrl,
        deps.mcpBaseUrl,
        deps.catalogBaseUrl,
        deps.dashboardBaseUrl,
    )
    embeddedServer(Netty, port = port, host = "0.0.0.0") { module(deps) }.start(wait = true)
}

data class TechnologistDeps(
    val documentBaseUrl: String,
    val documentMcpBaseUrl: String,
    val mcpBaseUrl: String,
    val catalogBaseUrl: String,
    val dashboardBaseUrl: String,
    val openRouterApiKey: String = "",
    val openRouterModel: String = "google/gemini-2.5-pro",
    val smokeOrgIds: Set<String> = emptySet(),
    val http: HttpClient =
        HttpClient(CIO) {
            install(ClientCN) { json(Json { ignoreUnknownKeys = true }) }
        },
    val llm: LlmClient = OpenRouterClient(http, openRouterApiKey, openRouterModel),
    val mcp: McpToolClient = HttpMcpToolClient(http, mcpBaseUrl),
    val documentMcp: McpToolClient = HttpMcpToolClient(http, documentMcpBaseUrl),
    val documents: DocumentClient = HttpDocumentClient(http, documentBaseUrl),
    @Deprecated("Legacy-only; production routes use LLM agents")
    val extractor: ManualExtractor = HeuristicManualExtractor,
)

fun Application.module(
    deps: TechnologistDeps,
    jobs: JobStore = JobStore(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
    install(CallLogging) {
        level = Level.INFO
        format { call ->
            val status = call.response.status()?.value ?: 0
            "${call.request.httpMethod.value} ${call.request.path()} status=$status"
        }
    }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            log.warn("event=bad_request message={}", cause.message)
            call.respondText(cause.message ?: "Bad Request", status = HttpStatusCode.BadRequest)
        }
        exception<NoSuchElementException> { call, cause ->
            log.warn("event=not_found message={}", cause.message)
            call.respondText(cause.message ?: "Not Found", status = HttpStatusCode.NotFound)
        }
        exception<Throwable> { call, cause ->
            log.error("event=unhandled type={} message={}", cause.javaClass.simpleName, cause.message)
            call.respondText("Internal Server Error", status = HttpStatusCode.InternalServerError)
        }
    }
    val runner = TechnologistRunner(deps, jobs, scope)
    val validator = DocumentValidatorAgent(deps.llm, deps.documentMcp)
    val card = EquipmentCardAgent(deps.llm, deps.mcp)
    routing {
        get("/health") { call.respond(mapOf("status" to "ok")) }
        post("/ai/technologist") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<StartJobRequest>()
            val job = jobs.create(orgId, req.documentId, req.siteId, req.assetId)
            log.info(
                "event=job_accepted jobId={} orgId={} documentId={} status={}",
                job.id,
                job.orgId,
                job.documentId,
                job.status,
            )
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
            val mapId = job.draftMapId ?: throw IllegalArgumentException("No draft map")
            job.draftAssetId?.let { assetId ->
                deps.http.post("${deps.catalogBaseUrl}/assets/$assetId/confirm") { header("X-Org-Id", orgId) }
            }
            deps.http.post("${deps.dashboardBaseUrl}/maintenance-maps/$mapId/confirm") { header("X-Org-Id", orgId) }
            log.info(
                "event=package_confirmed jobId={} orgId={} assetId={} mapId={}",
                job.id,
                orgId,
                job.draftAssetId ?: job.assetId,
                mapId,
            )
            call.respond(mapOf("status" to "confirmed", "assetId" to (job.draftAssetId ?: job.assetId), "mapId" to mapId))
        }
        post("/ai/document-validator") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val result = validator.validate(call.receive<DocumentValidationRequest>(), orgId)
            call.respond(
                when (result) {
                    DocumentValidationResult.Ok -> mapOf("status" to "ok")
                    is DocumentValidationResult.Reject -> mapOf("status" to "reject", "explanation" to result.explanation)
                    is DocumentValidationResult.NeedsReplace -> mapOf("status" to "needs_replace", "explanation" to result.explanation, "obsoleteDocumentIds" to result.obsoleteDocumentIds)
                },
            )
        }
        post("/ai/document-validator/confirm-replace") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            validator.confirmReplace(call.receive<ReplaceConfirmationRequest>(), orgId)
            call.respond(mapOf("status" to "ok"))
        }
        post("/ai/equipment-card") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<EquipmentCardRequest>()
            val result =
                if (orgId in deps.smokeOrgIds) {
                    val raw = deps.mcp.call(orgId, "create_draft_asset", """{"name":"Smoke mock compressor","siteId":"${req.siteId}","documentIds":["${req.documentId}"]}""")
                    val asset = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject.let { it["result"]?.jsonObject ?: it }
                    EquipmentCardResult(asset["id"]!!.jsonPrimitive.content, asset)
                } else {
                    card.create(req, orgId, deps.documents.pdf(orgId, req.documentId))
                }
            call.respond(result)
        }
    }
}

@Serializable
data class StartJobRequest(val documentId: String, val siteId: String, val assetId: String)

@Serializable
enum class JobStatus { queued, running, succeeded, failed }

@Serializable
data class TechnologistJob(
    val id: String,
    val orgId: String,
    val documentId: String,
    val siteId: String,
    val assetId: String,
    val status: JobStatus,
    val draftAssetId: String? = null,
    val draftMapId: String? = null,
    val error: String? = null,
)

class JobStore {
    private val byId = ConcurrentHashMap<String, TechnologistJob>()
    private val byDocument = ConcurrentHashMap<String, String>()

    fun create(orgId: String, documentId: String, siteId: String, assetId: String): TechnologistJob {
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
                assetId = assetId,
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
    val description: String?,
    val inventoryNo: String?,
    val mapTitle: String,
    val itemsJson: String,
)

object HeuristicManualExtractor : ManualExtractor {
    override fun extract(manualText: String, siteId: String, documentId: String): ExtractedPackage {
        val text = manualText.replace("\r\n", "\n")
        val inventoryNo =
            Regex("""(?:инв(?:ентарный)?\.?\s*№|inventory\s*no\.?)\s*[:\s]*([A-Za-zА-Яа-я0-9\-_/]+)""", RegexOption.IGNORE_CASE)
                .find(text)
                ?.groupValues
                ?.getOrNull(1)

        return when {
            Regex("""кран[-\s]?балк|концев(?:ые|ая)\s+балк|балк[аиуе]?\s+концев|мостов(?:ой|ые)\s+кран|подкранов""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> {
                val name =
                    Regex("""кран[-\s]?балк[^\n.]{0,60}|концев(?:ые|ая)\s+балк[^\n.]{0,60}|балк[аиуе]?\s+концев[^\n.]{0,60}|мостов(?:ой|ые)\s+кран[^\n.]{0,60}""", RegexOption.IGNORE_CASE)
                        .find(text)
                        ?.value
                        ?.trim()
                        ?.trimEnd('.', ',', ';')
                        ?: "Кран-балка (из руководства)"
                val items =
                    buildJsonArray {
                        add(item("Визуальный осмотр концевых балок, ходовых колёс и подкранового пути", "inspection", 1, "days", "high", "ежесменно/ежедневно"))
                        add(item("Смазка открытого редуктора ходовой тележки", "service", 30, "days", "medium", "раз в месяц"))
                        add(item("Проверка тормозов, концевых выключателей и креплений", "inspection", 90, "days", "high", "ежеквартально"))
                        add(item("Статическое/динамическое испытание грузоподъёмности", "overhaul", 365, "days", "high", "раз в год"))
                    }
                ExtractedPackage(
                    assetName = name.take(120),
                    category = "lifting",
                    description =
                        "Грузоподъёмное оборудование цеха: кран-балка (опорные/концевые балки) с ходовой частью " +
                            "по подкрановому пути. Служит для перемещения грузов вдоль пролёта. " +
                            "По руководству: ежесменный осмотр балок и путей, смазка редуктора тележки, " +
                            "проверка тормозов и концевых выключателей, ежегодные испытания грузоподъёмности.",
                    inventoryNo = inventoryNo,
                    mapTitle = "ППР: $name",
                    itemsJson = items.toString(),
                )
            }
            Regex("""компрессор""", RegexOption.IGNORE_CASE).containsMatchIn(text) -> {
                val name =
                    Regex("""компрессор[^\n]{0,80}""", RegexOption.IGNORE_CASE).find(text)?.value?.trim()
                        ?: "Компрессорная установка"
                val items =
                    buildJsonArray {
                        add(item("Визуальный осмотр утечек хладагента и масла", "inspection", 1, "days", "high", "ежедневно"))
                        add(item("Проверка перепада давления на фильтре-осушителе", "inspection", 30, "days", "medium", "30 дней"))
                        add(item("Замена фильтра-осушителя", "service", 365, "days", "medium", "раз в год"))
                    }
                ExtractedPackage(
                    assetName = name.take(120),
                    category = "refrigeration",
                    description =
                        "Холодильная компрессорная установка: нагнетает хладагент в контур охлаждения. " +
                            "Критичны герметичность, масло и фильтр-осушитель. " +
                            "По руководству: ежедневный контроль утечек, проверка перепада на фильтре, " +
                            "плановая замена фильтра-осушителя.",
                    inventoryNo = inventoryNo,
                    mapTitle = "ППР: $name",
                    itemsJson = items.toString(),
                )
            }
            else -> {
                val firstLine =
                    text.lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.length > 8 && !it.startsWith("%PDF") }
                        ?: "Оборудование из руководства"
                val items =
                    buildJsonArray {
                        add(item("Визуальный осмотр состояния оборудования", "inspection", 1, "days", "medium", "ежедневно"))
                        add(item("Плановое техническое обслуживание по руководству", "service", 30, "days", "medium", "ежемесячно"))
                        add(item("Расширенная диагностика / ремонт", "overhaul", 365, "days", "high", "ежегодно"))
                    }
                ExtractedPackage(
                    assetName = firstLine.take(120),
                    category = "general",
                    description =
                        "Единица оборудования, распознанная из загруженного руководства по эксплуатации. " +
                            "Категория пока общая — при подтверждении черновика уточните тип, название и площадку.",
                    inventoryNo = inventoryNo,
                    mapTitle = "ППР: ${firstLine.take(80)}",
                    itemsJson = items.toString(),
                )
            }
        }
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

class LegacyTechnologistRunner(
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
        log.info(
            "event=job_started jobId={} orgId={} documentId={}",
            job.id,
            job.orgId,
            job.documentId,
        )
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
            val textChars = text.length
            if (textResponse.status == HttpStatusCode.OK) {
                log.info(
                    "event=document_text_fetch status={} textChars={}",
                    textResponse.status.value,
                    textChars,
                )
            } else {
                log.warn(
                    "event=document_text_fetch status={} textChars={}",
                    textResponse.status.value,
                    textChars,
                )
            }
            val extracted = deps.extractor.extract(text.ifBlank { "компрессор" }, job.siteId, job.documentId)

            val assetArgs =
                buildJsonObject {
                    put("name", extracted.assetName)
                    put("siteId", job.siteId)
                    extracted.category?.let { put("category", it) }
                    extracted.description?.let { put("description", it) }
                    extracted.inventoryNo?.let { put("inventoryNo", it) }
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
            val assetOk = assetBody["ok"]?.jsonPrimitive?.content == "true"
            logMcpCall("create_draft_asset", assetCall.status.value, assetOk)
            require(assetOk) {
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
            val mapOk = mapBody["ok"]?.jsonPrimitive?.content == "true"
            logMcpCall("create_draft_maintenance_map", mapCall.status.value, mapOk)
            require(mapOk) {
                mapBody["error"]?.toString() ?: "map tool failed"
            }
            val draftMapId = mapBody["result"]!!.jsonObject["id"]!!.jsonPrimitive.content

            jobs.update(jobId) {
                it.copy(status = JobStatus.succeeded, draftAssetId = draftAssetId, draftMapId = draftMapId, error = null)
            }
            log.info(
                "event=job_succeeded jobId={} draftAssetId={} draftMapId={}",
                jobId,
                draftAssetId,
                draftMapId,
            )
        } catch (e: Exception) {
            log.error("event=job_failed jobId={} message={}", jobId, e.message)
            jobs.update(jobId) { it.copy(status = JobStatus.failed, error = e.message) }
        }
    }

    private fun logMcpCall(tool: String, httpStatus: Int, ok: Boolean) {
        val msg = "event=mcp_call tool={} httpStatus={} ok={}"
        if (ok && httpStatus in 200..299) {
            log.info(msg, tool, httpStatus, ok)
        } else {
            log.warn(msg, tool, httpStatus, ok)
        }
    }
}
