package com.auraspace.app.mcp

import com.auraspace.app.model.ExecutionBudget
import com.auraspace.app.model.ExecutionMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Extended controller contract unifying MCP, REST API, and WebSocket controllers
 * while preserving backward compatibility with `McpBridgeDelegate`.
 */
interface ControllerBridgeDelegate : McpBridgeDelegate {
    fun getMachineReadableDocsJson(): JSONObject
    fun getFullStateJson(sessionId: String? = null): JSONObject
    suspend fun captureScreenshotBase64Json(): JSONObject

    fun startControlledTask(
        targetQuery: String,
        goal: String,
        mode: ExecutionMode = ExecutionMode.AI_ONLY,
        budget: ExecutionBudget = ExecutionBudget(),
        workflowId: String = "",
        variables: Map<String, String> = emptyMap(),
        controllerId: String = "external_api",
        controllerType: String = "REST_BOT",
        enqueueOnly: Boolean = false
    ): JSONObject

    suspend fun executeControlledCommand(
        controllerId: String,
        controllerType: String,
        toolName: String,
        args: JSONObject
    ): JSONObject

    fun listWorkflowsJson(): JSONArray
    fun saveWorkflowJson(workflowJson: JSONObject): JSONObject
    fun deleteWorkflowJson(workflowId: String): JSONObject
    fun runWorkflowNow(
        workflowId: String,
        controllerId: String = "external_api",
        controllerType: String = "REST_BOT",
        variablesOverride: Map<String, String> = emptyMap()
    ): JSONObject

    fun listQueueJson(): JSONArray
    fun enqueueTaskJson(taskJson: JSONObject): JSONObject
    fun cancelQueuedOrActiveTask(taskOrSessionId: String, controllerId: String = "external_api"): JSONObject

    fun pauseControlledSession(sessionId: String?, controllerId: String): JSONObject
    fun resumeControlledSession(sessionId: String?, controllerId: String): JSONObject
    fun cancelControlledSession(sessionId: String?, controllerId: String): JSONObject
    fun modifyControlledSession(sessionId: String?, patchJson: JSONObject, controllerId: String): JSONObject

    fun acquireControllerLease(
        controllerId: String,
        controllerType: String,
        sessionId: String = "",
        ttlMs: Long = 60_000L
    ): JSONObject

    fun releaseControllerLease(controllerId: String): JSONObject
    fun getControllerLeaseJson(): JSONObject

    fun dispatchExternalEvent(eventName: String, payload: JSONObject): JSONObject
    fun registerDynamicProviderJson(providerJson: JSONObject): JSONObject

    fun registerEventSink(id: String, sink: (JSONObject) -> Unit)
    fun unregisterEventSink(id: String)
}
