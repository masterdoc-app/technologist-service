package pro.masterdoc.technologist

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientCN
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.ContentType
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import javax.sql.DataSource
import java.util.UUID

private val log = LoggerFactory.getLogger("pro.masterdoc.technologist")

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8095
    val openRouterHttpsProxy =
        System.getenv("OPENROUTER_HTTPS_PROXY")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("HTTPS_PROXY")?.takeIf { it.isNotBlank() }
    val deps =
        TechnologistDeps(
            documentBaseUrl = System.getenv("DOCUMENT_BASE_URL") ?: "http://127.0.0.1:8093",
            documentMcpBaseUrl = System.getenv("DOCUMENT_MCP_BASE_URL") ?: "http://127.0.0.1:8097",
            mcpBaseUrl = System.getenv("MCP_BASE_URL") ?: "http://127.0.0.1:8094",
            maintenanceMcpBaseUrl = System.getenv("MAINTENANCE_MCP_BASE_URL") ?: "http://127.0.0.1:8099",
            catalogBaseUrl = System.getenv("CATALOG_BASE_URL") ?: "http://127.0.0.1:8091",
            maintenanceServiceBaseUrl = System.getenv("MAINTENANCE_SERVICE_BASE_URL") ?: "http://127.0.0.1:8098",
            dashboardBaseUrl = System.getenv("DASHBOARD_BASE_URL") ?: "http://127.0.0.1:8092",
            openRouterApiKey = System.getenv("OPENROUTER_API_KEY").orEmpty(),
            openRouterModel = System.getenv("OPENROUTER_MODEL") ?: "google/gemini-2.5-flash",
            openRouterHttpsProxy = openRouterHttpsProxy,
            smokeOrgIds = (System.getenv("SMOKE_ORG_IDS") ?: "383177088934346755").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        )
    log.info(
        "event=startup port={} documentBaseUrl={} documentMcpBaseUrl={} mcpBaseUrl={} maintenanceMcpBaseUrl={} catalogBaseUrl={} maintenanceServiceBaseUrl={} dashboardBaseUrl={} openRouterModel={} openRouterKeyConfigured={} openRouterHttpsProxy={} smokeOrgIds={}",
        port,
        deps.documentBaseUrl,
        deps.documentMcpBaseUrl,
        deps.mcpBaseUrl,
        deps.maintenanceMcpBaseUrl,
        deps.catalogBaseUrl,
        deps.maintenanceServiceBaseUrl,
        deps.dashboardBaseUrl,
        deps.openRouterModel,
        deps.openRouterApiKey.isNotBlank(),
        deps.openRouterHttpsProxy ?: "-",
        deps.smokeOrgIds.joinToString(","),
    )
    embeddedServer(Netty, port = port, host = "0.0.0.0") { module(deps) }.start(wait = true)
}

internal fun openRouterHttpClient(proxyUrl: String?): HttpClient =
    HttpClient(CIO) {
        install(ClientCN) { json(Json { ignoreUnknownKeys = true }) }
        install(HttpTimeout) {
            requestTimeoutMillis = 300_000
            connectTimeoutMillis = 60_000
            socketTimeoutMillis = 300_000
        }
        engine {
            requestTimeout = 300_000
            if (!proxyUrl.isNullOrBlank()) {
                proxy = ProxyBuilder.http(Url(proxyUrl))
            }
        }
    }

data class TechnologistDeps(
    val documentBaseUrl: String,
    val documentMcpBaseUrl: String,
    val mcpBaseUrl: String,
    val maintenanceMcpBaseUrl: String,
    val catalogBaseUrl: String,
    val maintenanceServiceBaseUrl: String,
    val dashboardBaseUrl: String = "http://127.0.0.1:8092",
    val openRouterApiKey: String = "",
    val openRouterModel: String = "google/gemini-2.5-flash",
    val openRouterHttpsProxy: String? = null,
    val smokeOrgIds: Set<String> = emptySet(),
    val http: HttpClient =
        HttpClient(CIO) {
            install(ClientCN) { json(Json { ignoreUnknownKeys = true }) }
        },
    val llm: LlmClient = OpenRouterClient(openRouterHttpClient(openRouterHttpsProxy), openRouterApiKey, openRouterModel),
    val mcp: McpToolClient = HttpMcpToolClient(http, mcpBaseUrl),
    val documentMcp: McpToolClient = HttpMcpToolClient(http, documentMcpBaseUrl),
    val maintenanceMcp: McpToolClient = HttpMcpToolClient(http, maintenanceMcpBaseUrl),
    val agentMcp: McpToolClient = RoutingMcpToolClient(mcp, documentMcp, maintenanceMcp),
    val workOrders: WorkOrderClient = HttpWorkOrderClient(http, dashboardBaseUrl),
)

