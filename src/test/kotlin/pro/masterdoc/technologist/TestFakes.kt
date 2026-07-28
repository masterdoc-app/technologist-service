package pro.masterdoc.technologist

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

internal class RecordingTools(private val result: String) : McpToolClient {
    val calls = mutableListOf<String>()
    val arguments = mutableListOf<String>()
    override suspend fun call(orgId: String, tool: String, argumentsJson: String): String {
        calls += tool
        arguments += argumentsJson
        return result
    }
}
