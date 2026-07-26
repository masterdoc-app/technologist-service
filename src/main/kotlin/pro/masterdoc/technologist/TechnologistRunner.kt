package pro.masterdoc.technologist

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class TechnologistRunner(
    private val deps: TechnologistDeps,
    val jobs: JobStore,
    private val scope: CoroutineScope,
) {
    fun enqueue(jobId: String) {
        scope.launch { run(jobId) }
    }

    suspend fun run(jobId: String) {
        val job = jobs.getById(jobId)
        jobs.update(jobId) { it.copy(status = JobStatus.running) }
        try {
            val mapId =
                if (job.orgId in deps.smokeOrgIds) {
                    createSmokeMap(job)
                } else {
                    val pdf = deps.documents.pdf(job.orgId, job.documentId)
                    TechnologistAgent(deps.llm, deps.mcp).createMap(job.documentId, job.siteId, job.assetId, job.orgId, pdf)
                }
            jobs.update(jobId) { it.copy(status = JobStatus.succeeded, draftMapId = mapId, error = null) }
        } catch (e: Exception) {
            jobs.update(jobId) { it.copy(status = JobStatus.failed, error = e.message) }
        }
    }

    private suspend fun createSmokeMap(job: TechnologistJob): String {
        val items =
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("title", "Visual inspection")
                        put("kind", "inspection")
                        put("interval", buildJsonObject { put("every", 1); put("unit", "days") })
                        put("criticality", "medium")
                    },
                )
                add(
                    buildJsonObject {
                        put("title", "Routine service")
                        put("kind", "service")
                        put("interval", buildJsonObject { put("every", 30); put("unit", "days") })
                        put("criticality", "medium")
                    },
                )
                add(
                    buildJsonObject {
                        put("title", "Annual overhaul")
                        put("kind", "overhaul")
                        put("interval", buildJsonObject { put("every", 365); put("unit", "days") })
                        put("criticality", "high")
                    },
                )
            }
        val result =
            deps.mcp.call(
                job.orgId,
                "create_draft_maintenance_map",
                buildJsonObject { put("assetId", job.assetId); put("title", "PPR: Smoke mock compressor"); put("items", items) }.toString(),
            )
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val body = json.parseToJsonElement(result).jsonObject
        return (body["result"]?.jsonObject ?: body)["id"]!!.jsonPrimitive.content
    }
}
