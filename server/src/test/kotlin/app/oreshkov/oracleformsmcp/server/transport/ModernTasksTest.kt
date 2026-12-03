package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.ktmcpx.testing.withModernStdioClient
import app.oreshkov.oracleformsmcp.core.ModuleConverter
import app.oreshkov.oracleformsmcp.model.ModuleKey
import app.oreshkov.oracleformsmcp.model.ModuleType
import app.oreshkov.oracleformsmcp.model.ScannedModule
import app.oreshkov.oracleformsmcp.server.CopyingConverter
import app.oreshkov.oracleformsmcp.server.FakeScanner
import app.oreshkov.oracleformsmcp.server.InMemoryCache
import app.oreshkov.oracleformsmcp.server.MIN_TASK_TTL
import app.oreshkov.oracleformsmcp.server.fakeService
import app.oreshkov.oracleformsmcp.server.modernBridge
import app.oreshkov.oracleformsmcp.server.serverWithAllTools
import app.oreshkov.oracleformsmcp.server.taskTtlFor
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The 2026-07-28 Tasks extension as a client sees it: `fetch_module` is the one tool that takes part,
 * a conversion that outlives the creation window becomes a task, and a cached module never does.
 *
 * The conversion is held by a [GatedConverter], so "slower than the creation window" is a fact of the
 * test rather than a race against the machine it runs on.
 */
class ModernTasksTest {

    private val temp: Path = Files.createTempDirectory("modern-tasks-test")
    private val ordersKey = ModuleKey.of("orders", ModuleType.FORM)
    private val converter = GatedConverter()
    private val cache = InMemoryCache(temp.resolve("cache"))

    @AfterTest
    fun cleanup() {
        temp.toFile().deleteRecursively()
    }

    private fun <T> modern(block: suspend (tasks: ModernTestClient, plain: ModernTestClient) -> T): T {
        val source = temp.resolve("orders_fmb.xml").apply { writeText("<Module/>") }
        val service = fakeService(
            scanner = FakeScanner(listOf(ScannedModule(key = ordersKey, preConvertedPath = source.toString()))),
            converter = converter,
            cache = cache,
        )
        val server = serverWithAllTools(service)
        return runBlocking {
            withTimeout(20.seconds) {
                withModernStdioClient(server, modernBridge(server)) { plain ->
                    block(ModernTestClient(plain.transport, clientCapabilities = TASKS_DECLARED), plain)
                }
            }
        }
    }

    private suspend fun ModernTestClient.fetchOrders(): JsonObject =
        callTool("fetch_module", buildJsonObject { put("module", ordersKey.toString()) })

    @Test
    fun `discover advertises the tasks extension`() {
        modern { client, _ ->
            val extensions = client.discover()["capabilities"]?.jsonObject?.get("extensions")?.jsonObject
            assertNotNull(extensions?.get(ModernTestClient.TASKS_EXTENSION_ID), "extensions: $extensions")
        }
    }

    @Test
    fun `only fetch_module supports tasks, and the modern tool list carries no execution`() {
        val server = serverWithAllTools()
        val supporting = server.tools.values.filter { it.tool.execution != null }
            .associate { it.tool.name to it.tool.execution?.taskSupport }
        assertEquals(mapOf("fetch_module" to TaskSupport.Optional), supporting)

        modern { client, _ ->
            val tools = client.listTools()["tools"] as JsonArray
            assertTrue(tools.none { "execution" in it.jsonObject }, "2026-07-28 has no Tool.execution: $tools")
        }
    }

    @Test
    fun `a conversion slower than the creation window becomes a task that reports its step and completes`() {
        modern { client, _ ->
            val created = client.fetchOrders()
            assertEquals("task", created["resultType"]?.jsonPrimitive?.content, created.toString())
            assertEquals(MIN_TASK_TTL.inWholeMilliseconds, created["ttlMs"]?.jsonPrimitive?.content?.toLong())
            val taskId = created["taskId"]!!.jsonPrimitive.content

            // The bridge gave the handler a progress token, so the step it is on is the task's status.
            val working = client.awaitTask(taskId) { it.stringField("statusMessage") == "Converting $ordersKey" }
            assertEquals("working", working.stringField("status"), working.toString())

            converter.gate.complete(Unit)
            val ended = client.awaitTask(taskId)
            assertEquals("completed", ended.stringField("status"), ended.toString())
            val result = ended["result"]!!.jsonObject
            assertNull(result["isError"]?.jsonPrimitive?.content?.takeIf { it == "true" }, result.toString())
            assertEquals(ordersKey.name, result.fetchedModuleName(), result.toString())
            assertNotNull(cache.get(ordersKey), "the task's fetch did not reach the cache")
        }
    }