fun Application.module(
    deps: TechnologistDeps,
    jobs: JobStore = JobStore(Db.connect()),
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
    val card = EquipmentCardAgent(deps.llm, deps.agentMcp)
    val mentor = MentorAgent(deps.llm, deps.documentMcp)
    routing {
        get("/health") { call.respond(mapOf("status" to "ok")) }
        post("/ai/mentor") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val userId = call.request.header("X-User-Id")?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("X-User-Id required")
            val req = call.receive<MentorRequest>()
            require(req.workOrderId.isNotBlank()) { "workOrderId required" }
            require(req.message.isNotBlank()) { "message required" }
            val wo = deps.workOrders.get(orgId, req.workOrderId)
            if (wo.assigneeId != userId) {
                log.warn(
                    "event=mentor_forbidden orgId={} workOrderId={} userId={} assigneeId={}",
                    orgId,
                    req.workOrderId,
                    userId,
                    wo.assigneeId ?: "-",
                )
                call.respondText("Only the work order assignee may use the mentor", status = HttpStatusCode.Forbidden)
                return@post
            }
            log.info(
                "event=mentor_started orgId={} workOrderId={} userId={} assetId={} title={} type={} status={} historyTurns={} messageChars={} messagePreview={}",
                orgId,
                wo.id,
                userId,
                wo.assetId,
                wo.title,
                wo.type,
                wo.status,
                req.history.size,
                req.message.length,
                oneLinePreview(req.message),
            )
            val reply = mentor.answer(wo, req.message, req.history, orgId)
            log.info(
                "event=mentor_ok orgId={} workOrderId={} replyChars={} replyPreview={}",
                orgId,
                wo.id,
                reply.length,
                oneLinePreview(reply),
            )
            call.respond(MentorResponse(reply = reply))
        }
        post("/ai/technologist") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<StartJobRequest>()
            val job = jobs.create(orgId, req.documentId, req.siteId, req.assetId)
            log.info(
                "event=job_accepted jobId={} orgId={} documentId={} siteId={} assetId={} status={} smoke={}",
                job.id,
                job.orgId,
                job.documentId,
                job.siteId,
                job.assetId,
                job.status,
                orgId in deps.smokeOrgIds,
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
            deps.http.post("${deps.maintenanceServiceBaseUrl}/maintenance-maps/$mapId/confirm") { header("X-Org-Id", orgId) }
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
            val req = call.receive<DocumentValidationRequest>()
            val smoke = orgId in deps.smokeOrgIds
            val createdSkeleton = req.assetId.isNullOrBlank()
            if (createdSkeleton && !smoke) {
                val existing =
                    findEquipmentHoldingSameDocumentContent(
                        http = deps.http,
                        documentBaseUrl = deps.documentBaseUrl,
                        catalogBaseUrl = deps.catalogBaseUrl,
                        orgId = orgId,
                        documentId = req.documentId,
                    )
                if (existing != null) {
                    log.info(
                        "event=validator_reject_duplicate_document orgId={} documentId={} assetId={} assetName={}",
                        orgId,
                        req.documentId,
                        existing.id,
                        existing.name,
                    )
                    call.respond(
                        DocumentValidatorResponse(
                            status = "reject",
                            explanation =
                                "Этот PDF уже привязан к оборудованию «${existing.name}». " +
                                    "Удалите оборудование, чтобы загрузить документ снова.",
                            draftAssetId = existing.id,
                        ),
                    )
                    return@post
                }
            }
            val assetId =
                if (createdSkeleton) {
                    createValidatorSkeleton(deps.mcp, orgId, req.siteId, req.documentId)
                } else {
                    req.assetId!!
                }
            if (!createdSkeleton) {
                linkDocumentToAsset(deps.http, deps.catalogBaseUrl, orgId, assetId, req.documentId)
            }
            val resolvedRequest = req.copy(assetId = assetId)
            log.info(
                "event=validator_started orgId={} documentId={} siteId={} assetId={} createdSkeleton={} smoke={}",
                orgId,
                req.documentId,
                req.siteId,
                assetId,
                createdSkeleton,
                smoke,
            )
            val result =
                if (smoke) {
                    DocumentValidationResult.Ok
                } else {
                    validator.validate(resolvedRequest, orgId)
                }
            if (result is DocumentValidationResult.Reject && createdSkeleton) {
                rejectSkeleton(deps.http, deps.catalogBaseUrl, orgId, assetId)
            }
            when (result) {
                DocumentValidationResult.Ok ->
                    log.info("event=validator_ok orgId={} documentId={} smoke={}", orgId, req.documentId, smoke)
                is DocumentValidationResult.Reject ->
                    log.warn(
                        "event=validator_reject orgId={} documentId={} explanation={}",
                        orgId,
                        req.documentId,
                        result.explanation.take(500),
                    )
                is DocumentValidationResult.NeedsReplace ->
                    log.info(
                        "event=validator_needs_replace orgId={} documentId={} obsoleteCount={} explanation={}",
                        orgId,
                        req.documentId,
                        result.obsoleteDocumentIds.size,
                        result.explanation.take(500),
                    )
            }
            call.respond(
                when (result) {
                    DocumentValidationResult.Ok ->
                        DocumentValidatorResponse(status = "ok", draftAssetId = assetId)
                    is DocumentValidationResult.Reject ->
                        DocumentValidatorResponse(
                            status = "reject",
                            explanation = result.explanation,
                            draftAssetId = assetId,
                        )
                    is DocumentValidationResult.NeedsReplace ->
                        DocumentValidatorResponse(
                            status = "needs_replace",
                            explanation = result.explanation,
                            obsoleteDocumentIds = result.obsoleteDocumentIds,
                            draftAssetId = assetId,
                        )
                },
            )
        }
        post("/ai/document-validator/confirm-replace") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<ReplaceConfirmationRequest>()
            log.info(
                "event=validator_replace_started orgId={} documentId={} obsoleteCount={}",
                orgId,
                req.documentId,
                req.obsoleteDocumentIds.size,
            )
            validator.confirmReplace(req, orgId)
            log.info("event=validator_replace_ok orgId={} documentId={}", orgId, req.documentId)
            call.respond(mapOf("status" to "ok"))
        }
        post("/ai/equipment-card") {
            val orgId = call.request.header("X-Org-Id") ?: "default-org"
            val req = call.receive<EquipmentCardRequest>()
            val smoke = orgId in deps.smokeOrgIds
            log.info(
                "event=equipment_card_started orgId={} documentId={} siteId={} assetId={} smoke={}",
                orgId,
                req.documentId,
                req.siteId,
                req.assetId,
                smoke,
            )
            val result =
                if (smoke) {
                    val raw = deps.mcp.call(orgId, "create_draft_asset", """{"name":"Smoke mock compressor","siteId":"${req.siteId}","documentIds":["${req.documentId}"]}""")
                    val asset = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject.let { it["result"]?.jsonObject ?: it }
                    EquipmentCardResult(asset["id"]!!.jsonPrimitive.content, asset)
                } else {
                    card.create(req, orgId)
                }
            log.info(
                "event=equipment_card_ok orgId={} documentId={} draftAssetId={} smoke={}",
                orgId,
                req.documentId,
                result.draftAssetId,
                smoke,
            )
            call.respond(result)
        }
    }
}

