package com.auraspace.app.mcp

import android.util.Log
import com.auraspace.app.ai.AuraToolCatalog
import com.auraspace.app.ai.ObservationRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

interface McpBridgeDelegate {
    fun listRegisteredAppsJson(): JSONArray
    fun getStatusJson(): JSONObject
    fun startTask(targetQuery: String, goal: String, maxSteps: Int): JSONObject
    suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject
}

/**
 * Localhost-only (127.0.0.1) Model Context Protocol (MCP) JSON-RPC 2.0 HTTP bridge.
 * Allows external MCP-compatible AI clients on the same device or ADB-forwarded host
 * to inspect AuraSpace's registered apps, launch autonomous tasks, and invoke AuraSpace tools.
 * Disabled by default and guarded by a Keystore-encrypted bearer token.
 */
class LocalMcpServer(
    private val port: Int,
    private val expectedToken: String,
    private val delegate: McpBridgeDelegate
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start(): Boolean {
        if (isRunning) return true
        return runCatching {
            val loopback = InetAddress.getByName("127.0.0.1")
            val bindPort = if (port == 0) 0 else port.coerceIn(1024, 65535)
            val socket = ServerSocket(bindPort, 16, loopback)
            serverSocket = socket
            isRunning = true
            scope.launch { acceptLoop(socket) }
            Log.i(TAG, "Local MCP server listening on 127.0.0.1:${socket.localPort}")
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed to start MCP server on port $port: ${err.message}", err)
            isRunning = false
            false
        }
    }

    fun actualPort(): Int = serverSocket?.localPort ?: port

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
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
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val request = readHttpRequest(input) ?: run {
                writeHttpResponse(out, 400, """{"error":"Malformed HTTP request"}""")
                return
            }

            if (!isAuthorized(request.headers["authorization"])) {
                writeHttpResponse(out, 401, """{"error":"Unauthorized: valid Bearer token required"}""")
                return
            }

            if (request.method.equals("GET", ignoreCase = true) && request.path == "/health") {
                val health = JSONObject()
                    .put("status", "ok")
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("server", "AuraSpace-MCP")
                    .toString()
                writeHttpResponse(out, 200, health)
                return
            }

            if (!request.method.equals("POST", ignoreCase = true)) {
                writeHttpResponse(out, 405, """{"error":"Method not allowed; use POST /mcp or GET /health"}""")
                return
            }

            val rpcObj = runCatching { JSONObject(request.body) }.getOrNull()
            if (rpcObj == null) {
                val err = jsonRpcError(JSONObject.NULL, -32700, "Parse error: invalid JSON")
                writeHttpResponse(out, 400, err.toString())
                return
            }

            val id = rpcObj.opt("id") ?: JSONObject.NULL
            val method = rpcObj.optString("method", "").trim()
            val params = rpcObj.optJSONObject("params") ?: JSONObject()

            val responseJson = handleJsonRpc(id, method, params)
            writeHttpResponse(out, 200, responseJson.toString())
        }
    }

    internal fun handleJsonRpc(id: Any, method: String, params: JSONObject): JSONObject {
        return when (method) {
            "initialize" -> {
                val result = JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", false))
                            .put("resources", JSONObject().put("subscribe", false).put("listChanged", false))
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
                            .put(
                                "inputSchema",
                                JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray())
                            )
                    )
                    put(
                        JSONObject()
                            .put("name", "auraspace_get_status")
                            .put("description", "Get active agent execution status, app stack, task plan, and UI elements (redacted).")
                            .put(
                                "inputSchema",
                                JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray())
                            )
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
                                            .put("maxSteps", JSONObject().put("type", "integer").put("description", "Maximum steps (3 to 60)."))
                                    )
                                    .put("required", JSONArray().put("target").put("goal"))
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
                    "auraspace_get_status" -> delegate.getStatusJson()
                    "auraspace_start_task" -> {
                        val target = args.optString("target", "")
                        val goal = args.optString("goal", "")
                        val maxSteps = args.optInt("maxSteps", 25)
                        delegate.startTask(target, goal, maxSteps)
                    }
                    else -> runBlocking { delegate.executeToolCall(toolName, args) }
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
                    .put(
                        JSONObject()
                            .put("uri", "auraspace://registry")
                            .put("name", "Registered Apps & Websites")
                            .put("mimeType", "application/json")
                    )
                    .put(
                        JSONObject()
                            .put("uri", "auraspace://session")
                            .put("name", "Active Execution State")
                            .put("mimeType", "application/json")
                    )
                jsonRpcResult(id, JSONObject().put("resources", resources))
            }
            "resources/read" -> {
                val uri = params.optString("uri", "")
                val text = when (uri) {
                    "auraspace://registry" -> ObservationRedactor.redact(
                        JSONObject().put("apps", delegate.listRegisteredAppsJson()).toString(2)
                    )
                    "auraspace://session" -> ObservationRedactor.redact(
                        delegate.getStatusJson().toString(2)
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

    private fun writeHttpResponse(out: java.io.OutputStream, statusCode: Int, jsonBody: String) {
        val statusText = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        out.write(head)
        out.write(bodyBytes)
        out.flush()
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
        private const val PROTOCOL_VERSION = "2024-11-05"
    }
}