    @Test
    fun `a cached module answers within the request, even for a client that declared tasks`() {
        modern { client, _ ->
            converter.gate.complete(Unit)
            // An open gate still leaves a copy and a parse, which a slow machine may stretch past the window.
            client.fetchOrders().stringField("taskId")?.let { client.awaitTask(it) }
            val again = client.fetchOrders()
            assertNotEquals("task", again["resultType"]?.jsonPrimitive?.content, again.toString())
            assertEquals(1, converter.conversions, "a cached module was converted again")
        }
    }

    @Test
    fun `tasks cancel stops the conversion and caches nothing`() {
        modern { client, _ ->
            val taskId = client.fetchOrders()["taskId"]!!.jsonPrimitive.content
            client.awaitTask(taskId) { it.stringField("statusMessage") == "Converting $ordersKey" }

            client.cancelTask(taskId)
            converter.cancelled.await()
            assertEquals("cancelled", client.awaitTask(taskId).stringField("status"))
            assertNull(cache.get(ordersKey), "a cancelled conversion left an index behind")
        }
    }

    @Test
    fun `cancelling a forced re-fetch drops the entry it may have half overwritten`() {
        modern { client, _ ->
            converter.gate.complete(Unit)
            client.fetchOrders().stringField("taskId")?.let { client.awaitTask(it) }
            assertNotNull(cache.get(ordersKey), "the first fetch did not reach the cache")

            converter.gate = CompletableDeferred()
            val forced = client.callTool(
                "fetch_module",
                buildJsonObject {
                    put("module", ordersKey.toString())
                    put("force", true)
                },
            )
            val taskId = forced["taskId"]!!.jsonPrimitive.content
            client.awaitTask(taskId) { it.stringField("statusMessage") == "Converting $ordersKey" }

            client.cancelTask(taskId)
            converter.cancelled.await()
            // The entry is dropped on the handler's way out, which tasks/get need not wait for.
            withTimeout(5.seconds) {
                while (cache.get(ordersKey) != null) delay(10.milliseconds)
            }
        }
    }

    @Test
    fun `the task TTL outlasts a long conversion timeout`() {
        assertEquals(MIN_TASK_TTL, taskTtlFor(120.seconds))
        assertEquals(4.hours, taskTtlFor(3600.seconds))
    }

    @Test
    fun `a client that did not declare tasks waits for the plain result`() {
        modern { _, plain ->
            val result = coroutineScope {
                val call = async { plain.fetchOrders() }
                delay(500) // twice the creation window: a declaring client would have its task by now
                converter.gate.complete(Unit)
                call.await()
            }
            assertNotEquals("task", result["resultType"]?.jsonPrimitive?.content, result.toString())
            assertEquals(ordersKey.name, result.fetchedModuleName(), result.toString())
        }
    }

    private fun JsonObject.stringField(name: String): String? = this[name]?.jsonPrimitive?.content

    /** The module a `fetch_module` result's summary names (`structuredContent.module.name`). */
    private fun JsonObject.fetchedModuleName(): String? =
        this["structuredContent"]?.jsonObject?.get("module")?.jsonObject?.stringField("name")

    /** Copies, like [CopyingConverter], once [gate] opens; records a cancellation while it waits. */
    private class GatedConverter : ModuleConverter {
        private val copying = CopyingConverter()
        @Volatile var gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val conversions: Int get() = copying.targetDirs.size

        override val description: String = "gated copy converter"

        override suspend fun convert(key: ModuleKey, sourcePath: String, targetDir: String): String {
            try {
                gate.await()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
            return copying.convert(key, sourcePath, targetDir)
        }
    }

    private companion object {
        /** Client capabilities that declare the Tasks extension, as Claude Code does on an interactive `tools/call`. */
        val TASKS_DECLARED: JsonObject = buildJsonObject {
            putJsonObject("extensions") { putJsonObject(ModernTestClient.TASKS_EXTENSION_ID) {} }
        }
    }
}
