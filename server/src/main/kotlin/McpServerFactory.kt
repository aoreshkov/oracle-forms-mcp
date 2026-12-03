package app.oreshkov.oracleformsmcp.server

import app.oreshkov.oracleformsmcp.annotation.OnDiskAnnotationStore
import app.oreshkov.oracleformsmcp.cache.OnDiskModuleCache
import app.oreshkov.oracleformsmcp.convert.ModuleConverters
import app.oreshkov.oracleformsmcp.convert.PreConvertedCopyConverter
import app.oreshkov.oracleformsmcp.core.AnnotationStore
import app.oreshkov.oracleformsmcp.core.FormsDirectoryScanner
import app.oreshkov.oracleformsmcp.core.ModuleCache
import app.oreshkov.oracleformsmcp.model.ModuleKey
import app.oreshkov.oracleformsmcp.model.ScannedModule
import app.oreshkov.oracleformsmcp.parse.FormsModuleParser
import app.oreshkov.oracleformsmcp.scan.FormsDirectoryScannerImpl
import app.oreshkov.oracleformsmcp.server.prompts.registerExplainModulePrompt
import app.oreshkov.oracleformsmcp.server.resources.ModuleIndexResources
import app.oreshkov.oracleformsmcp.server.resources.registerModuleAnnotationsTemplate
import app.oreshkov.oracleformsmcp.server.resources.registerModuleIndexTemplate
import app.oreshkov.oracleformsmcp.server.resources.registerSourceTemplates
import app.oreshkov.oracleformsmcp.server.tools.ToolErrorTally
import app.oreshkov.oracleformsmcp.server.tools.registerAnnotateElementTool
import app.oreshkov.oracleformsmcp.server.tools.registerFetchModuleTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetBlockTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetElementAnnotationsTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetModuleOverviewTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetObjectXmlTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetProgramUnitTool
import app.oreshkov.oracleformsmcp.server.tools.registerGetTriggerTool
import app.oreshkov.oracleformsmcp.server.tools.registerListBlocksTool
import app.oreshkov.oracleformsmcp.server.tools.registerListModulesTool
import app.oreshkov.oracleformsmcp.server.tools.registerListProgramUnitsTool
import app.oreshkov.oracleformsmcp.server.tools.registerListTriggersTool
import app.oreshkov.oracleformsmcp.server.tools.registerReadSourceTool
import app.oreshkov.oracleformsmcp.server.tools.registerRelateElementsTool
import app.oreshkov.oracleformsmcp.server.tools.registerRemoveAnnotationTool
import app.oreshkov.oracleformsmcp.server.tools.registerSearchAnnotationsTool
import app.oreshkov.oracleformsmcp.server.tools.registerSearchModulesTool
import app.oreshkov.oracleformsmcp.server.tools.registerSearchSourceTool
import app.oreshkov.oracleformsmcp.server.tools.refuseTools
import app.oreshkov.ktmcpx.CacheableMethod
import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.tasks.installTasks
import co.touchlab.kermit.Logger
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import java.io.Closeable
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

const val SERVER_NAME: String = "oracle-forms-mcp"

/**
 * What the server tells a client about itself, sent once at initialization.
 *
 * Three things belong here that no single tool description can carry, because each is about
 * choosing *between* the tools — or about not reaching past them:
 *
 * 1. **The traversal order.** Discovery is a filtered list, not a directory walk, and everything
 *    else reads a module that was fetched first.
 * 2. **The staleness hazard of reading the files directly.** The converted XML and the extracted
 *    PL/SQL live in a cache this server owns and fingerprints; text read straight off disk can
 *    describe a form that no longer exists, which is the drift `STALE` exists to report. The habit
 *    a model brings — grep, sed, a directory walk — has a call here for every case, and the
 *    mapping is stated so the cheaper-looking path is not also the wrong one.
 * 3. **That an empty PL/SQL body is not a fact.** It is the one result a reader cannot sanity-check
 *    from the outside, so `bodySource` is named up front rather than left to be discovered.
 *
 * Kept as a named constant so it can be asserted on (`ServerInstructionsTest`): a client sees it
 * once, and a quiet edit that dropped a hazard would be invisible in every other test.
 */
