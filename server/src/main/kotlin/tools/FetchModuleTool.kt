package app.oreshkov.oracleformsmcp.server.tools

import app.oreshkov.oracleformsmcp.dto.FetchModuleSummary
import app.oreshkov.oracleformsmcp.model.ModuleKey
import app.oreshkov.oracleformsmcp.server.FetchProgress
import app.oreshkov.oracleformsmcp.server.FormsService
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ProgressToken
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations

fun Server.registerFetchModuleTool(
    service: FormsService,
    onFetched: suspend (ModuleKey) -> Unit = {},
) {
    addCheckedTool(
        name = "fetch_module",
        description = "Convert an Oracle Forms module to its text form and index it, warming the " +
            "local cache. With ORACLE_HOME set the binary is converted via frmf2xml/frmcmp; " +
            "otherwise a pre-converted file next to the module is copied. Idempotent — a cached " +
            "module whose source is unchanged, indexed by this build, returns immediately; one " +
            "indexed by an older build is re-parsed from the converted file it already has, " +
            "without re-converting. Call this once per module " +
            "(and again when list_modules reports STALE) before using the other tools. An " +
            "unchanged module is never converted again on its own, so after the conversion setup " +
            "was fixed (FORMS_PATH, ORACLE_HOME, a converter command) — or when a module lacks " +
            "objects it should inherit — pass force=true to convert it afresh; annotations are " +
            "kept. Returns " +
            "a summary (block/item/trigger/program-unit counts, attached libraries); its 'hint' " +
            "names the attached libraries not fetched yet — code the module calls but does not " +
            "define is usually there — and, separately, any the forms directory does not hold, " +
            "which nothing here can read: treat a routine you cannot find in one of those as " +
            "undetermined rather than absent.",
        inputSchema = moduleSchema(
            mapOf(
                "force" to boolProp(
                    "Convert and index the module again even when its cache entry is current. " +
                        "Default false.",
                ),
            ),
        ),
        title = "Fetch and index a module",
        outputSchema = outputSchemaOf<FetchModuleSummary>(),
        // Writes the local cache (additive, repeat-safe); runs only local conversions.
        toolAnnotations = ToolAnnotations(
            readOnlyHint = false,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false,
        ),
        // A conversion can hold the call for --conversion-timeout (120 s by default). A cached module
        // answers well inside the creation window, so only a real conversion becomes a task.
        taskSupport = TaskSupport.Optional,
    ) { request ->
        guarded {
            val args = request.args()
            val key = service.resolveModule(args.moduleArg())
            // Clients opt into notifications/progress by sending a progressToken in _meta. On a task the
            // bridge supplies one when the client did not, and each frame becomes its statusMessage.
            val progressToken = request.params.meta?.progressToken
            val summary = service.fetchModule(key, force = args.booleanArg("force") ?: false) { progress ->
                progressToken?.let { sendFetchProgress(it, progress) }
            }
            onFetched(key)
            toolResult(summary)
        }
    }
}

/** Best-effort: a dropped progress frame must never fail the fetch itself. */
private suspend fun ClientConnection.sendFetchProgress(token: ProgressToken, progress: FetchProgress) {
    runCatching {
        notification(
            ProgressNotification(
                ProgressNotificationParams(
                    progressToken = token,
                    progress = progress.step.toDouble(),
                    total = progress.totalSteps.toDouble(),
                    message = progress.message,
                )
            )
        )
    }
}
