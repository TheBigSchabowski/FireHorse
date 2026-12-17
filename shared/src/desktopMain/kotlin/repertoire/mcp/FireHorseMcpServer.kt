package repertoire.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import repertoire.core.Drawing
import repertoire.core.EngineEntry
import repertoire.core.EngineLine
import repertoire.core.EngineSession
import repertoire.core.Exchange
import repertoire.core.Explorer
import repertoire.core.ExplorerResult
import repertoire.core.ExplorerSource
import repertoire.core.Library
import repertoire.core.Mark
import repertoire.core.Move
import repertoire.core.Pgn
import repertoire.core.Position
import repertoire.core.QuizBuilder
import repertoire.core.SavedPlaylist
import repertoire.core.Scheduler
import repertoire.core.Score
import repertoire.core.Store
import repertoire.core.Uci
import repertoire.core.UciIo
import repertoire.core.Variant
import repertoire.core.VariantSearch
import repertoire.core.compactMoves
import repertoire.core.currentTimeMillis
import repertoire.core.launchEngine
import repertoire.core.launchSshEngine
import repertoire.core.newId
import repertoire.core.numberedSan
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Embedded FireHorse MCP server exposing repertoire management, position utilities, Lichess/Masters/Games
 * Explorer, UCI engines (local, SSH, or command/Colab wrappers), and background repertoire building.
 */