internal val SERVER_INSTRUCTIONS: String =
    "Serves the content of Oracle Forms modules (.fmb forms, .mmb menus, .pll PL/SQL libraries, " +
        ".olb object libraries) from a configured directory. " +
        "Start with list_modules, filtered and paged, then fetch_module to convert and index it; " +
        "the other tools read the cached index — blocks, items, triggers, program units, bodies, " +
        "search — with get_object_xml as the escape hatch for raw attributes. " +
        "search_source searches one module; search_modules searches every " +
        "fetched module at once — how a call between forms, a shared :GLOBAL or a subclassed " +
        "block is traced — and reports the modules it could not reach rather than leaving them " +
        "silently absent. " +
        "Read through these tools rather than through the files. A module reported as STALE is one " +
        "to call fetch_module on again: its staleReason says whether it changed on disk " +
        "(SOURCE_CHANGED) or was indexed by an older build of this server (INDEX_OUTDATED), whose " +
        "answers can be wrong in ways that read as plausible. Opening the converted XML yourself " +
        "risks exactly that drift, and the paths in a result are cache-relative, not host " +
        "paths. Where a habit reaches for a shell there is a call: an item's properties and " +
        "prompts are get_block, not grep; one object's raw attributes are get_object_xml, not sed; " +
        "the lines around a hit are read_source; and a question that spans modules is " +
        "search_modules, not a directory walk. " +
        "A property the file did not write is null, not false — and on an item with a " +
        "propertyClass, not the Forms default either: the class decides it, usually " +
        "elsewhere. get_block(verbosity=\"detailed\") resolves that into effectiveDml — what says " +
        "whether an insert or update writes an item — listing one only when its class could be " +
        "followed; unresolvedItems names the rest and what to fetch. columns=true adds the base " +
        "table's columns and those no item supplies. A line of converted XML is one whole object, " +
        "thousands of characters long: ask property questions with search_source(scope=\"xml\"), " +
        "and read XML a few dozen lines at a time, continuing at nextStartLine. " +
        "An empty PL/SQL body is never a fact on its own: bodySource tells an own body from an " +
        "inherited one (the code lives in the module 'inherited' names, and the hint names the " +
        "call that reaches it), a resolved one, and a genuinely empty one. " +
        "You can also record durable meta-information about elements with annotate_element " +
        "(notes/tags/summaries/classifications) and relate_elements (cross-references); it " +
        "persists across sessions and re-indexing, and the read tools surface it inline."

/**
 * The instructions a server with this configuration sends: [SERVER_INSTRUCTIONS], led by
 * [FORMS_DIR_NOT_CONFIGURED] when there is no forms directory, so a client that reads the
 * instructions knows before its first call that every one will be refused, and why. Only then: in
 * a configured session the line would be paid for in every context and never apply.
 */
internal fun serverInstructions(formsDirConfigured: Boolean): String =
    if (formsDirConfigured) SERVER_INSTRUCTIONS else "$FORMS_DIR_NOT_CONFIGURED\n\n$SERVER_INSTRUCTIONS"

/** A scanner for a server with no forms directory; [FormsService] refuses before it would scan. */
private val UNCONFIGURED_SCANNER = object : FormsDirectoryScanner {
    override suspend fun scan(): List<ScannedModule> = throw FormsDirNotConfiguredException()
}

/** Runtime configuration shared by both transports, populated from the CLI flags in `Main`. */
data class ServerConfig(
    /**
     * The directory of modules to serve. `null` starts a server that answers every tool call with
     * [FORMS_DIR_NOT_CONFIGURED]: a plugin host starts the server for everyone who installed it,
     * and exiting looks like a crash to a user who has not set the directory yet.
     */
    val formsDir: Path?,
    val cacheDir: Path = OnDiskModuleCache.defaultCacheRoot(),
    val annotationsDir: Path = OnDiskAnnotationStore.defaultRoot(),
    val oracleHome: String? = System.getenv("ORACLE_HOME"),
    val conversionTimeout: Duration = 120.seconds,
    /**
     * Site-supplied converter run instead of `frmf2xml`, from `--convert-command` — a whole command
     * line with its arguments, split into argv by the converter and spawned without a shell.
     * Operator configuration only — never reachable from a tool argument. Takes precedence over
     * [oracleHome] when set.
     */
    val convertCommand: String? = null,
    /**
     * Converter for `.pll` libraries only, from `--compile-command` — the same kind of command line
     * as [convertCommand], run for libraries instead of whichever converter would take them
     * otherwise. Operator configuration only. Leaves every other module type where it was.
     */
    val compileCommand: String? = null,
    /**
     * One flat directory holding every module's converted XML (and `.pld`) text form, from
     * `--converted-dir`. It is the directory the converter *writes into* — it runs with this as its
     * working directory — not somewhere files are moved afterwards. Operator configuration only.
     * `null` keeps each text form inside its module's own cache entry under [cacheDir].
     */
    val convertedDir: Path? = null,
)

/**
 * A configured MCP [server] plus the core collaborators it was built from. [bridge] serves the
 * 2026-07-28 revision for both transports, so they share one configuration. The [service] and
 * [cache] are exposed for embedders and tests; [close] closes the bridge and stops the log forwarder.
 */
