package com.auraspace.app.mcp

import android.util.Log
import com.auraspace.app.ai.AuraToolCatalog
import com.auraspace.app.ai.ObservationRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface McpBridgeDelegate {
    fun listRegisteredAppsJson(): JSONArray
    fun getStatusJson(): JSONObject
    fun startTask(targetQuery: String, goal: String, maxSteps: Int): JSONObject
    suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject
}

/**
 * Unified Controller Server supporting:
 * 1. Model Context Protocol (MCP) JSON-RPC 2.0 (versions 2025-03-26 and 2024-11-05, Mcp-Session-Id, SSE stream)
 * 2. REST API (/api/v1/...) for scripts, cURL, Python/JS automations, workflows, queue, leases, and events
 * 3. WebSocket RFC 6455 (/ws) bidirectional event stream and interactive commands
 * 4. Loopback (127.0.0.1) by default or opt-in 0.0.0.0 for LAN access
 * 5. Bearer token auth with per-IP rate limiting (429 on >= 5 failed attempts) and ObservationRedactor protection
 */
class LocalMcpServer(
    private val port: Int,
    private val expectedToken: String,
    private val delegate: McpBridgeDelegate,
    private val remoteAccessEnabled: Boolean = false
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    private val failedAuthAttempts = ConcurrentHashMap<String, MutableList<Long>>()
    private val sseSessions = ConcurrentHashMap<String, OutputStream>()

    fun start(): Boolean {
        if (isRunning) return true
        return runCatching {
            val bindAddr = if (remoteAccessEnabled) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
            val bindPort = if (port == 0) 0 else port.coerceIn(1024, 65535)
            val socket = ServerSocket(bindPort, 32, bindAddr)
            serverSocket = socket
            isRunning = true
            scope.launch { acceptLoop(socket) }
            Log.i(TAG, "Unified controller server listening on ${bindAddr.hostAddress}:${socket.localPort} (remoteAccess=$remoteAccessEnabled)")
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed to start server on port $port: ${err.message}", err)
            isRunning = false
            false
        }
    }

    fun actualPort(): Int = serverSocket?.localPort ?: port

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        sseSessions.clear()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (isRunning && !socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            scope.launch { handleClient(client) }
        }
        isRunning = false
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 12_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val request = readHttpRequest(input) ?: run {
                writeHttpResponse(out, 400, """{"error":"Malformed HTTP request"}""")
                return
            }

            val clientIp = client.inetAddress?.hostAddress ?: "unknown"
            if (isRateLimited(clientIp)) {
                writeHttpResponse(out, 429, """{"error":"Too many failed authentication attempts. Please retry later."}""")
                return
            }

            if (!isAuthorized(request.headers["authorization"])) {
                recordFailedAuth(clientIp)
                writeHttpResponse(out, 401, """{"error":"Unauthorized: valid Bearer token required"}""")
                return
            }
            recordSuccessfulAuth(clientIp)

            val path = request.path.trim()
            val method = request.method.uppercase()

            if (method == "GET" && path == "/health") {
                val health = JSONObject()
                    .put("status", "ok")
                    .put("protocolVersions", JSONArray().put(PROTOCOL_VERSION_2025).put(PROTOCOL_VERSION_2024))
                    .put("server", "AuraSpace-Autonomous-Engine")
                    .put("remoteAccess", remoteAccessEnabled)
                    .toString()
                writeHttpResponse(out, 200, health)
                return
            }

            // WebSocket Upgrade check
            val upgrade = request.headers["upgrade"]?.trim()
            if (upgrade.equals("websocket", ignoreCase = true) || path == "/ws") {
                val secKey = request.headers["sec-websocket-key"]
                if (secKey != null) {
                    val acceptKey = WebSocketCodec.computeAcceptKey(secKey)
                    val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
                    out.write(handshake.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    handleWebSocketSession(sock, input, out)
                    return
                }
            }

            // SSE stream for MCP clients
            if (method == "GET" && path == "/mcp") {
                handleSseSession(sock, out)
                return
            }

            // REST API endpoints (/api/v1/...)
            if (path.startsWith("/api/v1/")) {
                handleRestApi(method, path, request, out)
                return
            }

            // MCP JSON-RPC endpoint (POST /mcp)
            if (method == "POST" && (path == "/mcp" || path == "/")) {
                val sessionIdHeader = request.headers["mcp-session-id"]
                    ?: "mcp_${UUID.randomUUID().toString().take(8)}"
                val rpcObj = runCatching { JSONObject(request.body) }.getOrNull()
                if (rpcObj == null) {
                    val err = jsonRpcError(JSONObject.NULL, -32700, "Parse error: invalid JSON")
                    writeHttpResponse(out, 400, err.toString(), mapOf("Mcp-Session-Id" to sessionIdHeader))
                    return
                }

                val hasId = rpcObj.has("id") && !rpcObj.isNull("id")
                val id = if (hasId) rpcObj.opt("id") ?: JSONObject.NULL else JSONObject.NULL
                val rpcMethod = rpcObj.optString("method", "").trim()
                val params = rpcObj.optJSONObject("params") ?: JSONObject()

                // JSON-RPC Notification: return 202 Accepted
                if (!hasId) {
                    handleJsonRpc(id, rpcMethod, params)
                    writeHttpEmpty(out, 202, mapOf("Mcp-Session-Id" to sessionIdHeader))
                    return
                }

                val responseJson = handleJsonRpc(id, rpcMethod, params)
                writeHttpResponse(out, 200, responseJson.toString(), mapOf("Mcp-Session-Id" to sessionIdHeader))
                return
            }

            writeHttpResponse(out, 404, """{"error":"Endpoint not found: $method $path"}""")
        }
    }

    private fun handleRestApi(method: String, path: String, request: ParsedHttpRequest, out: OutputStream) {
        val ctrl = delegate as? ControllerBridgeDelegate
        val subPath = path.removePrefix("/api/v1")

        when {
            method == "GET" && subPath == "/docs" -> {
                val docs = ctrl?.getMachineReadableDocsJson() ?: AuraToolCatalog.buildMachineReadableDocsJson()
                writeHttpResponse(out, 200, docs.toString())
            }
            method == "GET" && subPath == "/status" -> {
                val status = ctrl?.getFullStateJson() ?: delegate.getStatusJson()
                writeHttpResponse(out, 200, ObservationRedactor.redact(status.toString()))
            }
            method == "GET" && subPath == "/apps" -> {
                val apps = delegate.listRegisteredAppsJson()
                writeHttpResponse(out, 200, JSONObject().put("ok", true).put("apps", apps).toString())
            }
            method == "GET" && subPath == "/workflows" -> {
                val list = ctrl?.listWorkflowsJson() ?: JSONArray()
                writeHttpResponse(out, 200, JSONObject().put("ok", true).put("workflows", list).toString())
            }
            method == "POST" && subPath == "/workflows" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val res = ctrl?.saveWorkflowJson(bodyJson) ?: JSONObject().put("ok", false).put("message", "Workflows unsupported")
                writeHttpResponse(out, if (res.optBoolean("ok")) 200 else 400, res.toString())
            }
            method == "POST" && subPath == "/workflows/run" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val res = ctrl?.runWorkflowNow(
                    workflowId = bodyJson.optString("workflowId", bodyJson.optString("id")),
                    controllerId = bodyJson.optString("controllerId", "rest_api"),
                    controllerType = bodyJson.optString("controllerType", "REST_BOT")
                ) ?: JSONObject().put("ok", false).put("message", "Workflows unsupported")
                writeHttpResponse(out, if (res.optBoolean("ok")) 200 else 400, res.toString())
            }
            method == "GET" && subPath == "/queue" -> {
                val q = ctrl?.listQueueJson() ?: JSONArray()
                writeHttpResponse(out, 200, JSONObject().put("ok", true).put("queue", q).toString())
            }
            method == "POST" && subPath == "/queue" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val res = ctrl?.enqueueTaskJson(bodyJson) ?: JSONObject().put("ok", false).put("message", "Queue unsupported")
                writeHttpResponse(out, if (res.optBoolean("ok")) 200 else 400, res.toString())
            }
            method == "POST" && subPath == "/commands" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val toolName = bodyJson.optString("tool", bodyJson.optString("action"))
                val args = bodyJson.optJSONObject("arguments") ?: bodyJson.optJSONObject("args") ?: JSONObject()
                val controllerId = bodyJson.optString("controllerId", "rest_api")
                val controllerType = bodyJson.optString("controllerType", "REST_BOT")
                val res = runBlocking {
                    if (ctrl != null) {
                        ctrl.executeControlledCommand(controllerId, controllerType, toolName, args)
                    } else {
                        delegate.executeToolCall(toolName, args)
                    }
                }
                writeHttpResponse(out, 200, ObservationRedactor.redact(res.toString()))
            }
            method == "POST" && subPath == "/lease" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val res = ctrl?.acquireControllerLease(
                    controllerId = bodyJson.optString("controllerId", "rest_api"),
                    controllerType = bodyJson.optString("controllerType", "REST_BOT"),
                    sessionId = bodyJson.optString("sessionId", ""),
                    ttlMs = bodyJson.optLong("ttlMs", 60_000L)
                ) ?: JSONObject().put("ok", true)
                writeHttpResponse(out, if (res.optBoolean("ok")) 200 else 409, res.toString())
            }
            method == "DELETE" && subPath == "/lease" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val res = ctrl?.releaseControllerLease(bodyJson.optString("controllerId", "rest_api")) ?: JSONObject().put("ok", true)
                writeHttpResponse(out, 200, res.toString())
            }
            method == "POST" && subPath == "/events" -> {
                val bodyJson = runCatching { JSONObject(request.body) }.getOrDefault(JSONObject())
                val eventName = bodyJson.optString("event", bodyJson.optString("eventName"))
                val payload = bodyJson.optJSONObject("payload") ?: JSONObject()
                val res = ctrl?.dispatchExternalEvent(eventName, payload) ?: JSONObject().put("ok", false)
                writeHttpResponse(out, 200, res.toString())
            }
            else -> writeHttpResponse(out, 404, """{"error":"Unknown REST path: $method $path"}""")
        }
    }

    private fun handleWebSocketSession(sock: Socket, input: BufferedInputStream, out: OutputStream) {
        val ctrl = delegate as? ControllerBridgeDelegate
        val sinkId = "ws_${UUID.randomUUID().toString().take(8)}"
        ctrl?.registerEventSink(sinkId) { eventJson ->
            runCatching {
                WebSocketCodec.writeTextFrame(out, ObservationRedactor.redact(eventJson.toString()))
            }
        }

        try {
            while (isRunning && !sock.isClosed) {
                val frame = WebSocketCodec.readFrame(input) ?: break
                when (frame.opcode) {
                    WebSocketCodec.OP_TEXT -> {
                        val text = frame.textUtf8().trim()
                        val reqJson = runCatching { JSONObject(text) }.getOrNull()
                        val reply = if (reqJson != null) {
                            handleWsCommand(reqJson)
                        } else {
                            JSONObject().put("ok", false).put("error", "Malformed JSON")
                        }
                        WebSocketCodec.writeTextFrame(out, ObservationRedactor.redact(reply.toString()))
                    }
                    WebSocketCodec.OP_PING -> WebSocketCodec.writePongFrame(out, frame.payload)
                    WebSocketCodec.OP_CLOSE -> {
                        WebSocketCodec.writeCloseFrame(out)
                        break
                    }
                }
            }
        } catch (_: EOFException) {
        } catch (e: Exception) {
            Log.w(TAG, "WebSocket session ended: ${e.message}")
        } finally {
            ctrl?.unregisterEventSink(sinkId)
        }
    }

    private fun handleWsCommand(cmd: JSONObject): JSONObject {
        val type = cmd.optString("type", cmd.optString("action")).trim()
        val ctrl = delegate as? ControllerBridgeDelegate
        return when (type) {
            "status", "get_status" -> ctrl?.getFullStateJson() ?: delegate.getStatusJson()
            "list_apps" -> JSONObject().put("ok", true).put("apps", delegate.listRegisteredAppsJson())
            "execute_tool", "command" -> {
                val tool = cmd.optString("tool", cmd.optString("name"))
                val args = cmd.optJSONObject("args") ?: cmd.optJSONObject("arguments") ?: JSONObject()
                val cid = cmd.optString("controllerId", "ws_client")
                val ctype = cmd.optString("controllerType", "WEBSOCKET_BOT")
                runBlocking {
                    if (ctrl != null) {
                        ctrl.executeControlledCommand(cid, ctype, tool, args)
                    } else {
                        delegate.executeToolCall(tool, args)
                    }
                }
            }
            "run_workflow" -> ctrl?.runWorkflowNow(
                workflowId = cmd.optString("workflowId"),
                controllerId = cmd.optString("controllerId", "ws_client"),
                controllerType = cmd.optString("controllerType", "WEBSOCKET_BOT")
            ) ?: JSONObject().put("ok", false).put("message", "Workflows unsupported")
            "event" -> ctrl?.dispatchExternalEvent(
                eventName = cmd.optString("event", cmd.optString("eventName")),
                payload = cmd.optJSONObject("payload") ?: JSONObject()
            ) ?: JSONObject().put("ok", false)
            else -> JSONObject().put("ok", false).put("error", "Unknown command: $type")
        }
    }

    private fun handleSseSession(sock: Socket, out: OutputStream) {
        val sessionId = "sse_${UUID.randomUUID().toString().take(8)}"
        val ctrl = delegate as? ControllerBridgeDelegate
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: keep-alive\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.flush()

        val endpointEvent = "event: endpoint\r\ndata: /mcp\r\n\r\n"
        out.write(endpointEvent.toByteArray(StandardCharsets.UTF_8))
        out.flush()

        sseSessions[sessionId] = out
        ctrl?.registerEventSink(sessionId) { eventJson ->
            runCatching {
                val sseData = "event: message\r\ndata: ${ObservationRedactor.redact(eventJson.toString())}\r\n\r\n"
                synchronized(out) {
                    out.write(sseData.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        }

        try {
            while (isRunning && !sock.isClosed) {
                Thread.sleep(15_000L)
                synchronized(out) {
                    out.write(": ping\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            sseSessions.remove(sessionId)
            ctrl?.unregisterEventSink(sessionId)
        }
    }

    internal fun handleJsonRpc(id: Any, method: String, params: JSONObject): JSONObject {
        val ctrl = delegate as? ControllerBridgeDelegate
        return when (method) {
            "initialize" -> {
                val clientVersion = params.optString("protocolVersion", PROTOCOL_VERSION_2025)
                val agreedVersion = if (clientVersion == PROTOCOL_VERSION_2024) PROTOCOL_VERSION_2024 else PROTOCOL_VERSION_2025
                val result = JSONObject()
                    .put("protocolVersion", agreedVersion)
                    .put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", true))
                            .put("resources", JSONObject().put("subscribe", true).put("listChanged", true))
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "auraspace-android")
                            .put("version", "1.0.0")
                    )
                jsonRpcResult(id, result)
            }
            "notifications/initialized", "ping" -> jsonRpcResult(id, JSONObject())
            "tools/list" -> {
                val allTools = AuraToolCatalog.buildMcpToolsPayload().apply {
                    put(
                        JSONObject()
                            .put("name", "auraspace_list_registered_apps")
                            .put("description", "List all websites and installed apps registered in AuraSpace.")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()))
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_get_status")
                            .put("description", "Get active agent execution status, app stack, task plan, and UI elements (redacted).")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()))
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_start_task")
                            .put("description", "Start an autonomous task on a registered AuraSpace website or app.")
                            .put(
                                "inputSchema",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put("target", JSONObject().put("type", "string").put("description", "Registered app name, URL, or package name."))
                                            .put("goal", JSONObject().put("type", "string").put("description", "Autonomous task goal to execute."))
                                            .put("maxSteps", JSONObject().put("type", "integer").put("description", "Maximum steps (3 to 1000)."))
                                    )
                                    .put("required", JSONArray().put("target").put("goal"))
                            )
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_list_workflows")
                            .put("description", "List registered deterministic bot and hybrid workflows.")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()))
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_run_workflow")
                            .put("description", "Trigger a predefined bot workflow with zero token consumption or AI hybrid recovery.")
                            .put(
                                "inputSchema",
                                JSONObject()
                                    .put("type", "object")
                                    .put("properties", JSONObject().put("workflowId", JSONObject().put("type", "string").put("description", "ID of the workflow to run.")))
                                    .put("required", JSONArray().put("workflowId"))
                            )
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_acquire_lease")
                            .put("description", "Acquire exclusive execution lease for coordinated controller access.")
                            .put(
                                "inputSchema",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put("controllerId", JSONObject().put("type", "string"))
                                            .put("ttlMs", JSONObject().put("type", "integer"))
                                    )
                                    .put("required", JSONArray().put("controllerId"))
                            )
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_release_lease")
                            .put("description", "Release held controller execution lease.")
                            .put(
                                "inputSchema",
                                JSONObject()
                                    .put("type", "object")
                                    .put("properties", JSONObject().put("controllerId", JSONObject().put("type", "string")))
                                    .put("required", JSONArray().put("controllerId"))
                            )
                    )
                }
                jsonRpcResult(id, JSONObject().put("tools", allTools))
            }
            "tools/call" -> {
                val toolName = params.optString("name", "").trim()
                val args = params.optJSONObject("arguments") ?: JSONObject()
                if (toolName.isEmpty()) {
                    return jsonRpcError(id, -32602, "Missing tool name")
                }
                val payload = when (toolName) {
                    "auraspace_list_registered_apps" -> JSONObject()
                        .put("ok", true)
                        .put("apps", delegate.listRegisteredAppsJson())
                    "auraspace_get_status" -> ctrl?.getFullStateJson() ?: delegate.getStatusJson()
                    "auraspace_start_task" -> {
                        val target = args.optString("target", "")
                        val goal = args.optString("goal", "")
                        val maxSteps = args.optInt("maxSteps", 25)
                        delegate.startTask(target, goal, maxSteps)
                    }
                    "auraspace_list_workflows" -> JSONObject()
                        .put("ok", true)
                        .put("workflows", ctrl?.listWorkflowsJson() ?: JSONArray())
                    "auraspace_run_workflow" -> ctrl?.runWorkflowNow(
                        workflowId = args.optString("workflowId"),
                        controllerId = "mcp_client",
                        controllerType = "MCP_AI"
                    ) ?: JSONObject().put("ok", false)
                    "auraspace_acquire_lease" -> ctrl?.acquireControllerLease(
                        controllerId = args.optString("controllerId", "mcp_client"),
                        controllerType = "MCP_AI",
                        ttlMs = args.optLong("ttlMs", 60_000L)
                    ) ?: JSONObject().put("ok", true)
                    "auraspace_release_lease" -> ctrl?.releaseControllerLease(
                        controllerId = args.optString("controllerId", "mcp_client")
                    ) ?: JSONObject().put("ok", true)
                    else -> runBlocking {
                        if (ctrl != null) {
                            ctrl.executeControlledCommand("mcp_client", "MCP_AI", toolName, args)
                        } else {
                            delegate.executeToolCall(toolName, args)
                        }
                    }
                }
                val redactedText = ObservationRedactor.redact(payload.toString())
                val content = JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", redactedText)
                )
                jsonRpcResult(
                    id,
                    JSONObject()
                        .put("content", content)
                        .put("isError", !payload.optBoolean("ok", true))
                )
            }
            "resources/list" -> {
                val resources = JSONArray()
                    .put(JSONObject().put("uri", "auraspace://registry").put("name", "Registered Apps & Websites").put("mimeType", "application/json"))
                    .put(JSONObject().put("uri", "auraspace://session").put("name", "Active Execution State").put("mimeType", "application/json"))
                    .put(JSONObject().put("uri", "auraspace://workflows").put("name", "Deterministic & Hybrid Workflows").put("mimeType", "application/json"))
                    .put(JSONObject().put("uri", "auraspace://queue").put("name", "Persistent Task Queue").put("mimeType", "application/json"))
                jsonRpcResult(id, JSONObject().put("resources", resources))
            }
            "resources/read" -> {
                val uri = params.optString("uri", "")
                val text = when (uri) {
                    "auraspace://registry" -> ObservationRedactor.redact(
                        JSONObject().put("apps", delegate.listRegisteredAppsJson()).toString(2)
                    )
                    "auraspace://session" -> ObservationRedactor.redact(
                        (ctrl?.getFullStateJson() ?: delegate.getStatusJson()).toString(2)
                    )
                    "auraspace://workflows" -> ObservationRedactor.redact(
                        JSONObject().put("workflows", ctrl?.listWorkflowsJson() ?: JSONArray()).toString(2)
                    )
                    "auraspace://queue" -> ObservationRedactor.redact(
                        JSONObject().put("queue", ctrl?.listQueueJson() ?: JSONArray()).toString(2)
                    )
                    else -> return jsonRpcError(id, -32602, "Unknown resource URI: $uri")
                }
                val contents = JSONArray().put(
                    JSONObject()
                        .put("uri", uri)
                        .put("mimeType", "application/json")
                        .put("text", text)
                )
                jsonRpcResult(id, JSONObject().put("contents", contents))
            }
            else -> jsonRpcError(id, -32601, "Method not found: $method")
        }
    }

    private fun isRateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val list = failedAuthAttempts[ip] ?: return false
        synchronized(list) {
            list.removeAll { now - it > 60_000L }
            return list.size >= 5
        }
    }

    private fun recordFailedAuth(ip: String) {
        val now = System.currentTimeMillis()
        val list = failedAuthAttempts.computeIfAbsent(ip) { mutableListOf() }
        synchronized(list) {
            list.add(now)
        }
    }

    private fun recordSuccessfulAuth(ip: String) {
        failedAuthAttempts.remove(ip)
    }

    private fun isAuthorized(authHeader: String?): Boolean {
        val raw = authHeader?.trim().orEmpty()
        if (!raw.startsWith("Bearer ", ignoreCase = true)) return false
        val provided = raw.substringAfter(' ').trim()
        if (provided.isEmpty() || expectedToken.isEmpty()) return false
        return MessageDigest.isEqual(
            provided.toByteArray(StandardCharsets.UTF_8),
            expectedToken.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var prev = -1
        var sepMatch = 0
        while (headerBuf.size() < 16 * 1024) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            when (b) {
                '\r'.code -> sepMatch = if (sepMatch == 2) 3 else 1
                '\n'.code -> sepMatch = if (sepMatch == 1 || sepMatch == 3) sepMatch + 1 else 0
                else -> sepMatch = 0
            }
            if (sepMatch == 4 || (prev == '\n'.code && b == '\n'.code)) break
            prev = b
        }
        val headerStr = headerBuf.toString(StandardCharsets.UTF_8.name())
        val lines = headerStr.split(Regex("\r?\n")).filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqParts = lines[0].split(' ')
        if (reqParts.size < 2) return null
        val method = reqParts[0].trim()
        val path = reqParts[1].trim()
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase()] = lines[i].substring(colon + 1).trim()
            }
        }
        val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 512 * 1024)
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val r = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (r <= 0) break
            readTotal += r
        }
        val body = String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8)
        return ParsedHttpRequest(method, path, headers, body)
    }

    private fun writeHttpResponse(
        out: OutputStream,
        statusCode: Int,
        jsonBody: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val statusText = when (statusCode) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        synchronized(out) {
            out.write(head)
            out.write(bodyBytes)
            out.flush()
        }
    }

    private fun writeHttpEmpty(out: OutputStream, statusCode: Int, extraHeaders: Map<String, String> = emptyMap()) {
        val statusText = if (statusCode == 202) "Accepted" else "OK"
        val head = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        synchronized(out) {
            out.write(head)
            out.flush()
        }
    }

    private fun jsonRpcResult(id: Any, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("result", result)

    private fun jsonRpcError(id: Any, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        private const val TAG = "AuraMcpServer"
        const val PROTOCOL_VERSION_2025 = "2025-03-26"
        const val PROTOCOL_VERSION_2024 = "2024-11-05"
    }
}
