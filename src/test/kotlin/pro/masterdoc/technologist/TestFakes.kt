package pro.masterdoc.technologist

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.containers.PostgreSQLContainer

internal object TestDb {
    private val postgres =
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("technologist")
            .withUsername("technologist")
            .withPassword("technologist")

    @Synchronized
    fun jobs(): JobStore = store(clear = true)

    @Synchronized
    fun persistedJobs(): JobStore = store(clear = false)

    private fun store(clear: Boolean): JobStore {
        if (!postgres.isRunning) {
            try {
                postgres.start()
            } catch (error: IllegalStateException) {
                assumeTrue(false, "Docker is required for PostgreSQL-backed tests: ${error.message}")
                error("unreachable")
            }
        }
        val dataSource = Db.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        if (clear) {
            dataSource.connection.use {
                it.createStatement().use { statement -> statement.executeUpdate("TRUNCATE technologist_jobs") }
            }
        }
        return JobStore(dataSource)
    }
}

internal class FakeLlm(
    private val content: String = "",
    private val toolCalls: List<LlmToolCall> = emptyList(),
    private val failOnCall: Boolean = false,
) : LlmClient {
    var calls = 0
    override suspend fun complete(request: LlmRequest): LlmResponse {
        calls++
        if (failOnCall) error("OpenRouter must not be called")
        return LlmResponse(content, if (calls == 1) toolCalls else emptyList())
    }
}

internal class SequencingLlm(private val responses: List<LlmResponse>) : LlmClient {
    var calls = 0
    val requests = mutableListOf<LlmRequest>()
    override suspend fun complete(request: LlmRequest): LlmResponse {
        requests += request
        val index = calls.coerceAtMost(responses.lastIndex)
        calls++
        return responses[index]
    }
}

internal class RecordingTools(
    private val result: String = "{}",
    private val byTool: Map<String, String> = emptyMap(),
) : McpToolClient {
    val calls = mutableListOf<String>()
    val arguments = mutableListOf<String>()
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        calls += tool
        arguments += argumentsJson
        return byTool[tool] ?: result
    }
}
