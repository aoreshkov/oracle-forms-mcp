package app.oreshkov.oracleformsmcp.server.transport

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.stdio.serveDualEraStdio
import io.modelcontextprotocol.kotlin.sdk.server.Server

/**
 * Runs [server] over stdio and suspends until the client disconnects (EOF on stdin). stdout is
 * the protocol channel — nothing else may write to it (logging goes to stderr via `logback.xml`,
 * and `routeKermitToSlf4j()` has already silenced kotlin-logging's stdout banner, since the factory
 * calls it before the `Server` exists).
 *
 * Both protocol revisions share the stream, line by line: a 2026-07-28 request goes to [bridge], and
 * everything else (`initialize`, 2025-11-25 requests) to one SDK session, as `StdioServerTransport`
 * would have served it. Unlike that transport, a line that is not JSON-RPC is answered with -32700 or
 * -32600 rather than dropped, and a line over 4 MiB is refused unread.
 *
 * At EOF it closes [bridge] itself, which cancels a `fetch_module` still running as a task, since its
 * client is gone. Cancelled while converting, the fetch drops the module's cache entry. Cancelled
 * while parsing, it finishes the parse and caches the index first, so the entry stays consistent. A
 * closed bridge is closed for good, so [bridge] serves one stdio run.
 */
suspend fun runStdioServer(server: Server, bridge: ModernBridge) {
    serveDualEraStdio(server, bridge)
}
