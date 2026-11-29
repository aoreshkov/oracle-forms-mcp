package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.ModernProtocol
import app.oreshkov.ktmcpx.testing.ModernTestClient
import app.oreshkov.oracleformsmcp.server.McpServerFactory
import app.oreshkov.oracleformsmcp.server.McpServerHandle
import app.oreshkov.oracleformsmcp.server.ServerConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The production server — [McpServerFactory], its bridge and its log forwarder — over a temporary
 * forms directory in copy-mode holding the `ORDERS` form, with its own cache and annotation store.
 */
internal class FormsFixtureServer(formsDirConfigured: Boolean = true) : AutoCloseable {
    private val root: Path = Files.createTempDirectory("dual-era")
    val handle: McpServerHandle

    init {
        val formsDir = if (formsDirConfigured) {
            root.resolve("forms").also { dir ->
                Files.createDirectories(dir)
                val fixture = javaClass.getResourceAsStream("/fixtures/orders_fmb.xml") ?: error("missing fixture orders_fmb.xml")
                fixture.use { Files.copy(it, dir.resolve("orders_fmb.xml")) }
            }
        } else {
            null
        }
        handle = McpServerFactory.create(
            ServerConfig(
                formsDir = formsDir,
                cacheDir = root.resolve("cache"),
                annotationsDir = root.resolve("notes"),
                oracleHome = null,
            ),
        )
    }

    override fun close() {
        handle.close()
        root.toFile().deleteRecursively()
    }
}

/** Runs [block] with the port of [engine], started, and stops it afterwards. */
internal fun <T> running(engine: EmbeddedServer<*, *>, block: (port: Int) -> T): T {
    engine.start(wait = false)
    try {
        return block(runBlocking { engine.engine.resolvedConnectors().first().port })
    } finally {
        engine.stop(0, 0)
    }
}

/** A 2026-07-28 client for `/mcp` on [port]; the SDK's Host check needs a Host header it admits. */
internal fun modernHttpClient(http: HttpClient, port: Int, extraHeaders: Map<String, String> = emptyMap()) =
    ModernTestClient(http, "http://127.0.0.1:$port/mcp", extraHeaders = mapOf("Host" to "127.0.0.1:$port") + extraHeaders)

internal fun cioClient(): HttpClient = HttpClient(CIO) {
    // A fetch streams over SSE; the default request timeout is infinite, which is what a test wants
    // only when the server under test is the thing that ends the stream.
    expectSuccess = false
}

/** The `_meta` a 2026-07-28 client puts on every request, for requests built by hand. */
internal fun modernMeta(): JsonObject = buildJsonObject {
    put(ModernMetaKeys.PROTOCOL_VERSION, ModernProtocol.VERSION)
    put(ModernMetaKeys.CLIENT_CAPABILITIES, JsonObject(emptyMap()))
    put(ModernMetaKeys.CLIENT_INFO, ModernTestClient.DEFAULT_CLIENT_INFO)
}

/** `tools/call` params for [name] with [arguments]. */
internal fun toolCall(name: String, arguments: JsonObject = JsonObject(emptyMap())): JsonObject = buildJsonObject {
    put("name", name)
    put("arguments", arguments)
}

internal val FETCH_ORDERS: JsonObject = toolCall("fetch_module", buildJsonObject { put("module", "ORDERS.fmb") })

/** [client]'s default `_meta` plus [extra]: a progress token, a log level. */
internal fun ModernTestClient.metaWith(vararg extra: Pair<String, JsonPrimitive>): JsonObject =
    JsonObject(defaultMeta() + extra)

internal fun progressMeta(client: ModernTestClient, token: String) = client.metaWith("progressToken" to JsonPrimitive(token))

internal fun debugLogMeta(client: ModernTestClient) = client.metaWith(ModernMetaKeys.LOG_LEVEL to JsonPrimitive("debug"))

/** The `method` of every notification in [messages]. */
internal fun notificationMethods(messages: List<JsonObject>): List<String> =
    messages.filter { "method" in it && "id" !in it }.map { it["method"]!!.jsonPrimitive.content }

/** Tool name → its `_meta` (or an empty object), from a `tools/list` result. */
internal fun toolMetas(result: JsonObject): Map<String, JsonObject> =
    (result["tools"] as JsonArray).associate { tool ->
        val obj = tool.jsonObject
        obj["name"]!!.jsonPrimitive.content to ((obj["_meta"] as? JsonObject) ?: JsonObject(emptyMap()))
    }