private suspend fun createValidatorSkeleton(mcp: McpToolClient, orgId: String, siteId: String, documentId: String): String {
    val raw =
        mcp.call(
            orgId,
            "create_draft_asset",
            """{"name":"Черновик документа","siteId":${JsonPrimitive(siteId)},"documentIds":[${JsonPrimitive(documentId)}]}""",
        )
    val asset = Json { ignoreUnknownKeys = true }.parseToJsonElement(raw).jsonObject.let { it["result"]?.jsonObject ?: it }
    return asset["id"]?.jsonPrimitive?.content ?: error("Skeleton asset creation returned no id")
}

@Serializable
private data class DocumentMetaBrief(val id: String, val sha256: String = "", val filename: String = "")

@Serializable
private data class DocumentListBrief(val items: List<DocumentMetaBrief> = emptyList())

@Serializable
private data class AssetBrief(val id: String, val name: String, val documentIds: List<String> = emptyList())

@Serializable
private data class AssetListBrief(val items: List<AssetBrief> = emptyList())

private suspend fun findEquipmentHoldingSameDocumentContent(
    http: HttpClient,
    documentBaseUrl: String,
    catalogBaseUrl: String,
    orgId: String,
    documentId: String,
): AssetBrief? =
    runCatching {
        val json = Json { ignoreUnknownKeys = true }
        val metaBody =
            http.get("$documentBaseUrl/documents/$documentId") { header("X-Org-Id", orgId) }.bodyAsText()
        val sha256 =
            json.decodeFromString(DocumentMetaBrief.serializer(), metaBody).sha256.takeIf { it.isNotBlank() }
                ?: return@runCatching null
        val twinsBody =
            http.get("$documentBaseUrl/documents?sha256=$sha256") {
                header("X-Org-Id", orgId)
            }.bodyAsText()
        val twinIds =
            json.decodeFromString(DocumentListBrief.serializer(), twinsBody).items.map { it.id }.toSet()
        if (twinIds.isEmpty()) return@runCatching null
        val assetsBody =
            http.get("$catalogBaseUrl/assets") { header("X-Org-Id", orgId) }.bodyAsText()
        val assets = json.decodeFromString(AssetListBrief.serializer(), assetsBody).items
        assets.firstOrNull { asset -> asset.documentIds.any { it in twinIds } }
    }.getOrNull()