class McpServerHandle(
    val server: Server,
    val bridge: ModernBridge,
    val service: FormsService,
    val cache: ModuleCache,
    val annotationStore: AnnotationStore,
    private val logForwarderScope: CoroutineScope,
) : Closeable {
    override fun close() {
        // What the session's failed calls were, in one line: the metric that says which tool's
        // description or error text needs work (see ToolErrorTally).
        ToolErrorTally.summary()?.let { summary -> Logger.withTag("ToolErrors").i { summary } }
        // Both transports close the bridge themselves (HTTP at shutdown, stdio at EOF), and closing
        // again does nothing. This covers whoever else ends the handle (an embedder, a test, an HTTP
        // port that failed to bind): a task still running would hold its module's fetch lock and
        // keep converting for a server that is gone. Closing cancels running tasks without waiting.
        runBlocking { bridge.close() }
        logForwarderScope.cancel()
        routeKermitToSlf4j() // drop the forwarder writer for the closed server
    }
}

/**
 * Composition root: constructs the `core` implementations (scanner, converter, parser, cache),
 * builds the MCP [Server], and registers every tool/resource/prompt. Both transports build the
 * server through here so the feature set is identical everywhere.
 */
object McpServerFactory {

    fun create(config: ServerConfig): McpServerHandle {
        routeKermitToSlf4j()
        val cache = OnDiskModuleCache(config.cacheDir)
        val annotationStore = OnDiskAnnotationStore(config.annotationsDir)
        val formsDir = config.formsDir
        val service = FormsService(
            // Without a directory the service refuses before it scans or converts anything, so
            // these two are never reached; they exist only to keep the service's ports non-null.
            scanner = if (formsDir == null) UNCONFIGURED_SCANNER else FormsDirectoryScannerImpl(formsDir),
            converter = if (formsDir == null) {
                PreConvertedCopyConverter()
            } else {
                ModuleConverters.forEnvironment(
                    oracleHome = config.oracleHome,
                    formsDir = formsDir,
                    timeout = config.conversionTimeout,
                    convertCommand = config.convertCommand,
                    compileCommand = config.compileCommand,
                )
            },
            parser = FormsModuleParser(),
            cache = cache,
            annotationStore = annotationStore,
            formsDir = formsDir,
            convertedDir = config.convertedDir,
        )
        if (formsDir == null) {
            Logger.withTag("McpServerFactory").w {
                "No forms directory is configured: the server starts, but every tool answers with an error " +
                    "naming $ENV_FORMS_DIR / --forms-dir until one is set and the server restarted."
            }
        }

        // Bounds how many per-module index resources `resources/list` ever carries; see
        // ModuleIndexResources for why an unbounded set is a client-side overflow.
        val indexResources = ModuleIndexResources(service)

        val server = Server(
            serverInfo = Implementation(name = SERVER_NAME, version = ServerVersion.value),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                    resources = ServerCapabilities.Resources(listChanged = true, subscribe = false),
                    prompts = ServerCapabilities.Prompts(listChanged = false),
                    // Presence (any non-null value) advertises notifications/message support;
                    // the SDK then handles logging/setLevel per session.
                    logging = EmptyJsonObject,
                ),
            ),
            instructions = serverInstructions(formsDirConfigured = formsDir != null),
        ) {
            registerAllTools(service) { key ->
                // Newly indexed modules appear in resources/list without a restart, oldest
                // registration evicted once the bound is reached.
                indexResources.register(this, key)
            }
            registerExplainModulePrompt(service)
            // Direct addressing of *any* cached index, however large the cache. This — not the
            // bounded static registrations above — is what makes every cached module reachable,
            // which is why no startup snapshot of the cache is registered: on a real forms
            // directory that snapshot was `resources/list`'s overflow.
            registerModuleIndexTemplate(service)
            registerModuleAnnotationsTemplate(service)
            // ...and of the files behind every SourceRef, so a line range resolves to something
            // a client can open rather than to a path only this server knows how to find.
            registerSourceTemplates(service)
        }

        val logForwarderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        attachMcpLogForwarder(server, logForwarderScope)

        return McpServerHandle(
            server = server,
            bridge = modernBridge(server, taskTtlFor(config.conversionTimeout)),
            service = service,
            cache = cache,
            annotationStore = annotationStore,
            logForwarderScope = logForwarderScope,
        )
    }
}

/** How long a modern client may reuse a list that is fixed for the life of the process. */
internal val FIXED_LIST_TTL: Duration = 1.hours

