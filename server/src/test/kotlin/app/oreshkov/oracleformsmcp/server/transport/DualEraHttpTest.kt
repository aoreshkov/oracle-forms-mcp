package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.ModernHeaderNames
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.testing.CapturedTraffic
import app.oreshkov.ktmcpx.testing.ModernContract
import app.oreshkov.ktmcpx.testing.ToolProbe
import java.io.UncheckedIOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration as JavaDuration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Both protocol revisions on the one `/mcp` endpoint of the production server: 2026-07-28 through
 * kt-mcpx's bridge, 2025-11-25 through the SDK, side by side.
 */
class DualEraHttpTest {

    private val legacyHttp = HttpClient.newHttpClient()

    private fun <T> serving(fixture: FormsFixtureServer, allowedHosts: List<String> = emptyList(), block: suspend (port: Int) -> T): T =
        running(httpEngine(fixture.handle.server, port = 0, allowedHosts = allowedHosts, bridge = fixture.handle.bridge)) { port ->
            runBlocking { block(port) }
        }

    @Test
    fun `the 2026-07-28 contract holds on mcp`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port ->
                cioClient().use { http ->
                    ModernContract.verify(modernHttpClient(http, port), ToolProbe("list_modules")).assertPassed()
                }
            }
        }
    }

    /** `allowLists` hands the SDK full lists instead of `null` once an extra host is given. */
    @Test
    fun `the contract holds with an extra allowed host too`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture, allowedHosts = listOf("forms.example")) { port ->
                cioClient().use { http ->
                    ModernContract.verify(modernHttpClient(http, port), ToolProbe("list_modules")).assertPassed()
                }
            }
        }
    }

    @Test
    fun `both revisions list the same tools with the same _meta`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port ->
                val modern = cioClient().use { http -> toolMetas(modernHttpClient(http, port).listTools()) }
                val session = legacyInitialize(port)
                val legacy = toolMetas(legacyRequest(port, session, "tools/list").getValue("result").jsonObject)

                assertEquals(legacy.keys, modern.keys)
                assertEquals(legacy, modern)
                // The capped tools declare their own limit to the client; the bridge must not drop it.
                assertNotNull(modern.getValue("read_source")["anthropic/maxResultSizeChars"], "read_source lost its size limit: $modern")
            }
        }
    }

    @Test
    fun `a modern fetch_module streams its progress before the result`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port ->
                cioClient().use { http ->
                    val client = modernHttpClient(http, port)
                    val response = client.send("tools/call", FETCH_ORDERS, meta = progressMeta(client, "fetch-1"))

                    assertEquals(200, response.status, response.text)
                    assertTrue(response.isEventStream, "progress should switch the answer to SSE: ${response.contentType}")
                    val progress = response.notifications.filter { it["method"]?.jsonPrimitive?.content == "notifications/progress" }
                    assertTrue(progress.isNotEmpty(), "no progress before the result: ${response.text}")
                    progress.forEach { assertEquals("fetch-1", it["params"]!!.jsonObject["progressToken"]!!.jsonPrimitive.content) }
                    val result = response.resultOrThrow()
                    assertTrue(result["isError"]?.jsonPrimitive?.content != "true", "the fetch failed: $result")
                }
            }
        }
    }

    /**
     * The one runtime list change this server makes: a fetch registers the module's index resource.
     * A modern client hears it only on `subscriptions/listen`, and the forwarder's log lines, which
     * the same fetch writes, never reach that stream.
     */
    @Test
    fun `a listen stream hears resources list_changed after a fetch and no log line`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port -> coroutineScope {
                val events = Channel<JsonObject>(Channel.UNLIMITED)
                // Interruptible: the stream never ends on its own, so cancelling must unblock the read.
                val listening = launch { runInterruptible(Dispatchers.IO) { listen(port, events) } }
                try {
                    withTimeout(10.seconds) {
                        assertEquals("notifications/subscriptions/acknowledged", events.receive().method())
                    }
                    cioClient().use { http ->
                        val client = modernHttpClient(http, port)
                        client.send("tools/call", FETCH_ORDERS, meta = debugLogMeta(client)).resultOrThrow()
                    }
                    val seen = mutableListOf<JsonObject>()
                    withTimeout(10.seconds) {
                        while (seen.none { it.method() == "notifications/resources/list_changed" }) seen += events.receive()
                    }
                    assertTrue(seen.none { it.method() == "notifications/message" }, "a log line reached the listen stream: $seen")
                } finally {
                    listening.cancel()
                }
            } }
        }
    }

    /**
     * Claude Code's own modern requests, as captured: its `_meta` (a progress token,
     * `claudecode/toolUseId`) and headers. The capture called a fixture tool this server lacks, so its
     * `tools/call` is pointed at `list_modules`, with `Mcp-Name` to match.
     *
     * 2.1.333 ran against a server with the Tasks extension, as this one is: it declares the extension
     * on every request but `tools/call`. Its `subscriptions/listen` stream never ends on its own, and
     * is covered by its own test above, so it is skipped here.
     */
    @Test
    fun `Claude Code's captured modern requests are answered`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port ->
                cioClient().use { http ->
                    val client = modernHttpClient(http, port)
                    val captured = CapturedTraffic.CLAUDE_CODE_2_1_331_MODERN + CapturedTraffic.CLAUDE_CODE_2_1_333_MODERN
                    captured.forEach { exchange ->
                        val body = exchange.request.body.jsonObject
                        val method = body.getValue("method").jsonPrimitive.content
                        if (method == "subscriptions/listen") return@forEach
                        val retargeted = if (method == "tools/call") retargetToListModules(body) else body
                        val headers = exchange.request.headers
                            .filterKeys { it !in setOf("host", "content-length", "connection") }
                            .let { if (method == "tools/call") it + ("mcp-name" to "list_modules") else it }
                        val response = client.transport.send(retargeted.toString(), headers)

                        assertEquals(200, response.status, "$exchange: ${response.text}")
                        assertNotNull(response.result, "$exchange: ${response.text}")
                    }
                }
            }
        }
    }

    @Test
    fun `legacy initialize, GET and DELETE still reach the SDK`() {
        FormsFixtureServer().use { fixture ->
            serving(fixture) { port ->
                val session = legacyInitialize(port)
                val get = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
                    .timeout(JavaDuration.ofSeconds(30))
                    .header("Accept", "text/event-stream")
                    .header("Mcp-Session-Id", session)
                    .header("MCP-Protocol-Version", LEGACY_VERSION)
                    .GET()
                    .build()
                // An SSE stream never ends on its own: take the status off the headers and hang up.
                legacyHttp.send(get, HttpResponse.BodyHandlers.ofInputStream()).let { response ->
                    response.body().close()
                    assertEquals(200, response.statusCode())
                }
                val delete = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
                    .timeout(JavaDuration.ofSeconds(30))
                    .header("Mcp-Session-Id", session)
                    .header("MCP-Protocol-Version", LEGACY_VERSION)
                    .DELETE()
                    .build()
                assertEquals(200, legacyHttp.send(delete, HttpResponse.BodyHandlers.discarding()).statusCode())
            }
        }
    }

    /** Opens `subscriptions/listen` for resource list changes and sends each event to [events]. */
    private fun listen(port: Int, events: Channel<JsonObject>) {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "listen-1")
            put("method", "subscriptions/listen")
            put(
                "params",
                buildJsonObject {
                    put("notifications", buildJsonObject { put("resourcesListChanged", true) })
                    put("_meta", modernMeta())
                },
            )
        }
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header(ModernHeaderNames.PROTOCOL_VERSION, ModernProtocol.VERSION)
            .header(ModernHeaderNames.METHOD, "subscriptions/listen")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()
        val response = legacyHttp.send(request, HttpResponse.BodyHandlers.ofLines())
        check(response.statusCode() == 200) { "listen answered ${response.statusCode()}" }
        try {
            response.body().use { lines ->
                lines.filter { it.startsWith("data:") }.forEach { line ->
                    events.trySend(Json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject)
                }
            }
        } catch (e: UncheckedIOException) {
            // The JDK wraps the interrupt that cancelling the reader sends; that is a normal stop.
            if (generateSequence<Throwable>(e) { it.cause }.any { it is InterruptedException }) throw InterruptedException() else throw e
        }
    }

    private fun legacyPost(port: Int, body: String, session: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
            .timeout(JavaDuration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .apply {
                if (session != null) {
                    header("Mcp-Session-Id", session)
                    header("MCP-Protocol-Version", LEGACY_VERSION)
                }
            }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return legacyHttp.send(request, HttpResponse.BodyHandlers.ofString())
    }

    /** A completed 2025-11-25 handshake; returns the session id. */
    private fun legacyInitialize(port: Int): String {
        val response = legacyPost(port, LEGACY_INITIALIZE)
        assertEquals(200, response.statusCode(), response.body())
        val session = assertNotNull(response.headers().firstValue("Mcp-Session-Id").orElse(null))
        assertEquals(202, legacyPost(port, """{"jsonrpc":"2.0","method":"notifications/initialized"}""", session).statusCode())
        return session
    }

    private fun legacyRequest(port: Int, session: String, method: String): JsonObject {
        val response = legacyPost(port, """{"jsonrpc":"2.0","id":2,"method":"$method"}""", session)
        assertEquals(200, response.statusCode(), response.body())
        return Json.parseToJsonElement(response.body()).jsonObject
    }

    private fun retargetToListModules(body: JsonObject): JsonObject {
        val params = body.getValue("params").jsonObject
        return JsonObject(body + ("params" to JsonObject(params + mapOf("name" to Json.parseToJsonElement("\"list_modules\""), "arguments" to JsonObject(emptyMap())))))
    }

    private fun JsonObject.method(): String? = this["method"]?.jsonPrimitive?.content

    private companion object {
        const val LEGACY_VERSION = "2025-11-25"
        const val LEGACY_INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$LEGACY_VERSION",""" +
            """"capabilities":{},"clientInfo":{"name":"dual-era-test","version":"0"}}}"""
    }
}