private suspend fun linkDocumentToAsset(http: HttpClient, catalogBaseUrl: String, orgId: String, assetId: String, documentId: String) {
    http.patch("$catalogBaseUrl/assets/$assetId") {
        header("X-Org-Id", orgId)
        contentType(ContentType.Application.Json)
        setBody("""{"documentIds":[${JsonPrimitive(documentId)}]}""")
    }
}

private suspend fun rejectSkeleton(http: HttpClient, catalogBaseUrl: String, orgId: String, assetId: String) {
    http.post("$catalogBaseUrl/assets/$assetId/reject") { header("X-Org-Id", orgId) }
}

@Serializable
data class DocumentValidatorResponse(
    val status: String,
    val draftAssetId: String? = null,
    val explanation: String? = null,
    val obsoleteDocumentIds: List<String> = emptyList(),
)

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

class JobStore(private val dataSource: DataSource) {
    @Synchronized
    fun create(orgId: String, documentId: String, siteId: String, assetId: String): TechnologistJob =
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                findInFlight(connection, orgId, documentId)?.let {
                    connection.commit()
                    return@use it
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
                connection.prepareStatement(
                    """
                    INSERT INTO technologist_jobs
                        (id, org_id, document_id, site_id, asset_id, status)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, job.id)
                    statement.setString(2, job.orgId)
                    statement.setString(3, job.documentId)
                    statement.setString(4, job.siteId)
                    statement.setString(5, job.assetId)
                    statement.setString(6, job.status.name)
                    statement.executeUpdate()
                }
                connection.commit()
                job
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            }
        }

    fun get(orgId: String, id: String): TechnologistJob =
        getById(id).also { if (it.orgId != orgId) throw NoSuchElementException("Job not found") }

    fun getById(id: String): TechnologistJob =
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT * FROM technologist_jobs WHERE id = ?",
            ).use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { resultSet ->
                    if (!resultSet.next()) throw NoSuchElementException("Job not found")
                    resultSet.toJob()
                }
            }
        }

    fun update(id: String, transform: (TechnologistJob) -> TechnologistJob) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val current =
                    connection.prepareStatement(
                        "SELECT * FROM technologist_jobs WHERE id = ? FOR UPDATE",
                    ).use { statement ->
                        statement.setString(1, id)
                        statement.executeQuery().use { resultSet ->
                            if (!resultSet.next()) {
                                connection.commit()
                                return
                            }
                            resultSet.toJob()
                        }
                    }
                val updated = transform(current)
                connection.prepareStatement(
                    """
                    UPDATE technologist_jobs
                    SET status = ?, draft_asset_id = ?, draft_map_id = ?, error = ?, updated_at = NOW()
                    WHERE id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, updated.status.name)
                    statement.setNullableString(2, updated.draftAssetId)
                    statement.setNullableString(3, updated.draftMapId)
                    statement.setNullableString(4, updated.error)
                    statement.setString(5, id)
                    statement.executeUpdate()
                }
                connection.commit()
            } catch (error: Throwable) {
                connection.rollback()
                throw error
            }
        }
    }

    private fun findInFlight(connection: Connection, orgId: String, documentId: String): TechnologistJob? =
        connection.prepareStatement(
            """
            SELECT * FROM technologist_jobs
            WHERE org_id = ? AND document_id = ? AND status IN ('queued', 'running')
            ORDER BY updated_at DESC
            LIMIT 1
            FOR UPDATE
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, orgId)
            statement.setString(2, documentId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toJob() else null
            }
        }
}

private fun ResultSet.toJob() =
    TechnologistJob(
        id = getString("id"),
        orgId = getString("org_id"),
        documentId = getString("document_id"),
        siteId = getString("site_id"),
        assetId = getString("asset_id"),
        status = JobStatus.valueOf(getString("status")),
        draftAssetId = getString("draft_asset_id"),
        draftMapId = getString("draft_map_id"),
        error = getString("error"),
    )

private fun java.sql.PreparedStatement.setNullableString(index: Int, value: String?) {
    if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}