/**
 * The [ModernBridge] that serves MCP 2026-07-28 for [server], with a caching hint per method chosen by
 * what that result contains. Every hint is private: the content depends on the operator's forms
 * directory.
 *
 * - `server/discover`, `tools/list`, `prompts/list`, `resources/templates/list`: [FIXED_LIST_TTL].
 *   All are registered once at startup (instructions depend on `forms_dir`, but changing it needs a
 *   restart). An hour, not a day: the plugin and the `.mcpb` update the server in place, and the TTL
 *   bounds how long a client keeps the old tool list.
 * - `resources/list`: zero. It grows with every `fetch_module`; a client on `subscriptions/listen`
 *   hears `list_changed`, but one that doesn't has only the TTL to go by.
 * - `resources/read`: zero. Index and annotation resources change with every re-fetch and write.
 *
 * It also serves the Tasks extension (`io.modelcontextprotocol/tasks`), which `server/discover` then
 * advertises. Only a tool registered with `taskSupport` takes part — `fetch_module` — and only for a
 * client that declares the extension; see [TASK_CREATION_WINDOW] and [taskTtlFor]. Tasks live in memory
 * and nothing binds them to a caller: the transport has no authentication to name one, so the task
 * id (128 random bits) is the credential, as every tool already is to whoever reaches the port.
 *
 * The bridge's own concurrency caps (1,000 requests, 100 listen streams, 1,000 tasks) stay at their
 * defaults.
 */
internal fun modernBridge(server: Server, taskTtl: Duration = MIN_TASK_TTL): ModernBridge = ModernBridge(server) {
    cache(CacheableMethod.ServerDiscover, ttl = FIXED_LIST_TTL)
    cache(CacheableMethod.ToolsList, ttl = FIXED_LIST_TTL)
    cache(CacheableMethod.PromptsList, ttl = FIXED_LIST_TTL)
    cache(CacheableMethod.ResourcesTemplatesList, ttl = FIXED_LIST_TTL)
    cache(CacheableMethod.ResourcesList, ttl = Duration.ZERO)
    cache(CacheableMethod.ResourcesRead, ttl = Duration.ZERO)
    installTasks {
        creationWindow = TASK_CREATION_WINDOW
        ttl = taskTtl
    }
}

/**
 * How long a task-supporting call runs before a client that declared the Tasks extension gets a task
 * instead of the result. kt-mcpx's default, stated so a change of it shows up as a diff: a cached
 * `fetch_module` answers in milliseconds and stays a plain result; a conversion takes seconds.
 */
internal val TASK_CREATION_WINDOW: Duration = 250.milliseconds

/** The shortest task TTL: kt-mcpx's default, and what the default `--conversion-timeout` gets. */
internal val MIN_TASK_TTL: Duration = 1.hours

/**
 * How many conversion timeouts a task outlives. A fetch runs one converter process, bounded by
 * `--conversion-timeout`, but may first wait on its module's fetch lock or on `sharedOutputLock`
 * behind other conversions; the margin covers a few of those plus the parse.
 */
private const val TASK_TTL_PER_CONVERSION_TIMEOUT = 4

/**
 * How long a task stays readable after it is created; one still running then is cancelled, and its
 * result is lost. [MIN_TASK_TTL], or [TASK_TTL_PER_CONVERSION_TIMEOUT] times [conversionTimeout] when
 * that is longer: the option goes up to an hour, which a fixed hour would cut short.
 */
internal fun taskTtlFor(conversionTimeout: Duration): Duration =
    maxOf(MIN_TASK_TTL, conversionTimeout * TASK_TTL_PER_CONVERSION_TIMEOUT)

/**
 * Registers every tool the server offers. One list, shared by [McpServerFactory] and the tests that
 * check the tools' metadata and the MCPB manifest against it — a hand-copied list in a test would
 * keep passing while the production server drifted from it.
 */
internal fun Server.registerAllTools(
    service: FormsService,
    onFetched: suspend (ModuleKey) -> Unit = {},
) {
    val before = tools.keys.toSet()
    registerListModulesTool(service)
    registerFetchModuleTool(service, onFetched)
    registerGetModuleOverviewTool(service)
    registerListBlocksTool(service)
    registerGetBlockTool(service)
    registerListTriggersTool(service)
    registerGetTriggerTool(service)
    registerListProgramUnitsTool(service)
    registerGetProgramUnitTool(service)
    registerSearchSourceTool(service)
    registerSearchModulesTool(service)
    registerReadSourceTool(service)
    registerGetObjectXmlTool(service)
    // Annotation layer: the model writes durable meta-information about elements, and the read
    // tools above surface it inline (see the DTO `annotations` fields).
    registerAnnotateElementTool(service)
    registerRelateElementsTool(service)
    registerGetElementAnnotationsTool(service)
    registerSearchAnnotationsTool(service)
    registerRemoveAnnotationTool(service)
    // Every tool, annotation tools included: an annotation is about a module in a directory, and
    // without one there is no saying which directory's module it is.
    service.unavailableReason?.let { refuseTools(tools.keys - before, it) }
}