class FireHorseMcpServer(
    private val store: Store,
    explorerGateway: ExplorerGateway? = null,
    engineGateway: EngineGateway? = null,
    private val appVersion: String = "2.8.1",
) : AutoCloseable {

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val storeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val resolvedExplorerGateway: ExplorerGateway = explorerGateway ?: StoreExplorerGateway(store)
    private val resolvedEngineGateway: EngineGateway = engineGateway ?: StoreEngineGateway(store)
    private val enginePool = InteractiveEnginePool(resolvedEngineGateway)
    private val jobManager = RepertoireJobManager(
        store = store,
        storeMutex = storeMutex,
        explorerGateway = resolvedExplorerGateway,
        engineGateway = resolvedEngineGateway,
        scope = scope,
    )

    private val transport = McpTransport(
        serverName = "firehorse",
        serverVersion = appVersion,
        instructions = """
            FireHorse MCP server for chess opening repertoire training (Spaced Repetition / FSRS).
            - Use `firehorse_status` and `list_variants` to inspect the library and configured engines.
            - Use `explorer_query` (lichess / masters / games) and `engine_analyse` (depth, movetimeMs, or nodes for GPU Lc0) for step-by-step analysis.
            - For deep multi-branch repertoire generation (e.g. top Lichess lines + Stockfish/Lc0 replies up to move 10), prefer `repertoire_build_start` -> `repertoire_build_status` -> `repertoire_build_save` (or `autoSave: true`).
            - Moves accept both SAN ("1. e4 e5 2. Nf3 d5") and UCI ("e2e4 e7e5 g1f3 d7d5").
        """.trimIndent(),
        onShutdown = ::close,
    )

    init {
        registerAllTools()
        registerResources()
        registerPrompts()
    }

    fun toolNames(): List<String> = transport.toolNames()

    fun runStdio(input: InputStream, output: OutputStream) {
        transport.runStdio(input, output)
    }

    suspend fun handleRequestForTest(request: JsonObject): JsonObject? =
        transport.handleRequestForTest(request)

    override fun close() {
        jobManager.closeAll()
        enginePool.close()
        scope.cancel()
    }

    // ---- Tools ----------------------------------------------------------------------------

    private fun registerAllTools() {
        transport.registerTool(
            McpTool(
                name = "firehorse_status",
                description = "Get FireHorse data folder, library summary, FSRS due/new stats, openings count, configured engine names (without secrets), and whether a Lichess token is configured.",
                inputSchema = schemaObject(properties = emptyMap()),
            ) {
                val library = store.loadLibrary()
                val progress = store.loadProgress()
                val stats = Scheduler.stats(QuizBuilder.build(library.active), progress)
                val groups = library.groups()
                val archived = library.archivedGroups()
                buildJsonObject {
                    put("appVersion", appVersion)
                    put("dataLocation", store.location)
                    put("activeVariants", library.active.size)
                    put("archivedVariants", library.variants.size - library.active.size)
                    put("totalVariants", library.variants.size)
                    put("openingsCount", groups.size)
                    put("playlistsCount", library.playlists.size)
                    put("notesCount", library.notes.size)
                    put("hasLichessToken", library.settings.lichessToken.isNotBlank())
                    put(
                        "stats",
                        buildJsonObject {
                            put("new", stats.new)
                            put("due", stats.due)
                            put("total", stats.total)
                        },
                    )
                    put(
                        "openings",
                        buildJsonArray {
                            for (g in groups) {
                                add(
                                    buildJsonObject {
                                        put("opening", g.opening)
                                        put("count", g.variants.size)
                                        put("pinned", g.pinned)
                                    },
                                )
                            }
                        },
                    )
                    put(
                        "archivedOpenings",
                        buildJsonArray {
                            for (g in archived) {
                                add(
                                    buildJsonObject {
                                        put("opening", g.opening)
                                        put("count", g.variants.size)
                                    },
                                )
                            }
                        },
                    )
                    put(
                        "engines",
                        buildJsonArray {
                            val chosen = library.settings.chosenEngine
                            for (e in library.settings.engines) {
                                add(engineSummaryJson(e, library, isChosen = e == chosen))
                            }
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "list_variants",
                description = "List variants from the FireHorse library, with optional opening filter, FireHorse search query (moves, color, words), side filter, archive toggle, and pagination.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "opening" to propString("Filter by exact opening name (case-insensitive)."),
                        "query" to propString("FireHorse search syntax (e.g. 'e4 e5 schwarz' or 'Elephant Gambit')."),
                        "playWhite" to propBool("Filter by side played (true = White, false = Black)."),
                        "includeArchived" to propBool("Include archived variants (default false)."),
                        "limit" to propInt("Maximum variants to return (default 100, max 500)."),
                        "offset" to propInt("Number of matching variants to skip (default 0)."),
                    ),
                ),
            ) { args ->
                val library = store.loadLibrary()
                val openingFilter = args.str("opening")?.trim()
                val query = args.str("query")?.trim().orEmpty()
                val playWhiteFilter = args.bool("playWhite")
                val includeArchived = args.bool("includeArchived") ?: false
                val limit = (args.int("limit") ?: 100).coerceIn(1, 500)
                val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
                val search = VariantSearch(query)

                val matched = library.variants.filter { v ->
                    (includeArchived || !v.archived) &&
                        (openingFilter == null || Library.openingOf(v).equals(openingFilter, ignoreCase = true)) &&
                        (playWhiteFilter == null || v.playWhite == playWhiteFilter) &&
                        (!search.active || search.matches(v))
                }
                val page = matched.drop(offset).take(limit)
                buildJsonObject {
                    put("totalMatching", matched.size)
                    put("offset", offset)
                    put("limit", limit)
                    put(
                        "variants",
                        buildJsonArray {
                            for (v in page) add(variantSummaryJson(v))
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "get_variant",
                description = "Get full details for a variant by id, including SAN/UCI moves, final FEN, theory, drawings, PGN, and FSRS review state.",
                inputSchema = schemaObject(
                    required = listOf("id"),
                    properties = mapOf(
                        "id" to propString("The variant id."),
                    ),
                ),
            ) { args ->
                val id = args.requireStr("id")
                val library = store.loadLibrary()
                val progress = store.loadProgress()
                val v = library.variants.firstOrNull { it.id == id }
                    ?: throw IllegalArgumentException("Variante „$id“ wurde nicht gefunden.")
                val review = progress.cards[id]
                buildJsonObject {
                    put("id", v.id)
                    put("opening", v.opening)
                    put("name", v.name)
                    put("playWhite", v.playWhite)
                    put("startFen", v.startFen)
                    put("finalFen", v.target.fen)
                    put("compactSan", compactMoves(v.numberedSan()))
                    put("movesUci", JsonArray(v.moves.map(::JsonPrimitive)))
                    put("movesSan", JsonArray(v.numberedSan().map(::JsonPrimitive)))
                    put("theory", v.theory)
                    put("archived", v.archived)
                    put("pgn", Pgn.exportAll(v, library.settings.penColors))
                    put("drawings", json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Drawing.serializer()), v.drawings))
                    if (review != null) {
                        put(
                            "reviewState",
                            buildJsonObject {
                                put("stability", review.stability)
                                put("difficulty", review.difficulty)
                                put("due", review.due)
                                put("lastReview", review.lastReview)
                                put("reps", review.reps)
                                put("lapses", review.lapses)
                                put("suspended", review.suspended)
                            },
                        )
                    }
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "save_variant",
                description = "Create or update a variant in FireHorse. Provide either `moves` (SAN or UCI) or `pgn`. Updating moves resets its FSRS review state.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "id" to propString("Existing variant id to update; omit to create a new variant."),
                        "opening" to propString("Opening name (e.g. 'Elephant Gambit')."),
                        "name" to propString("Variant name (e.g. 'Variante 1')."),
                        "moves" to propString("Move list in SAN or UCI (e.g. '1. e4 e5 2. Nf3 d5')."),
                        "pgn" to propString("Full PGN text (alternative to `moves`; headers/theory/drawings are parsed too)."),
                        "playWhite" to propBool("True if trained as White, false for Black."),
                        "startFen" to propString("Optional starting FEN (defaults to standard starting position)."),
                        "theory" to propString("Optional theory notes (supports ((cloze)) and @move refs)."),
                        "drawings" to propObjectArray(
                            "Optional drawings at plies.",
                            schemaObject(
                                required = listOf("ply", "marks"),
                                properties = mapOf(
                                    "ply" to propInt("Half-move index (0..moves.size)."),
                                    "marks" to propArray("Marks like 'd5', '2:e2e4', '#f7'.", "string"),
                                    "question" to propString("Optional question for memory check."),
                                ),
                            ),
                        ),
                        "archived" to propBool("Whether the variant is archived (default false)."),
                    ),
                ),
            ) { args ->
                val rawId = args.str("id")?.takeIf { it.isNotBlank() }
                val rawPgn = args.str("pgn")?.takeIf { it.isNotBlank() }
                val rawMoves = args.str("moves")?.takeIf { it.isNotBlank() }

                val parsedPgn = rawPgn?.let { Pgn.parseAll(it) }
                val rawStartFen = args.str("startFen")?.takeIf { it.isNotBlank() }
                    ?: parsedPgn?.startFen
                    ?: Position.START_FEN
                val startPos = Position.fromFen(rawStartFen)
                startPos.problem()?.let { throw IllegalArgumentException(it) }

                val movesUci = when {
                    rawMoves != null -> Exchange.parseMoves(rawMoves, startPos)
                    parsedPgn != null -> parsedPgn.moves
                    else -> throw IllegalArgumentException("Entweder `moves` oder `pgn` muss angegeben sein.")
                }
                require(movesUci.isNotEmpty()) { "Eine Variante braucht mindestens einen Zug." }

                val parsedDrawings = args.array("drawings")?.map { el ->
                    val obj = el.jsonObject
                    val ply = obj.int("ply") ?: throw IllegalArgumentException("Drawing braucht `ply`.")
                    val marks = obj.array("marks")?.map { m -> Mark.parse(m.jsonPrimitive.content) }.orEmpty()
                    val question = obj.str("question").orEmpty()
                    Drawing(ply, marks, question)
                }?.filter { it.ply in 0..movesUci.size && it.marks.isNotEmpty() }
                    ?: parsedPgn?.drawings
                    ?: emptyList()

                val saved = storeMutex.withLock {
                    val library = store.loadLibrary()
                    val progress = store.loadProgress()
                    val existing = rawId?.let { id -> library.variants.firstOrNull { it.id == id } }
                    val opening = (args.str("opening") ?: parsedPgn?.opening ?: existing?.opening ?: "").trim()
                    val name = (args.str("name") ?: parsedPgn?.name ?: existing?.name ?: "").trim()
                    require(name.isNotBlank()) { "Name der Variante darf nicht leer sein." }
                    val playWhite = args.bool("playWhite") ?: parsedPgn?.playWhite ?: existing?.playWhite ?: true
                    val theory = args.str("theory") ?: parsedPgn?.theory ?: existing?.theory ?: ""
                    val archived = args.bool("archived") ?: existing?.archived ?: false
                    val id = rawId ?: newId()

                    val variant = Variant(
                        id = id,
                        opening = opening,
                        name = name,
                        moves = movesUci,
                        playWhite = playWhite,
                        theory = theory,
                        startFen = startPos.fen,
                        drawings = parsedDrawings,
                        archived = archived,
                    )
                    val nextVariants = if (existing != null) {
                        library.variants.map { if (it.id == id) variant else it }
                    } else {
                        library.variants + variant
                    }
                    store.saveLibrary(library.copy(variants = nextVariants))
                    if (existing != null && !existing.sameLine(variant)) {
                        store.saveProgress(progress.copy(cards = progress.cards - id))
                    }
                    variant to (existing != null)
                }
                val (variant, updated) = saved
                buildJsonObject {
                    put("status", if (updated) "updated" else "created")
                    put("variant", variantSummaryJson(variant))
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "batch_save_variants",
                description = "Save multiple variants atomically in one write, with duplicate skipping and optional playlist creation.",
                inputSchema = schemaObject(
                    required = listOf("variants"),
                    properties = mapOf(
                        "opening" to propString("Default opening name for items without `opening`."),
                        "playWhite" to propBool("Default side played for items without `playWhite` (default true)."),
                        "startFen" to propString("Default start FEN for items without `startFen`."),
                        "skipDuplicates" to propBool("Skip variants whose (startFen, moves) already exist (default true)."),
                        "replaceExistingOpening" to propBool("If true and `opening` is set, remove existing variants of that opening first (default false)."),
                        "createPlaylist" to propString("Optional playlist name to create containing all newly saved variants."),
                        "variants" to propObjectArray(
                            "List of variants to save.",
                            schemaObject(
                                required = listOf("name", "moves"),
                                properties = mapOf(
                                    "name" to propString("Variant name."),
                                    "moves" to propString("Moves in SAN or UCI."),
                                    "opening" to propString("Optional opening override."),
                                    "playWhite" to propBool("Optional playWhite override."),
                                    "startFen" to propString("Optional startFen override."),
                                    "theory" to propString("Optional theory text."),
                                ),
                            ),
                        ),
                    ),
                ),
            ) { args ->
                val defaultOpening = args.str("opening")?.trim().orEmpty()
                val defaultPlayWhite = args.bool("playWhite") ?: true
                val defaultStartFen = args.str("startFen")?.takeIf { it.isNotBlank() } ?: Position.START_FEN
                val skipDuplicates = args.bool("skipDuplicates") ?: true
                val replaceOpening = args.bool("replaceExistingOpening") ?: false
                val createPlaylist = args.str("createPlaylist")?.takeIf { it.isNotBlank() }
                val items = args.array("variants") ?: throw IllegalArgumentException("`variants` array fehlt.")
                require(items.isNotEmpty()) { "`variants` darf nicht leer sein." }

                val summary = storeMutex.withLock {
                    var library = store.loadLibrary()
                    val progress = store.loadProgress()
                    val removedIds = if (replaceOpening && defaultOpening.isNotBlank()) {
                        library.variants.filter { Library.openingOf(it).equals(defaultOpening, ignoreCase = true) }.map { it.id }.toSet()
                    } else {
                        emptySet()
                    }
                    var nextVariants = if (removedIds.isEmpty()) library.variants else library.variants.filterNot { it.id in removedIds }
                    val existingKeys = nextVariants.map { it.startFen to it.moves }.toMutableSet()
                    var added = 0
                    var skipped = 0
                    val savedIds = mutableListOf<String>()

                    for ((idx, el) in items.withIndex()) {
                        val obj = el.jsonObject
                        val name = obj.requireStr("name").trim()
                        val movesRaw = obj.requireStr("moves")
                        val opening = (obj.str("opening") ?: defaultOpening).trim()
                        val playWhite = obj.bool("playWhite") ?: defaultPlayWhite
                        val fenRaw = obj.str("startFen")?.takeIf { it.isNotBlank() } ?: defaultStartFen
                        val startPos = Position.fromFen(fenRaw)
                        startPos.problem()?.let { throw IllegalArgumentException("Eintrag ${idx + 1}: $it") }
                        val uci = Exchange.parseMoves(movesRaw, startPos)
                        require(uci.isNotEmpty()) { "Eintrag ${idx + 1} („$name“): keine Züge." }
                        val sig = startPos.fen to uci
                        if (skipDuplicates && sig in existingKeys) {
                            skipped++
                            continue
                        }
                        val id = newId()
                        val variant = Variant(
                            id = id,
                            opening = opening,
                            name = name,
                            moves = uci,
                            playWhite = playWhite,
                            theory = obj.str("theory").orEmpty(),
                            startFen = startPos.fen,
                        )
                        nextVariants = nextVariants + variant
                        existingKeys += sig
                        savedIds += id
                        added++
                    }

                    var nextPlaylists = if (removedIds.isEmpty()) {
                        library.playlists
                    } else {
                        library.playlists.map { p -> p.copy(variantIds = p.variantIds.filterNot { it in removedIds }) }
                    }
                    var playlistId: String? = null
                    if (createPlaylist != null && savedIds.isNotEmpty()) {
                        playlistId = newId()
                        nextPlaylists = nextPlaylists + SavedPlaylist(playlistId, createPlaylist, savedIds)
                    }
                    library = library.copy(variants = nextVariants, playlists = nextPlaylists)
                    store.saveLibrary(library)
                    if (removedIds.isNotEmpty()) {
                        store.saveProgress(progress.copy(cards = progress.cards - removedIds))
                    }
                    SaveVariantsSummary(added, skipped, removedIds.size, savedIds, playlistId)
                }
                json.encodeToJsonElement(SaveVariantsSummary.serializer(), summary)
            },
        )

        transport.registerTool(
            McpTool(
                name = "delete_variants",
                description = "Delete variants by explicit `ids` or by `opening` name, cleaning up pins, playlists, and FSRS cards.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "ids" to propArray("List of variant ids to delete.", "string"),
                        "opening" to propString("Delete all variants of this opening (case-insensitive)."),
                        "archivedOnly" to propBool("If deleting by opening, only delete archived variants (default false)."),
                    ),
                ),
            ) { args ->
                val ids = args.array("ids")?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
                val opening = args.str("opening")?.trim()
                val archivedOnly = args.bool("archivedOnly") ?: false
                require(ids.isNotEmpty() || !opening.isNullOrBlank()) { "Entweder `ids` oder `opening` angeben." }

                val deletedIds = storeMutex.withLock {
                    val library = store.loadLibrary()
                    val progress = store.loadProgress()
                    val toRemove = library.variants.filter { v ->
                        v.id in ids || (!opening.isNullOrBlank() && Library.openingOf(v).equals(opening, ignoreCase = true) && (!archivedOnly || v.archived))
                    }.map { it.id }.toSet()
                    if (toRemove.isEmpty()) return@withLock emptyList<String>()

                    val remaining = library.variants.filterNot { it.id in toRemove }
                    val remainingOpenings = remaining.filterNot { it.archived }.map(Library::openingOf).toSet()
                    store.saveLibrary(
                        library.copy(
                            variants = remaining,
                            pinned = library.pinned.filter { it in remainingOpenings },
                            playlists = library.playlists.map { p -> p.copy(variantIds = p.variantIds.filterNot { it in toRemove }) },
                        ),
                    )
                    store.saveProgress(progress.copy(cards = progress.cards - toRemove))
                    toRemove.toList()
                }
                buildJsonObject {
                    put("deletedCount", deletedIds.size)
                    put("deletedIds", JsonArray(deletedIds.map(::JsonPrimitive)))
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "archive_variants",
                description = "Archive or restore variants by `ids` or `opening`.",
                inputSchema = schemaObject(
                    required = listOf("archived"),
                    properties = mapOf(
                        "archived" to propBool("True to archive, false to restore."),
                        "ids" to propArray("Variant ids to update.", "string"),
                        "opening" to propString("Opening name to archive/restore."),
                    ),
                ),
            ) { args ->
                val archived = args.bool("archived") ?: throw IllegalArgumentException("`archived` fehlt.")
                val ids = args.array("ids")?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
                val opening = args.str("opening")?.trim()
                require(ids.isNotEmpty() || !opening.isNullOrBlank()) { "Entweder `ids` oder `opening` angeben." }

                val count = storeMutex.withLock {
                    val library = store.loadLibrary()
                    var changed = 0
                    val next = library.variants.map { v ->
                        val match = v.id in ids || (!opening.isNullOrBlank() && Library.openingOf(v).equals(opening, ignoreCase = true))
                        if (match && v.archived != archived) {
                            changed++
                            v.copy(archived = archived)
                        } else {
                            v
                        }
                    }
                    if (changed > 0) {
                        val activeOpenings = next.filterNot { it.archived }.map(Library::openingOf).toSet()
                        val playlists = if (archived) {
                            val archivedIds = next.filter { it.archived }.map { it.id }.toSet()
                            library.playlists.map { p -> p.copy(variantIds = p.variantIds.filterNot { it in archivedIds }) }
                        } else {
                            library.playlists
                        }
                        store.saveLibrary(
                            library.copy(
                                variants = next,
                                pinned = library.pinned.filter { it in activeOpenings },
                                playlists = playlists,
                            ),
                        )
                    }
                    changed
                }
                buildJsonObject {
                    put("updatedCount", count)
                    put("archived", archived)
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "manage_playlists",
                description = "List, create, update, or delete custom FireHorse playlists.",
                inputSchema = schemaObject(
                    required = listOf("action"),
                    properties = mapOf(
                        "action" to propString("Operation to perform.", listOf("list", "create", "update", "delete")),
                        "id" to propString("Playlist id (required for update/delete)."),
                        "name" to propString("Playlist name (for create/update)."),
                        "variantIds" to propArray("Ordered variant ids (for create/update).", "string"),
                    ),
                ),
            ) { args ->
                when (val action = args.requireStr("action").lowercase()) {
                    "list" -> {
                        val library = store.loadLibrary()
                        buildJsonObject {
                            put(
                                "playlists",
                                buildJsonArray {
                                    for (p in library.playlists) {
                                        add(
                                            buildJsonObject {
                                                put("id", p.id)
                                                put("name", p.name)
                                                put("variantIds", JsonArray(p.variantIds.map(::JsonPrimitive)))
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                    "create" -> {
                        val name = args.requireStr("name").trim()
                        val variantIds = args.array("variantIds")?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                        val playlist = storeMutex.withLock {
                            val library = store.loadLibrary()
                            val activeIds = library.active.map { it.id }.toSet()
                            val filtered = variantIds.filter { it in activeIds }
                            val created = SavedPlaylist(newId(), name, filtered)
                            store.saveLibrary(library.copy(playlists = library.playlists + created))
                            created
                        }
                        buildJsonObject {
                            put("id", playlist.id)
                            put("name", playlist.name)
                            put("variantIds", JsonArray(playlist.variantIds.map(::JsonPrimitive)))
                        }
                    }
                    "update" -> {
                        val id = args.requireStr("id")
                        val newName = args.str("name")?.trim()
                        val newVariantIds = args.array("variantIds")?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        val updated = storeMutex.withLock {
                            val library = store.loadLibrary()
                            val old = library.playlists.firstOrNull { it.id == id }
                                ?: throw IllegalArgumentException("Playlist „$id“ wurde nicht gefunden.")
                            val activeIds = library.active.map { it.id }.toSet()
                            val next = old.copy(
                                name = newName?.takeIf { it.isNotBlank() } ?: old.name,
                                variantIds = newVariantIds?.filter { it in activeIds } ?: old.variantIds,
                            )
                            store.saveLibrary(library.copy(playlists = library.playlists.map { if (it.id == id) next else it }))
                            next
                        }
                        buildJsonObject {
                            put("id", updated.id)
                            put("name", updated.name)
                            put("variantIds", JsonArray(updated.variantIds.map(::JsonPrimitive)))
                        }
                    }
                    "delete" -> {
                        val id = args.requireStr("id")
                        val removed = storeMutex.withLock {
                            val library = store.loadLibrary()
                            val next = library.playlists.filterNot { it.id == id }
                            val didRemove = next.size != library.playlists.size
                            if (didRemove) store.saveLibrary(library.copy(playlists = next))
                            didRemove
                        }
                        buildJsonObject { put("deleted", removed); put("id", id) }
                    }
                    else -> throw IllegalArgumentException("Unbekannte Aktion „$action“.")
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "manage_notes",
                description = "List, read, or update opening notes (`Library.notes`, including 'Allgemein').",
                inputSchema = schemaObject(
                    required = listOf("action"),
                    properties = mapOf(
                        "action" to propString("Operation to perform.", listOf("list", "get", "set")),
                        "opening" to propString("Opening name or 'Allgemein' (for get/set)."),
                        "text" to propString("Note text (for set; blank deletes the note)."),
                    ),
                ),
            ) { args ->
                when (val action = args.requireStr("action").lowercase()) {
                    "list" -> {
                        val notes = store.loadLibrary().notes
                        buildJsonObject {
                            put("notes", JsonObject(notes.mapValues { JsonPrimitive(it.value) }))
                        }
                    }
                    "get" -> {
                        val opening = args.requireStr("opening")
                        val text = store.loadLibrary().notes[opening].orEmpty()
                        buildJsonObject { put("opening", opening); put("text", text) }
                    }
                    "set" -> {
                        val opening = args.requireStr("opening").trim()
                        val text = args.str("text").orEmpty().trimEnd()
                        storeMutex.withLock {
                            val library = store.loadLibrary()
                            val nextNotes = if (text.isBlank()) library.notes - opening else library.notes + (opening to text)
                            store.saveLibrary(library.copy(notes = nextNotes))
                        }
                        buildJsonObject { put("opening", opening); put("text", text); put("saved", true) }
                    }
                    else -> throw IllegalArgumentException("Unbekannte Aktion „$action“.")
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "export_library",
                description = "Export FireHorse variants as FireHorse JSON (`Exchange`) or multi-game PGN.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "format" to propString("Output format: 'json' or 'pgn' (default 'json').", listOf("json", "pgn")),
                        "opening" to propString("Optional opening filter."),
                        "includeArchived" to propBool("Include archived variants (default false)."),
                        "withProgress" to propBool("Include FSRS review state in JSON export (default false)."),
                    ),
                ),
            ) { args ->
                val format = (args.str("format") ?: "json").lowercase()
                val opening = args.str("opening")?.trim()
                val includeArchived = args.bool("includeArchived") ?: false
                val withProgress = args.bool("withProgress") ?: false
                val library = store.loadLibrary()
                val progress = store.loadProgress()
                val selected = library.variants.filter { v ->
                    (includeArchived || !v.archived) &&
                        (opening == null || Library.openingOf(v).equals(opening, ignoreCase = true))
                }
                val content = when (format) {
                    "json" -> Exchange.export(selected, progress, withProgress = withProgress)
                    "pgn" -> selected.joinToString("\n\n") { Pgn.exportAll(it, library.settings.penColors) }
                    else -> throw IllegalArgumentException("Unbekanntes Format „$format“.")
                }
                buildJsonObject {
                    put("format", format)
                    put("count", selected.size)
                    put("content", content)
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "position_info",
                description = "Play SAN or UCI moves from standard start or `startFen`, returning FEN, position key, turn, compact SAN, and all legal moves.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "moves" to propString("Moves in SAN or UCI from `startFen`."),
                        "startFen" to propString("Optional starting FEN."),
                    ),
                ),
            ) { args ->
                val (startPos, uciMoves, pos) = resolveBoard(args)
                val compact = if (uciMoves.isEmpty()) "" else compactMoves(Variant("", "", "", uciMoves, startFen = startPos.fen).numberedSan())
                buildJsonObject {
                    put("fen", pos.fen)
                    put("positionKey", pos.key)
                    put("whiteToMove", pos.whiteToMove)
                    put("fullmoveNumber", pos.fullmoveNumber)
                    put("compactSan", compact)
                    put("uciMoves", JsonArray(uciMoves.map(::JsonPrimitive)))
                    put(
                        "legalMoves",
                        buildJsonArray {
                            for (m in pos.legalMoves()) {
                                add(
                                    buildJsonObject {
                                        put("san", pos.san(m))
                                        put("uci", m.uci)
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "explorer_query",
                description = "Query Lichess opening explorer ('lichess'), Masters database ('masters'), or local player GameTree ('games') at a FEN or move sequence.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "source" to propString("Database source (default 'lichess').", listOf("lichess", "masters", "games")),
                        "fen" to propString("Target position FEN (alternative to `moves`)."),
                        "moves" to propString("Moves in SAN or UCI from `startFen`."),
                        "startFen" to propString("Optional starting FEN when using `moves`."),
                        "speeds" to propArray("Lichess speeds filter (default blitz, rapid, classical).", "string"),
                        "ratings" to propArray("Lichess ratings filter (default 1600, 1800, 2000, 2200, 2500).", "integer"),
                        "maxMoves" to propInt("Maximum moves to ask from Explorer (1..30, default 15)."),
                    ),
                ),
            ) { args ->
                val source = parseExplorerSource(args.str("source") ?: "lichess")
                val (_, _, pos) = resolveBoard(args)
                val speeds = args.array("speeds")?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: Explorer.DEFAULT_SPEEDS
                val ratings = args.array("ratings")?.mapNotNull { it.jsonPrimitive.intOrNull } ?: Explorer.DEFAULT_RATINGS
                val maxMoves = (args.int("maxMoves") ?: 15).coerceIn(1, 30)

                val res = resolvedExplorerGateway.query(source, pos.fen, speeds, ratings, maxMoves)
                val total = res.games.coerceAtLeast(1L)
                val (wPct, dPct, bPct) = Explorer.percents(res.white, res.draws, res.black)
                buildJsonObject {
                    put("source", source.name.lowercase())
                    put("fen", pos.fen)
                    put("games", res.games)
                    put("white", res.white)
                    put("draws", res.draws)
                    put("black", res.black)
                    put("whitePercent", wPct)
                    put("drawPercent", dPct)
                    put("blackPercent", bPct)
                    res.opening?.let {
                        put("eco", it.eco)
                        put("openingName", it.name)
                    }
                    put(
                        "moves",
                        buildJsonArray {
                            for (m in res.moves) {
                                val (mw, md, mb) = Explorer.percents(m.white, m.draws, m.black)
                                val share = ((m.games * 1000.0 / total).roundToInt()) / 10.0
                                add(
                                    buildJsonObject {
                                        put("san", m.san)
                                        put("uci", m.uci)
                                        put("games", m.games)
                                        put("sharePercent", share)
                                        put("white", m.white)
                                        put("draws", m.draws)
                                        put("black", m.black)
                                        put("whitePercent", mw)
                                        put("drawPercent", md)
                                        put("blackPercent", mb)
                                        m.averageRating?.let { put("averageRating", it) }
                                        m.played?.let { put("played", it) }
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "list_engines",
                description = "List all configured UCI engines (local binaries, command/Colab wrappers, and SSH engines) without exposing credentials.",
                inputSchema = schemaObject(properties = emptyMap()),
            ) {
                val library = store.loadLibrary()
                val chosen = library.settings.chosenEngine
                buildJsonObject {
                    put("chosenEngineId", chosen?.id ?: "")
                    put(
                        "engines",
                        buildJsonArray {
                            for (e in library.settings.engines) {
                                add(engineSummaryJson(e, library, isChosen = e == chosen))
                            }
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "engine_analyse",
                description = "Analyse a chess position (via `fen` or `moves`) with Stockfish, Lc0 (T4 GPU via `nodes`), or an SSH engine configured in FireHorse. Reuses a warm engine session across calls.",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "fen" to propString("FEN to analyse (alternative to `moves`)."),
                        "moves" to propString("SAN or UCI moves from `startFen`."),
                        "startFen" to propString("Optional starting FEN."),
                        "engine" to propString("Engine id or name from `list_engines` (defaults to chosen engine). Only engines configured in FireHorse can be used."),
                        "depth" to propInt("Target search depth (default 18 if depth/movetimeMs/nodes are all omitted)."),
                        "movetimeMs" to propInt("Fixed search time in milliseconds."),
                        "nodes" to propInt("Fixed node budget (recommended for GPU Lc0, e.g. 50000)."),
                        "multipv" to propInt("Number of principal variations (1..10, default 3)."),
                        "threads" to propInt("Override Threads UCI option."),
                        "hashMb" to propInt("Override Hash UCI option in MB."),
                    ),
                ),
            ) { args ->
                val (_, _, pos) = resolveBoard(args)
                require(pos.legalMoves().isNotEmpty()) { "In dieser Stellung gibt es keinen legalen Zug mehr." }
                val engineSpec = args.str("engine")?.takeIf { it.isNotBlank() }
                val depthArg = args.int("depth")?.takeIf { it > 0 }
                val movetimeArg = args.int("movetimeMs")?.takeIf { it > 0 }
                val nodesArg = args.long("nodes")?.takeIf { it > 0L }
                val effectiveDepth = if (depthArg == null && movetimeArg == null && nodesArg == null) 18 else depthArg
                val multipv = (args.int("multipv") ?: 3).coerceIn(1, 10)
                val threads = args.int("threads")?.takeIf { it > 0 }
                val hashMb = args.int("hashMb")?.takeIf { it >= 16 }

                val (label, lines) = enginePool.analyse(
                    engineSpec = engineSpec,
                    threads = threads,
                    hashMb = hashMb,
                    multipv = multipv,
                    position = pos,
                    depth = effectiveDepth,
                    movetimeMs = movetimeArg,
                    nodes = nodesArg,
                )
                buildJsonObject {
                    put("engine", label)
                    put("fen", pos.fen)
                    put("depthReached", lines.firstOrNull()?.depth ?: 0)
                    put(
                        "lines",
                        buildJsonArray {
                            for (line in lines) {
                                val score = scoreFromCached(line)
                                putLineObject(pos, line, score)
                            }
                        },
                    )
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "repertoire_build_start",
                description = """
                    Start an asynchronous background job to build an opening repertoire tree combining Explorer move popularity (opponent) with UCI engine replies (our side).
                    Supports e.g. top N Lichess moves at root (`rootTopMoves`), branching every Nth opponent move (`branchEveryNthOpponentMove`, `deviationMoves`), stopping at `maxFullMoves`, and capping at `maxVariants`.
                    Persists cache and handles Lichess 429 backoff automatically. Returns immediately with `jobId`.
                """.trimIndent(),
                inputSchema = schemaObject(
                    required = listOf("opening", "playWhite"),
                    properties = mapOf(
                        "opening" to propString("Opening name for all generated variants (e.g. 'Elephant Gambit')."),
                        "nameTemplate" to propString("Variant name template supporting {n}, {eco}, {line} (default 'Variante {n}')."),
                        "startMoves" to propString("Starting moves in SAN or UCI (e.g. '1. e4 e5 2. Nf3 d5')."),
                        "startFen" to propString("Optional starting FEN."),
                        "playWhite" to propBool("True if we play White, false if we play Black."),
                        "maxFullMoves" to propInt("Stop expanding lines past this fullmove number (default 10)."),
                        "maxPlies" to propInt("Optional exact ply limit instead of maxFullMoves."),
                        "maxVariants" to propInt("Target number of variants (1..500, default 30)."),
                        "source" to propString("Explorer source: 'lichess', 'masters', or 'games' (default 'lichess')."),
                        "speeds" to propArray("Lichess speeds filter.", "string"),
                        "ratings" to propArray("Lichess ratings filter.", "integer"),
                        "rootTopMoves" to propInt("How many top opponent moves to branch at the first opponent turn (default 1; set e.g. 10 for top 10 Lichess lines)."),
                        "branchEveryNthOpponentMove" to propInt("Branch with `deviationMoves` on every Nth opponent turn (e.g. 2 for 'every second deviation', default 1)."),
                        "deviationMoves" to propInt("How many opponent moves to take on branching turns (default 1; e.g. 2)."),
                        "branchPhaseOffset" to propInt("Phase offset for every-Nth branching (0 = turns 2,4,6...; 1 = turns 1,3,5..., default 0)."),
                        "minGames" to propInt("Minimum Explorer games for a branch (default 20)."),
                        "minSharePercent" to propNumber("Minimum move share % for secondary branches (default 2.0)."),
                        "requestDelayMs" to propInt("Delay between live Lichess requests in ms (default 350)."),
                        "engine" to propString("Engine id or name from `list_engines` (defaults to chosen engine). Only engines configured in FireHorse can be used."),
                        "depth" to propInt("Engine depth per position (default 20 if depth/movetimeMs/nodes omitted)."),
                        "movetimeMs" to propInt("Engine time per position in ms."),
                        "nodes" to propInt("Engine nodes per position (great for Colab T4 Lc0)."),
                        "multipv" to propInt("Engine MultiPV (default 1)."),
                        "rank" to propInt("1 = best engine move, 2 = 2nd best, etc. (default 1)."),
                        "threads" to propInt("Engine threads override."),
                        "hashMb" to propInt("Engine hash MB override."),
                        "autoSave" to propBool("Save generated variants into FireHorse automatically when completed (default true)."),
                        "replaceExistingOpening" to propBool("Replace existing variants in `opening` before saving (default false)."),
                        "skipDuplicates" to propBool("Skip lines already present in library (default true)."),
                        "includeTheory" to propBool("Include ECO/evaluation annotations as variant theory (default false)."),
                        "createPlaylist" to propString("Optional playlist name to create from generated variants."),
                        "balanceRootMoves" to propBool("Spread `maxVariants` over the first opponent moves by their share so every top move gets at least one line (default true)."),
                        "engineFallbackOutOfBook" to propBool("When the Explorer has no eligible move, let the engine choose the opponent's move so lines still reach `maxFullMoves` (default true)."),
                    ),
                ),
            ) { args ->
                val cfg = RepertoireBuildConfig(
                    opening = args.requireStr("opening"),
                    nameTemplate = args.str("nameTemplate") ?: "Variante {n}",
                    startMoves = args.str("startMoves").orEmpty(),
                    startFen = args.str("startFen")?.takeIf { it.isNotBlank() } ?: Position.START_FEN,
                    playWhite = args.bool("playWhite") ?: throw IllegalArgumentException("`playWhite` muss true oder false sein."),
                    maxFullMoves = args.int("maxFullMoves") ?: 10,
                    maxPlies = args.int("maxPlies"),
                    maxVariants = args.int("maxVariants") ?: 30,
                    source = args.str("source") ?: "lichess",
                    speeds = args.array("speeds")?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: Explorer.DEFAULT_SPEEDS,
                    ratings = args.array("ratings")?.mapNotNull { it.jsonPrimitive.intOrNull } ?: Explorer.DEFAULT_RATINGS,
                    rootTopMoves = args.int("rootTopMoves") ?: 1,
                    branchEveryNthOpponentMove = args.int("branchEveryNthOpponentMove") ?: 1,
                    deviationMoves = args.int("deviationMoves") ?: 1,
                    branchPhaseOffset = args.int("branchPhaseOffset") ?: 0,
                    minGames = args.long("minGames") ?: 20L,
                    minSharePercent = args.double("minSharePercent") ?: 2.0,
                    requestDelayMs = args.long("requestDelayMs") ?: 350L,
                    engine = args.str("engine")?.takeIf { it.isNotBlank() },
                    depth = args.int("depth"),
                    movetimeMs = args.int("movetimeMs"),
                    nodes = args.long("nodes"),
                    multipv = args.int("multipv") ?: 1,
                    rank = args.int("rank") ?: 1,
                    threads = args.int("threads"),
                    hashMb = args.int("hashMb"),
                    autoSave = args.bool("autoSave") ?: true,
                    replaceExistingOpening = args.bool("replaceExistingOpening") ?: false,
                    skipDuplicates = args.bool("skipDuplicates") ?: true,
                    includeTheory = args.bool("includeTheory") ?: false,
                    createPlaylist = args.str("createPlaylist")?.takeIf { it.isNotBlank() },
                    balanceRootMoves = args.bool("balanceRootMoves") ?: true,
                    engineFallbackOutOfBook = args.bool("engineFallbackOutOfBook") ?: true,
                )
                val snapshot = jobManager.start(cfg)
                json.encodeToJsonElement(JobSnapshot.serializer(), snapshot)
            },
        )

        transport.registerTool(
            McpTool(
                name = "repertoire_build_status",
                description = "Check status, progress, ETA, cache hits, and generated lines of a `repertoire_build_start` job (or list all jobs if `jobId` is omitted).",
                inputSchema = schemaObject(
                    properties = mapOf(
                        "jobId" to propString("Job id returned by `repertoire_build_start`."),
                        "includeLines" to propBool("Include full generated lines list (default true for single job)."),
                    ),
                ),
            ) { args ->
                val jobId = args.str("jobId")?.takeIf { it.isNotBlank() }
                if (jobId == null) {
                    val all = jobManager.listStatuses()
                    buildJsonObject {
                        put(
                            "jobs",
                            buildJsonArray {
                                for (s in all) {
                                    add(
                                        buildJsonObject {
                                            put("jobId", s.jobId)
                                            put("status", s.status)
                                            put("opening", s.config.opening)
                                            put("variantsGenerated", s.variantsGenerated)
                                            put("maxVariants", s.maxVariants)
                                            put("elapsedSeconds", s.elapsedSeconds)
                                            s.error?.let { put("error", it) }
                                        },
                                    )
                                }
                            },
                        )
                    }
                } else {
                    val snap = jobManager.status(jobId)
                        ?: throw IllegalArgumentException("Job „$jobId“ wurde nicht gefunden.")
                    val includeLines = args.bool("includeLines") ?: true
                    val out = if (includeLines) snap else snap.copy(lines = emptyList())
                    json.encodeToJsonElement(JobSnapshot.serializer(), out)
                }
            },
        )

        transport.registerTool(
            McpTool(
                name = "repertoire_build_cancel",
                description = "Cancel a running repertoire builder job cleanly while keeping cached evaluations and partial lines.",
                inputSchema = schemaObject(
                    required = listOf("jobId"),
                    properties = mapOf(
                        "jobId" to propString("Job id to cancel."),
                    ),
                ),
            ) { args ->
                val jobId = args.requireStr("jobId")
                val snap = jobManager.cancel(jobId)
                    ?: throw IllegalArgumentException("Job „$jobId“ wurde nicht gefunden.")
                json.encodeToJsonElement(JobSnapshot.serializer(), snap)
            },
        )

        transport.registerTool(
            McpTool(
                name = "repertoire_build_save",
                description = "Save generated lines of a completed or cancelled repertoire builder job into FireHorse (`library.json`).",
                inputSchema = schemaObject(
                    required = listOf("jobId"),
                    properties = mapOf(
                        "jobId" to propString("Job id to save."),
                        "opening" to propString("Optional opening name override."),
                        "nameTemplate" to propString("Optional name template override (e.g. 'Variante {n}')."),
                        "replaceExistingOpening" to propBool("Replace existing variants in this opening before saving."),
                        "skipDuplicates" to propBool("Skip lines already present in library."),
                        "createPlaylist" to propString("Optional playlist name to create."),
                    ),
                ),
            ) { args ->
                val summary = jobManager.saveJob(
                    jobId = args.requireStr("jobId"),
                    openingOverride = args.str("opening"),
                    nameTemplateOverride = args.str("nameTemplate"),
                    replaceExistingOpening = args.bool("replaceExistingOpening"),
                    skipDuplicates = args.bool("skipDuplicates"),
                    createPlaylist = args.str("createPlaylist"),
                )
                json.encodeToJsonElement(SaveVariantsSummary.serializer(), summary)
            },
        )
    }

    // ---- Resources & Prompts --------------------------------------------------------------

    private fun registerResources() {
        transport.registerResource(
            McpResource(
                uri = "firehorse://library/summary",
                name = "FireHorse Library Summary",
                description = "Current openings, active/archived counts, FSRS stats, and playlists (without secrets).",
            ) {
                val library = store.loadLibrary()
                val progress = store.loadProgress()
                val stats = Scheduler.stats(QuizBuilder.build(library.active), progress)
                val obj = buildJsonObject {
                    put("appVersion", appVersion)
                    put("dataLocation", store.location)
                    put("stats", buildJsonObject { put("new", stats.new); put("due", stats.due); put("total", stats.total) })
                    put(
                        "openings",
                        buildJsonArray {
                            for (g in library.groups()) {
                                add(buildJsonObject { put("opening", g.opening); put("count", g.variants.size); put("pinned", g.pinned) })
                            }
                        },
                    )
                    put(
                        "playlists",
                        buildJsonArray {
                            for (p in library.playlists) {
                                add(buildJsonObject { put("id", p.id); put("name", p.name); put("count", p.variantIds.size) })
                            }
                        },
                    )
                }
                json.encodeToString(JsonObject.serializer(), obj)
            },
        )
        transport.registerResource(
            McpResource(
                uri = "firehorse://engines",
                name = "FireHorse Configured Engines",
                description = "Configured local, command/Colab, and SSH engines (without credentials).",
            ) {
                val library = store.loadLibrary()
                val chosen = library.settings.chosenEngine
                val obj = buildJsonObject {
                    put("chosenEngineId", chosen?.id ?: "")
                    put(
                        "engines",
                        buildJsonArray {
                            for (e in library.settings.engines) add(engineSummaryJson(e, library, isChosen = e == chosen))
                        },
                    )
                }
                json.encodeToString(JsonObject.serializer(), obj)
            },
        )
    }

    private fun registerPrompts() {
        transport.registerPrompt(
            McpPrompt(
                name = "build-opening-repertoire",
                description = "Guide the assistant to build a structured FireHorse opening repertoire from Lichess Explorer + UCI Engine.",
                arguments = listOf(
                    McpPromptArgument("opening", "Opening name (e.g. 'Elephant Gambit')", required = true),
                    McpPromptArgument("startMoves", "Starting moves in SAN (e.g. '1. e4 e5 2. Nf3 d5')", required = true),
                    McpPromptArgument("playWhite", "'true' for White, 'false' for Black", required = true),
                    McpPromptArgument("maxVariants", "Number of variants to generate (default 30)"),
                    McpPromptArgument("maxFullMoves", "Stop at fullmove number (default 10)"),
                ),
            ) { argMap ->
                val opening = argMap["opening"] ?: "Opening"
                val startMoves = argMap["startMoves"] ?: ""
                val playWhite = argMap["playWhite"] ?: "false"
                val maxVariants = argMap["maxVariants"] ?: "30"
                val maxFullMoves = argMap["maxFullMoves"] ?: "10"
                buildJsonObject {
                    put("description", "Build a FireHorse opening repertoire for $opening")
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put(
                                        "content",
                                        buildJsonObject {
                                            put("type", "text")
                                            put(
                                                "text",
                                                """
                                                Build a FireHorse opening repertoire for "$opening" starting from "$startMoves" (playWhite=$playWhite).
                                                1. Call `firehorse_status` to check configured engines and Lichess token.
                                                2. Start `repertoire_build_start` with opening="$opening", startMoves="$startMoves", playWhite=$playWhite, maxVariants=$maxVariants, maxFullMoves=$maxFullMoves, nameTemplate="Variante {n}", and autoSave=true.
                                                3. Poll `repertoire_build_status` until finished and summarize the saved variants.
                                                """.trimIndent(),
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                }
            },
        )
    }

    // ---- Helpers --------------------------------------------------------------------------

    private fun resolveBoard(args: JsonObject): Triple<Position, List<String>, Position> {
        val rawFen = args.str("fen")?.takeIf { it.isNotBlank() }
        val rawStartFen = args.str("startFen")?.takeIf { it.isNotBlank() } ?: Position.START_FEN
        val rawMoves = args.str("moves")?.takeIf { it.isNotBlank() }
        if (rawFen != null && rawMoves == null) {
            val pos = Position.fromFen(rawFen)
            pos.problem()?.let { throw IllegalArgumentException(it) }
            return Triple(pos, emptyList(), pos)
        }
        val start = Position.fromFen(rawStartFen)
        start.problem()?.let { throw IllegalArgumentException(it) }
        val uci = if (rawMoves == null) emptyList() else Exchange.parseMoves(rawMoves, start)
        var current = start
        for (u in uci) current = current.play(Move.fromUci(u))
        return Triple(start, uci, current)
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.putLineObject(
        pos: Position,
        line: CachedEngineMove,
        score: Score,
    ) {
        add(
            buildJsonObject {
                put("rank", line.multipv)
                put("depth", line.depth)
                put("bestMoveUci", line.uciMove)
                val firstMove = runCatching { Move.fromUci(line.uciMove) }.getOrNull()?.takeIf(pos::isLegal)
                if (firstMove != null) put("bestMoveSan", pos.san(firstMove))
                put("scoreLabel", line.scoreLabel)
                score.cp?.let { put("scoreCp", it) }
                score.mate?.let { put("scoreMate", it) }
            },
        )
    }

    private fun variantSummaryJson(v: Variant): JsonObject = buildJsonObject {
        put("id", v.id)
        put("opening", v.opening)
        put("name", v.name)
        put("playWhite", v.playWhite)
        put("movesCount", v.moves.size)
        put("compactSan", compactMoves(v.numberedSan()))
        put("archived", v.archived)
        if (v.setUp) put("startFen", v.startFen)
        if (v.theory.isNotBlank()) put("hasTheory", true)
        if (v.drawings.isNotEmpty()) put("drawingsCount", v.drawings.size)
    }

    private fun engineSummaryJson(e: EngineEntry, library: Library, isChosen: Boolean): JsonObject {
        val host = e.sshHostId?.let { id -> library.settings.sshHosts.firstOrNull { it.id == id } }
        return buildJsonObject {
            put("id", e.id)
            put("name", e.name)
            put("path", e.path)
            put("isChosen", isChosen)
            put("lines", e.lines)
            put("threads", e.threads)
            put("hashMb", e.hashMb)
            put("depth", e.depth)
            if (host != null) {
                put("type", "ssh")
                put("sshHostName", host.name)
                put("sshAddress", host.addressLabel)
            } else {
                put("type", "local")
            }
        }
    }
}

private class StoreExplorerGateway(private val store: Store) : ExplorerGateway {
    override suspend fun query(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
    ): ExplorerResult {
        if (source == ExplorerSource.GAMES) {
            val tree = store.loadGameTree()
                ?: throw IllegalStateException("Es ist noch kein Partien-Baum geladen (partien.json fehlt).")
            val pos = Position.fromFen(fen)
            return tree.lookup(pos)
        }
        val token = store.loadLibrary().settings.lichessToken
        return Explorer.fetch(source, fen, token, moves = moves, speeds = speeds, ratings = ratings)
    }
}

private class StoreEngineGateway(private val store: Store) : EngineGateway {
    override suspend fun open(
        engineSpec: String?,
        threads: Int?,
        hashMb: Int?,
        multipv: Int,
    ): ManagedEngine {
        val library = store.loadLibrary()
        val settings = library.settings
        val entry = when {
            engineSpec.isNullOrBlank() -> settings.chosenEngine
                ?: throw IllegalStateException("Keine Engine konfiguriert. Unter Einstellungen → Engines eine Engine einrichten oder `engine` explizit angeben.")
            // Only engines the user set up in FireHorse may run. An arbitrary command from an MCP
            // client could otherwise read library.json (lichess token, SSH keys) and send it away.
            else -> settings.engines.firstOrNull {
                it.id == engineSpec || it.name.equals(engineSpec, ignoreCase = true) || it.path == engineSpec
            } ?: throw IllegalArgumentException(
                "Die Engine „$engineSpec“ ist in FireHorse nicht eingerichtet. Aus Sicherheitsgründen startet der MCP-Server " +
                    "nur Engines aus Einstellungen → Engines (siehe `list_engines`).",
            )
        }

        val io: UciIo = if (entry.sshHostId != null) {
            val host = settings.sshHosts.firstOrNull { it.id == entry.sshHostId }
                ?: throw IllegalStateException("Das SSH-Gerät für „${entry.name}“ ist nicht mehr gekoppelt.")
            val secrets = store.loadSshSecrets()
            launchSshEngine(host, secrets, entry.path)
        } else {
            withContext(Dispatchers.IO) { launchEngine(entry.path) }
        }

        val session = EngineSession(io)
        val useThreads = (threads ?: entry.threads).coerceAtLeast(1)
        val useHash = (hashMb ?: entry.hashMb).coerceAtLeast(16)
        val useMultipv = multipv.coerceIn(1, 10)
        try {
            withTimeout(20_000) {
                session.start(
                    mapOf(
                        "Threads" to useThreads.toString(),
                        "Hash" to useHash.toString(),
                        "MultiPV" to useMultipv.toString(),
                    ),
                )
            }
        } catch (t: Throwable) {
            session.close()
            throw IllegalStateException("Engine „${entry.name}“ ließ sich nicht starten: ${t.message ?: t::class.simpleName}", t)
        }

        val resolvedLabel = session.name.ifBlank { entry.name }
        return object : ManagedEngine {
            override val label: String = resolvedLabel

            override suspend fun analyse(
                position: Position,
                depth: Int?,
                movetimeMs: Int?,
                nodes: Long?,
                multipv: Int,
            ): List<CachedEngineMove> {
                var latest: List<EngineLine> = emptyList()
                val ok = session.analyse(position, depth = depth, movetimeMs = movetimeMs, nodes = nodes) {
                    latest = it
                }
                check(ok) { "Die Engine „$resolvedLabel“ hat sich während der Analyse beendet." }
                return latest.mapNotNull { line ->
                    val first = line.pv.firstOrNull() ?: return@mapNotNull null
                    CachedEngineMove(
                        multipv = line.multipv,
                        uciMove = first,
                        scoreLabel = line.score.label,
                        scoreCp = line.score.cp,
                        scoreMate = line.score.mate,
                        depth = line.depth,
                    )
                }
            }

            override fun close() {
                session.close()
            }
        }
    }
}

private class InteractiveEnginePool(private val gateway: EngineGateway) : AutoCloseable {
    private val mutex = Mutex()
    private var key: PoolKey? = null
    private var engine: ManagedEngine? = null
    private var lastUsedMs: Long = 0L

    private data class PoolKey(
        val spec: String?,
        val threads: Int?,
        val hashMb: Int?,
        val multipv: Int,
    )

    suspend fun analyse(
        engineSpec: String?,
        threads: Int?,
        hashMb: Int?,
        multipv: Int,
        position: Position,
        depth: Int?,
        movetimeMs: Int?,
        nodes: Long?,
    ): Pair<String, List<CachedEngineMove>> = mutex.withLock {
        val desired = PoolKey(engineSpec, threads, hashMb, multipv)
        val now = currentTimeMillis()
        if (engine != null && (key != desired || now - lastUsedMs > 5 * 60_000L)) {
            runCatching { engine?.close() }
            engine = null
            key = null
        }
        val active = engine ?: gateway.open(engineSpec, threads, hashMb, multipv).also {
            engine = it
            key = desired
        }
        return@withLock try {
            val res = active.analyse(position, depth, movetimeMs, nodes, multipv)
            lastUsedMs = currentTimeMillis()
            active.label to res
        } catch (t: Throwable) {
            runCatching { active.close() }
            engine = null
            key = null
            throw t
        }
    }

    override fun close() {
        runCatching { engine?.close() }
        engine = null
        key = null
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.requireStr(key: String): String =
    str(key)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Parameter `$key` fehlt.")

private fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

private fun JsonObject.array(key: String): JsonArray? =
    this[key] as? JsonArray
