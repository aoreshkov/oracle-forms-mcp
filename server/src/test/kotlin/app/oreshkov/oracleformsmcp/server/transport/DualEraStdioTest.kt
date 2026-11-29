package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.testing.ModernContract
import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.ktmcpx.testing.ToolProbe
import app.oreshkov.ktmcpx.testing.withModernStdioClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Both protocol revisions on one stdin/stdout pair of the production server, as `runStdioServer`
 * serves them (`serveDualEraStdio` over in-memory pipes).
 */
class DualEraStdioTest {

    private fun <T> stdio(block: suspend (ModernTestClient) -> T): T = FormsFixtureServer().use { fixture ->
        runBlocking { withModernStdioClient(fixture.handle.server, fixture.handle.bridge, block = block) }
    }

    @Test
    fun `the 2026-07-28 contract holds on stdio`() {
        stdio { client -> ModernContract.verify(client, ToolProbe("list_modules")).assertPassed() }
    }

    /**
     * Every line a modern-only client gets is a response. The legacy SDK session exists from the
     * first line, so without kt-mcpx's gate the forwarder's log lines and the `list_changed` a fetch
     * causes would reach stdout — notifications nobody on the stream asked for.
     */
    @Test
    fun `a modern-only stream gets nothing but responses, even after a fetch`() {
        stdio { client ->
            val fetched = client.send("tools/call", FETCH_ORDERS)
            fetched.resultOrThrow()
            // A notification written late arrives with the next answer, so ask once more.
            val after = client.send("tools/list")
            after.resultOrThrow()

            val stray = notificationMethods(fetched.messages + after.messages)
            assertTrue(stray.isEmpty(), "unrequested notifications on a modern-only stream: $stray")
        }
    }

    @Test
    fun `a legacy session and modern requests share one stream`() {
        stdio { client ->
            val init = client.send("initialize", id = null, rawBody = LEGACY_INITIALIZE)
            assertEquals(LEGACY_VERSION, init.resultOrThrow()["protocolVersion"]?.jsonPrimitive?.content)
            client.send("notifications/initialized", rawBody = """{"jsonrpc":"2.0","method":"notifications/initialized"}""")

            val legacyTools = client.send("tools/list", rawBody = """{"jsonrpc":"2.0","id":"legacy-2","method":"tools/list"}""")
            val modernTools = client.listTools()

            assertEquals(toolMetas(legacyTools.resultOrThrow()), toolMetas(modernTools))
            assertNotNull(modernTools["resultType"], "the modern answer lost its envelope: $modernTools")
        }
    }

    /** The SDK's own stdio transport dropped such a line silently; the client now learns why. */
    @Test
    fun `a line that is not JSON gets a parse error`() {
        stdio { client ->
            val response = client.send("x", rawBody = "this is not json")
            assertEquals(ModernErrorCodes.PARSE_ERROR, response.errorCode, response.text)
            // ...and the stream goes on.
            client.discover()
        }
    }

    @Test
    fun `fetch_module progress reaches a modern stdio client`() {
        stdio { client ->
            val response = client.send("tools/call", FETCH_ORDERS, meta = progressMeta(client, "stdio-1"))
            response.resultOrThrow()
            val progress = response.notifications.filter { it["method"]?.jsonPrimitive?.content == "notifications/progress" }
            assertTrue(progress.isNotEmpty(), "no progress on stdio: ${response.text}")
            progress.forEach { assertEquals("stdio-1", it["params"]!!.jsonObject["progressToken"]!!.jsonPrimitive.content) }
        }
    }

    private companion object {
        const val LEGACY_VERSION = "2025-11-25"
        const val LEGACY_INITIALIZE = """{"jsonrpc":"2.0","id":"legacy-1","method":"initialize","params":{"protocolVersion":"$LEGACY_VERSION",""" +
            """"capabilities":{},"clientInfo":{"name":"dual-era-test","version":"0"}}}"""
    }
}
