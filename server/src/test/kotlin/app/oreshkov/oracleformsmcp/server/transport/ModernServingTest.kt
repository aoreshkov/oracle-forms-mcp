package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.ktmcpx.testing.withModernStdioClient
import app.oreshkov.oracleformsmcp.server.FIXED_LIST_TTL
import app.oreshkov.oracleformsmcp.server.FORMS_DIR_NOT_CONFIGURED
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What a 2026-07-28 client sees of this server: its caching hints, and the unconfigured state. */
class ModernServingTest {

    private fun <T> modern(formsDirConfigured: Boolean = true, block: suspend (ModernTestClient) -> T): T =
        FormsFixtureServer(formsDirConfigured).use { fixture ->
            runBlocking { withModernStdioClient(fixture.handle.server, fixture.handle.bridge, block = block) }
        }

    private fun JsonObject.hint(): Pair<Long, String> =
        this["ttlMs"]!!.jsonPrimitive.content.toLong() to this["cacheScope"]!!.jsonPrimitive.content

    @Test
    fun `fixed lists are cacheable for an hour, changing ones not at all, all private`() {
        modern { client ->
            val hour = FIXED_LIST_TTL.inWholeMilliseconds to "private"
            assertEquals(hour, client.discover().hint(), "server/discover")
            assertEquals(hour, client.request("tools/list").hint(), "tools/list")
            assertEquals(hour, client.request("prompts/list").hint(), "prompts/list")
            assertEquals(hour, client.request("resources/templates/list").hint(), "resources/templates/list")
            assertEquals(0L to "private", client.request("resources/list").hint(), "resources/list")

            client.callTool("fetch_module", buildJsonObject { put("module", "ORDERS.fmb") })
            val read = client.request("resources/read", buildJsonObject { put("uri", "oracleforms://ORDERS.fmb/index") })
            assertEquals(0L to "private", read.hint(), "resources/read")
        }
    }

    /** A TTL of zero is only worth it if the very next list shows the change. */
    @Test
    fun `resources list shows a fetched module at once`() {
        modern { client ->
            suspend fun uris() = (client.request("resources/list")["resources"] as JsonArray)
                .map { it.jsonObject["uri"]!!.jsonPrimitive.content }
            val before = uris()
            client.callTool("fetch_module", buildJsonObject { put("module", "ORDERS.fmb") })
            val after = uris()
            assertTrue("oracleforms://ORDERS.fmb/index" !in before, "listed before the fetch: $before")
            assertTrue("oracleforms://ORDERS.fmb/index" in after, "not listed right after the fetch: $after")
        }
    }

    @Test
    fun `without a forms directory, discover leads with it and every tool refuses`() {
        modern(formsDirConfigured = false) { client ->
            val instructions = client.discover()["instructions"]!!.jsonPrimitive.content
            assertTrue(instructions.startsWith(FORMS_DIR_NOT_CONFIGURED), instructions)

            val result = client.callTool("list_modules")
            assertEquals("true", result["isError"]?.jsonPrimitive?.content, result.toString())
            val text = (result["content"] as JsonArray).joinToString { it.jsonObject["text"]!!.jsonPrimitive.content }
            assertEquals(FORMS_DIR_NOT_CONFIGURED, text)
        }
    }
}
