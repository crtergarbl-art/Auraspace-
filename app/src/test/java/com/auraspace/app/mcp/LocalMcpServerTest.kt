package com.auraspace.app.mcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalMcpServerTest {

    private var server: LocalMcpServer? = null

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun startTestServer(): Pair<Int, String> {
        val token = "mcp_test_secret_token_abc123"
        val delegate = object : McpBridgeDelegate {
            override fun listRegisteredAppsJson(): JSONArray = JSONArray().put(
                JSONObject()
                    .put("id", "web_1")
                    .put("name", "Portal")
                    .put("type", "WEB_APP")
                    .put("target", "https://portal.example.com")
            )

            override fun getStatusJson(): JSONObject = JSONObject()
                .put("ok", true)
                .put("runState", "IDLE")
                .put("secretLeakCheck", "Bearer leaked_token_should_be_masked_12345")

            override fun startTask(targetQuery: String, goal: String, maxSteps: Int): JSONObject =
                JSONObject().put("ok", true).put("target", targetQuery).put("goal", goal).put("maxSteps", maxSteps)

            override suspend fun executeToolCall(toolName: String, args: JSONObject): JSONObject =
                JSONObject().put("ok", true).put("tool", toolName).put("echoThought", args.optString("thought"))
        }

        val srv = LocalMcpServer(port = 0, expectedToken = token, delegate = delegate)
        assertTrue(srv.start())
        server = srv
        return srv.actualPort() to token
    }

    private fun httpPost(port: Int, token: String?, body: String): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Content-Type", "application/json")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        return code to text
    }

    @Test
    fun `mcp server rejects unauthenticated requests with 401 and serves initialize tools and resources`() {
        val (port, token) = startTestServer()

        val (unauthCode, _) = httpPost(port, null, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        assertEquals(401, unauthCode)

        val (initCode, initBody) = httpPost(port, token, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        assertEquals(200, initCode)
        val initJson = JSONObject(initBody).getJSONObject("result")
        assertEquals("auraspace-android", initJson.getJSONObject("serverInfo").getString("name"))

        val (listCode, listBody) = httpPost(port, token, """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
        assertEquals(200, listCode)
        val tools = JSONObject(listBody).getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
        assertTrue("auraspace_start_task" in names)
        assertTrue("click_element" in names)
        assertTrue("switch_app" in names)

        val (resCode, resBody) = httpPost(
            port,
            token,
            """{"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"auraspace://session"}}"""
        )
        assertEquals(200, resCode)
        assertFalse(resBody.contains("leaked_token_should_be_masked_12345"))

        val (callCode, callBody) = httpPost(
            port,
            token,
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"auraspace_start_task","arguments":{"target":"Portal","goal":"Check orders"}}}"""
        )
        assertEquals(200, callCode)
        val callText = JSONObject(callBody).getJSONObject("result")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(callText.contains("Check orders"))
    }
}
