package app.oreshkov.oracleformsmcp.server

import app.oreshkov.oracleformsmcp.server.transport.FETCH_ORDERS
import app.oreshkov.oracleformsmcp.server.transport.FormsFixtureServer
import app.oreshkov.oracleformsmcp.server.transport.cioClient
import app.oreshkov.oracleformsmcp.server.transport.debugLogMeta
import app.oreshkov.oracleformsmcp.server.transport.httpEngine
import app.oreshkov.oracleformsmcp.server.transport.modernHttpClient
import app.oreshkov.oracleformsmcp.server.transport.notificationMethods
import app.oreshkov.oracleformsmcp.server.transport.running
import app.oreshkov.oracleformsmcp.server.transport.toolCall
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeRequest
import io.modelcontextprotocol.kotlin.sdk.types.InitializeRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_HANDSHAKE_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The log forwarder reaches 2025-11-25 clients only. A 2026-07-28 request's stream may carry only
 * log messages its own handler sent, and the forwarder's lines belong to no request.
 */
class LogForwarderTest {

    private val line = LoggingMessageNotification(
        LoggingMessageNotificationParams(level = LoggingLevel.Info, data = JsonPrimitive("a log line")),
    )

    private fun loggingServer() = Server(
        serverInfo = Implementation(name = "test", version = "0"),
        options = ServerOptions(capabilities = ServerCapabilities(logging = EmptyJsonObject)),
    )

    /**
     * Records the notifications the session sends, or fails each of them with [failure]. The answer to
     * [handshake]'s `initialize` always goes through, so the failure is the forwarder's alone.
     */
    private class FakeTransport(private val failure: Throwable? = null) : AbstractTransport() {
        val sent = CopyOnWriteArrayList<JSONRPCNotification>()
        private val initialized = CompletableDeferred<Unit>()

        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message is JSONRPCResponse) {
                initialized.complete(Unit)
                return
            }
            failure?.let { throw it }
            sent += message as JSONRPCNotification
        }

        /**
         * Plays a 2025-11-25 client's `initialize`. Since SDK 0.17 a session that never had one counts
         * as no client at all, and a log line sent outside a request reaches only one that did.
         */
        suspend fun handshake() {
            val request = InitializeRequest(
                InitializeRequestParams(
                    protocolVersion = LATEST_HANDSHAKE_VERSION,
                    capabilities = ClientCapabilities(),
                    clientInfo = Implementation(name = "test-client", version = "0"),
                ),
            )
            _onMessage(request.toJSON())
            withTimeout(5.seconds) { initialized.await() }
        }

        override suspend fun close() = invokeOnCloseCallback()
    }

    private suspend fun Server.legacySession(transport: FakeTransport): ServerSession =
        createSession(transport).also { transport.handshake() }

    @Test
    fun `a legacy session gets the line`() = runBlocking {
        val server = loggingServer()
        val transport = FakeTransport()
        forwardToLegacySessions(listOf(server.legacySession(transport)), line)
        assertEquals(listOf("notifications/message"), transport.sent.map { it.method })
    }

    @Test
    fun `a session that fails does not stop the others`() = runBlocking {
        val server = loggingServer()
        val broken = server.legacySession(FakeTransport(IllegalStateException("closed meanwhile")))
        val healthy = FakeTransport()
        forwardToLegacySessions(listOf(broken, server.legacySession(healthy)), line)
        assertEquals(1, healthy.sent.size)
    }

    /** The old `runCatching` swallowed this, so cancelling the forwarder's scope could not stop a send loop. */
    @Test
    fun `cancellation is not swallowed`() {
        runBlocking {
            val server = loggingServer()
            val cancelled = server.legacySession(FakeTransport(CancellationException("scope cancelled")))
            assertFailsWith<CancellationException> { forwardToLegacySessions(listOf(cancelled), line) }
        }
    }

    /**
     * Two fetches at once, each asking for every log level: the fetches write log lines through the
     * forwarder, and neither stream may carry any of them — not its own, since they were not sent by
     * its handler, and certainly not the other's.
     */
    @Test
    fun `concurrent modern calls at debug level get no forwarded logs`() {
        FormsFixtureServer().use { fixture ->
            running(httpEngine(fixture.handle.server, port = 0, bridge = fixture.handle.bridge)) { port ->
                runBlocking {
                    cioClient().use { http ->
                        val client = modernHttpClient(http, port)
                        // Forced, so the second converts again and logs too, whichever finishes first.
                        val forced = toolCall(
                            "fetch_module",
                            buildJsonObject {
                                put("module", "ORDERS.fmb")
                                put("force", true)
                            },
                        )
                        val answers = listOf(FETCH_ORDERS, forced).map { call ->
                            async { client.send("tools/call", call, meta = debugLogMeta(client)) }
                        }.awaitAll()
                        answers.forEach { answer ->
                            answer.resultOrThrow()
                            val logs = notificationMethods(answer.messages).filter { it == "notifications/message" }
                            assertTrue(logs.isEmpty(), "forwarded log lines on a modern stream: ${answer.text}")
                        }
                    }
                }
            }
        }
    }
}
