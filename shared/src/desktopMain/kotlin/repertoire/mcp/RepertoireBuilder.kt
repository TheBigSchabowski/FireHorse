package repertoire.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import repertoire.core.Exchange
import repertoire.core.Explorer
import repertoire.core.ExplorerResult
import repertoire.core.ExplorerSource
import repertoire.core.Library
import repertoire.core.Move
import repertoire.core.Position
import repertoire.core.SavedPlaylist
import repertoire.core.Score
import repertoire.core.Store
import repertoire.core.Variant
import repertoire.core.compactMoves
import repertoire.core.currentTimeMillis
import repertoire.core.newId
import repertoire.core.numberedSan
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

@Serializable
data class RepertoireBuildConfig(
    val opening: String,
    val nameTemplate: String = "Variante {n}",
    val startMoves: String = "",
    val startFen: String = Position.START_FEN,
    val playWhite: Boolean,
    val maxFullMoves: Int = 10,
    val maxPlies: Int? = null,
    val maxVariants: Int = 30,
    val source: String = "lichess",
    val speeds: List<String> = Explorer.DEFAULT_SPEEDS,
    val ratings: List<Int> = Explorer.DEFAULT_RATINGS,
    val rootTopMoves: Int = 1,
    val branchEveryNthOpponentMove: Int = 1,
    val deviationMoves: Int = 1,
    val branchPhaseOffset: Int = 0,
    val minGames: Long = 20,
    val minSharePercent: Double = 2.0,
    val requestDelayMs: Long = 350,
    val engine: String? = null,
    val depth: Int? = null,
    val movetimeMs: Int? = null,
    val nodes: Long? = null,
    val multipv: Int = 1,
    val rank: Int = 1,
    val threads: Int? = null,
    val hashMb: Int? = null,
    val autoSave: Boolean = true,
    val replaceExistingOpening: Boolean = false,
    val skipDuplicates: Boolean = true,
    val includeTheory: Boolean = false,
    val createPlaylist: String? = null,
)

@Serializable
data class GeneratedLine(
    val index: Int,
    val name: String,
    val uciMoves: List<String>,
    val compactSan: String,
    val reachProbability: Double,
    val finalScore: String,
    val eco: String = "",
    val theory: String = "",
)

@Serializable
data class JobSnapshot(
    val jobId: String,
    val status: String,
    val config: RepertoireBuildConfig,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val elapsedSeconds: Double,
    val variantsGenerated: Int,
    val maxVariants: Int,
    val explorerRequests: Int,
    val explorerCacheHits: Int,
    val engineAnalyses: Int,
    val engineCacheHits: Int,
    val pendingBranches: Int,
    val currentLine: String = "",
    val error: String? = null,
    val savedVariantIds: List<String> = emptyList(),
    val lines: List<GeneratedLine> = emptyList(),
)

@Serializable
data class SaveVariantsSummary(
    val added: Int,
    val skippedDuplicates: Int,
    val removedOld: Int,
    val savedIds: List<String>,
    val playlistId: String? = null,
)

@Serializable
data class CachedEngineMove(
    val multipv: Int,
    val uciMove: String,
    val scoreLabel: String,
    val scoreCp: Int? = null,
    val scoreMate: Int? = null,
    val depth: Int,
)

@Serializable
data class McpDiskCache(
    val explorer: Map<String, ExplorerResult> = emptyMap(),
    val engine: Map<String, List<CachedEngineMove>> = emptyMap(),
)

interface ExplorerGateway {
    suspend fun query(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
    ): ExplorerResult
}

interface ManagedEngine : AutoCloseable {
    val label: String
    suspend fun analyse(
        position: Position,
        depth: Int?,
        movetimeMs: Int?,
        nodes: Long?,
        multipv: Int,
    ): List<CachedEngineMove>
}

interface EngineGateway {
    suspend fun open(
        engineSpec: String?,
        threads: Int?,
        hashMb: Int?,
        multipv: Int,
    ): ManagedEngine
}

private data class BranchNode(
    val position: Position,
    val movesUci: List<String>,
    val opponentTurns: Int,
    val reachProbability: Double,
    val lastScore: String,
    val lastEco: String,
    val annotations: List<String>,
) : Comparable<BranchNode> {
    override fun compareTo(other: BranchNode): Int =
        other.reachProbability.compareTo(reachProbability)
}

/**
 * Shared thread-safe store mutation helper used by both atomic CRUD tools and RepertoireBuilder.
 */
suspend fun saveVariantsToStore(
    store: Store,
    storeMutex: Mutex,
    opening: String,
    playWhite: Boolean,
    startFen: String,
    lines: List<GeneratedLine>,
    replaceExistingOpening: Boolean,
    skipDuplicates: Boolean,
    createPlaylist: String? = null,
): SaveVariantsSummary = storeMutex.withLock {
    val library = store.loadLibrary()
    val progress = store.loadProgress()
    val cleanOpening = opening.trim()
    val removedIds = if (replaceExistingOpening && cleanOpening.isNotBlank()) {
        library.variants.filter { Library.openingOf(it).equals(cleanOpening, ignoreCase = true) }.map { it.id }.toSet()
    } else {
        emptySet()
    }
    var nextVariants = if (removedIds.isEmpty()) {
        library.variants
    } else {
        library.variants.filterNot { it.id in removedIds }
    }
    var added = 0
    var skipped = 0
    val savedIds = mutableListOf<String>()
    val existingLines = nextVariants.map { it.startFen to it.moves }.toMutableSet()

    for (line in lines) {
        if (line.uciMoves.isEmpty()) continue
        val signature = startFen to line.uciMoves
        if (skipDuplicates && signature in existingLines) {
            skipped++
            continue
        }
        val id = newId()
        val variant = Variant(
            id = id,
            opening = cleanOpening,
            name = line.name,
            moves = line.uciMoves,
            playWhite = playWhite,
            theory = line.theory,
            startFen = startFen,
        )
        nextVariants = nextVariants + variant
        existingLines += signature
        savedIds += id
        added++
    }

    var nextPlaylists = if (removedIds.isEmpty()) {
        library.playlists
    } else {
        library.playlists.map { p -> p.copy(variantIds = p.variantIds.filterNot { it in removedIds }) }
    }
    var createdPlaylistId: String? = null
    if (!createPlaylist.isNullOrBlank() && savedIds.isNotEmpty()) {
        val pid = newId()
        nextPlaylists = nextPlaylists + SavedPlaylist(pid, createPlaylist.trim(), savedIds)
        createdPlaylistId = pid
    }

    val nextLibrary = library.copy(
        variants = nextVariants,
        playlists = nextPlaylists,
    )
    store.saveLibrary(nextLibrary)
    if (removedIds.isNotEmpty()) {
        store.saveProgress(progress.copy(cards = progress.cards - removedIds))
    }
    SaveVariantsSummary(
        added = added,
        skippedDuplicates = skipped,
        removedOld = removedIds.size,
        savedIds = savedIds,
        playlistId = createdPlaylistId,
    )
}

internal fun parseExplorerSource(name: String): ExplorerSource = when (name.trim().lowercase()) {
    "lichess" -> ExplorerSource.LICHESS
    "masters", "meister" -> ExplorerSource.MASTERS
    "games", "partien" -> ExplorerSource.GAMES
    else -> throw IllegalArgumentException("Unbekannte Explorer-Quelle „$name“. Erlaubt: lichess, masters, games.")
}

internal fun formatVariantName(template: String, index: Int, eco: String, compactSan: String): String {
    val cleanTemplate = template.ifBlank { "Variante {n}" }
    return cleanTemplate
        .replace("{n}", index.toString())
        .replace("{eco}", eco)
        .replace("{line}", compactSan)
        .trim()
        .ifBlank { "Variante $index" }
}

internal fun scoreFromCached(c: CachedEngineMove): Score = Score(cp = c.scoreCp, mate = c.scoreMate)

/**
 * Best-first repertoire tree builder combining Explorer popularity on opponent turns with UCI
 * engine responses on our turns, with persistent disk caching and Lichess 429 exponential backoff.
 */
class RepertoireJobManager(
    private val store: Store,
    private val storeMutex: Mutex,
    private val explorerGateway: ExplorerGateway,
    private val engineGateway: EngineGateway,
    private val scope: CoroutineScope,
    private val clock: () -> Long = ::currentTimeMillis,
) {
    private val cacheJson = Json { ignoreUnknownKeys = true; prettyPrint = false; encodeDefaults = true }
    private val jobJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val cacheMutex = Mutex()
    private val jobs = ConcurrentHashMap<String, ManagedJob>()

    private var loadedCache: McpDiskCache? = null

    private class ManagedJob(
        val jobId: String,
        val config: RepertoireBuildConfig,
        val startedAtMs: Long,
    ) {
        @Volatile var status: String = "running"
        @Volatile var finishedAtMs: Long? = null
        @Volatile var explorerRequests: Int = 0
        @Volatile var explorerCacheHits: Int = 0
        @Volatile var engineAnalyses: Int = 0
        @Volatile var engineCacheHits: Int = 0
        @Volatile var pendingBranches: Int = 0
        @Volatile var currentLine: String = ""
        @Volatile var error: String? = null
        @Volatile var savedVariantIds: List<String> = emptyList()
        val lines = mutableListOf<GeneratedLine>()
        var coroutineJob: Job? = null

        @Synchronized
        fun snapshot(nowMs: Long): JobSnapshot {
            val end = finishedAtMs ?: nowMs
            val elapsed = ((end - startedAtMs).coerceAtLeast(0L)) / 1000.0
            return JobSnapshot(
                jobId = jobId,
                status = status,
                config = config,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
                elapsedSeconds = elapsed,
                variantsGenerated = lines.size,
                maxVariants = config.maxVariants.coerceIn(1, 500),
                explorerRequests = explorerRequests,
                explorerCacheHits = explorerCacheHits,
                engineAnalyses = engineAnalyses,
                engineCacheHits = engineCacheHits,
                pendingBranches = pendingBranches,
                currentLine = currentLine,
                error = error,
                savedVariantIds = savedVariantIds,
                lines = lines.toList(),
            )
        }

        @Synchronized
        fun addLine(line: GeneratedLine) {
            lines += line
        }
    }

    fun start(rawConfig: RepertoireBuildConfig): JobSnapshot {
        require(rawConfig.opening.isNotBlank()) { "opening darf nicht leer sein." }
        val config = rawConfig.copy(
            maxVariants = rawConfig.maxVariants.coerceIn(1, 500),
            maxFullMoves = rawConfig.maxFullMoves.coerceIn(1, 60),
            rootTopMoves = rawConfig.rootTopMoves.coerceIn(1, 30),
            branchEveryNthOpponentMove = rawConfig.branchEveryNthOpponentMove.coerceIn(1, 20),
            deviationMoves = rawConfig.deviationMoves.coerceIn(1, 15),
            minGames = rawConfig.minGames.coerceAtLeast(0L),
            minSharePercent = rawConfig.minSharePercent.coerceIn(0.0, 100.0),
            rank = rawConfig.rank.coerceIn(1, 10),
            multipv = maxOf(rawConfig.multipv.coerceIn(1, 10), rawConfig.rank.coerceIn(1, 10)),
            depth = if (rawConfig.depth == null && rawConfig.movetimeMs == null && rawConfig.nodes == null) 20 else rawConfig.depth,
        )
        // Validate source and starting position/moves synchronously before launching the job.
        val source = parseExplorerSource(config.source)
        val startPos = Position.fromFen(config.startFen)
        startPos.problem()?.let { throw IllegalArgumentException(it) }
        val startUci = if (config.startMoves.isBlank()) emptyList() else Exchange.parseMoves(config.startMoves, startPos)

        val jobId = "job-" + newId()
        val now = clock()
        val managed = ManagedJob(jobId, config, now)
        jobs[jobId] = managed

        managed.coroutineJob = scope.launch {
            runJob(managed, source, startPos, startUci)
        }
        return managed.snapshot(now)
    }

    fun status(jobId: String): JobSnapshot? {
        jobs[jobId]?.let { return it.snapshot(clock()) }
        val text = store.readText("mcp-job-$jobId.json") ?: return null
        return runCatching { jobJson.decodeFromString(JobSnapshot.serializer(), text) }.getOrNull()
    }

    fun listStatuses(): List<JobSnapshot> {
        val now = clock()
        return jobs.values.map { it.snapshot(now) }.sortedByDescending { it.startedAtMs }
    }

    fun cancel(jobId: String): JobSnapshot? {
        val managed = jobs[jobId] ?: return status(jobId)
        if (managed.status == "running") {
            managed.status = "cancelled"
            managed.finishedAtMs = clock()
            managed.coroutineJob?.cancel()
            persistJob(managed.snapshot(clock()))
        }
        return managed.snapshot(clock())
    }

    suspend fun saveJob(
        jobId: String,
        openingOverride: String? = null,
        nameTemplateOverride: String? = null,
        replaceExistingOpening: Boolean? = null,
        skipDuplicates: Boolean? = null,
        createPlaylist: String? = null,
    ): SaveVariantsSummary {
        val snap = status(jobId) ?: throw IllegalArgumentException("Job „$jobId“ wurde nicht gefunden.")
        require(snap.lines.isNotEmpty()) { "Job „$jobId“ hat noch keine fertigen Varianten." }
        val opening = openingOverride?.takeIf { it.isNotBlank() } ?: snap.config.opening
        val template = nameTemplateOverride?.takeIf { it.isNotBlank() } ?: snap.config.nameTemplate
        val renamedLines = snap.lines.mapIndexed { idx, line ->
            line.copy(
                index = idx + 1,
                name = formatVariantName(template, idx + 1, line.eco, line.compactSan),
            )
        }
        val summary = saveVariantsToStore(
            store = store,
            storeMutex = storeMutex,
            opening = opening,
            playWhite = snap.config.playWhite,
            startFen = Position.fromFen(snap.config.startFen).fen,
            lines = renamedLines,
            replaceExistingOpening = replaceExistingOpening ?: snap.config.replaceExistingOpening,
            skipDuplicates = skipDuplicates ?: snap.config.skipDuplicates,
            createPlaylist = createPlaylist ?: snap.config.createPlaylist,
        )
        jobs[jobId]?.let {
            it.savedVariantIds = summary.savedIds
            persistJob(it.snapshot(clock()))
        }
        return summary
    }

    fun closeAll() {
        for (job in jobs.values) {
            if (job.status == "running") {
                job.status = "cancelled"
                job.finishedAtMs = clock()
            }
            job.coroutineJob?.cancel()
        }
    }

    private suspend fun runJob(
        managed: ManagedJob,
        source: ExplorerSource,
        startPos: Position,
        startUci: List<String>,
    ) {
        val config = managed.config
        var engine: ManagedEngine? = null
        var newCacheWrites = 0
        try {
            val cache = loadCache()
            val explorerMem = ConcurrentHashMap(cache.explorer)
            val engineMem = ConcurrentHashMap(cache.engine)

            engine = engineGateway.open(config.engine, config.threads, config.hashMb, config.multipv)
            val engineCacheKeyPrefix = buildString {
                append(engine.label)
                append("|d=").append(config.depth ?: 0)
                append("|t=").append(config.movetimeMs ?: 0)
                append("|n=").append(config.nodes ?: 0)
                append("|mpv=").append(config.multipv)
            }

            var rootPos = startPos
            for (uci in startUci) {
                rootPos = rootPos.play(Move.fromUci(uci))
            }

            val queue = PriorityQueue<BranchNode>()
            queue += BranchNode(
                position = rootPos,
                movesUci = startUci,
                opponentTurns = 0,
                reachProbability = 1.0,
                lastScore = "",
                lastEco = "",
                annotations = emptyList(),
            )

            val visitedStates = mutableSetOf<Pair<String, Int>>()
            val seenLeafLines = mutableSetOf<List<String>>()

            fun isTerminal(pos: Position, movesUci: List<String>): Boolean {
                if (pos.legalMoves().isEmpty()) return true
                config.maxPlies?.let { return movesUci.size >= it }
                return pos.fullmoveNumber > config.maxFullMoves
            }

            fun recordLeaf(node: BranchNode) {
                if (node.movesUci.size <= startUci.size) return
                if (!seenLeafLines.add(node.movesUci)) return
                val index = managed.lines.size + 1
                val compact = compactMoves(Variant("", "", "", node.movesUci, startFen = startPos.fen).numberedSan())
                val name = formatVariantName(config.nameTemplate, index, node.lastEco, compact)
                val theory = if (config.includeTheory) {
                    buildString {
                        if (node.lastEco.isNotBlank()) append("ECO: ").append(node.lastEco)
                        if (node.lastScore.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append("Bewertung: ").append(node.lastScore)
                        }
                        if (node.annotations.isNotEmpty()) {
                            if (isNotEmpty()) append("\n")
                            append(node.annotations.joinToString("\n"))
                        }
                    }
                } else {
                    ""
                }
                managed.addLine(
                    GeneratedLine(
                        index = index,
                        name = name,
                        uciMoves = node.movesUci,
                        compactSan = compact,
                        reachProbability = node.reachProbability,
                        finalScore = node.lastScore,
                        eco = node.lastEco,
                        theory = theory,
                    ),
                )
            }

            while (managed.lines.size < config.maxVariants && queue.isNotEmpty()) {
                coroutineContext.ensureActive()
                val node = queue.poll()
                managed.pendingBranches = queue.size
                managed.currentLine = if (node.movesUci.isEmpty()) {
                    "Startstellung"
                } else {
                    compactMoves(Variant("", "", "", node.movesUci, startFen = startPos.fen).numberedSan())
                }

                if (isTerminal(node.position, node.movesUci)) {
                    recordLeaf(node)
                    continue
                }

                if (!visitedStates.add(node.position.key to node.opponentTurns)) {
                    continue
                }

                val isOurTurn = node.position.whiteToMove == config.playWhite
                if (isOurTurn) {
                    val eKey = "$engineCacheKeyPrefix|${node.position.key}"
                    val cached = engineMem[eKey]
                    val engineMoves = if (cached != null) {
                        managed.engineCacheHits++
                        cached
                    } else {
                        val computed = engine.analyse(
                            position = node.position,
                            depth = config.depth,
                            movetimeMs = config.movetimeMs,
                            nodes = config.nodes,
                            multipv = config.multipv,
                        )
                        managed.engineAnalyses++
                        if (computed.isNotEmpty()) {
                            engineMem[eKey] = computed
                            newCacheWrites++
                        }
                        computed
                    }
                    val chosen = engineMoves.firstOrNull { it.multipv == config.rank }
                        ?: engineMoves.lastOrNull()
                        ?: run {
                            recordLeaf(node)
                            continue
                        }
                    val move = runCatching { Move.fromUci(chosen.uciMove) }.getOrNull()
                        ?.takeIf(node.position::isLegal)
                        ?: run {
                            recordLeaf(node)
                            continue
                        }
                    val nextPos = node.position.play(move)
                    val moveLabel = numberedSan(node.position, move)
                    val note = "$moveLabel (${chosen.scoreLabel}, T${chosen.depth})"
                    queue += BranchNode(
                        position = nextPos,
                        movesUci = node.movesUci + move.uci,
                        opponentTurns = node.opponentTurns,
                        reachProbability = node.reachProbability,
                        lastScore = chosen.scoreLabel,
                        lastEco = node.lastEco,
                        annotations = if (config.includeTheory) node.annotations + note else node.annotations,
                    )
                } else {
                    val turnNum = node.opponentTurns + 1
                    val shouldBranch = config.branchEveryNthOpponentMove <= 1 ||
                        ((turnNum - config.branchPhaseOffset).mod(config.branchEveryNthOpponentMove) == 0)
                    val branchWidth = when {
                        turnNum == 1 && config.rootTopMoves > 1 ->
                            maxOf(config.rootTopMoves, if (shouldBranch) config.deviationMoves else 1)
                        shouldBranch -> config.deviationMoves
                        else -> 1
                    }
                    val askMoves = maxOf(15, branchWidth + 5).coerceAtMost(30)
                    val xKey = "${source.name}|${config.speeds.joinToString(",")}|${config.ratings.joinToString(",")}|$askMoves|${node.position.key}"
                    val cachedRes = explorerMem[xKey]
                    val result = if (cachedRes != null) {
                        managed.explorerCacheHits++
                        cachedRes
                    } else {
                        val fetched = queryWithBackoff(source, node.position.fen, config.speeds, config.ratings, askMoves, config.requestDelayMs)
                        managed.explorerRequests++
                        explorerMem[xKey] = fetched
                        newCacheWrites++
                        fetched
                    }

                    val eco = result.opening?.eco?.takeIf { it.isNotBlank() } ?: node.lastEco
                    val totalGames = result.games.coerceAtLeast(1L)
                    val legalMoves = result.moves.mapNotNull { em ->
                        em.moveIn(node.position)?.let { move -> em to move }
                    }

                    val minGamesHere = if (node.opponentTurns == 0) minOf(config.minGames, 1L) else config.minGames
                    val eligible = legalMoves.filter { (em, _) -> em.games >= minGamesHere }
                    val selected = mutableListOf<Pair<repertoire.core.ExplorerMove, Move>>()
                    for ((idx, pair) in eligible.withIndex()) {
                        if (selected.size >= branchWidth) break
                        val sharePct = pair.first.games * 100.0 / totalGames
                        if (idx == 0 || sharePct >= config.minSharePercent) {
                            selected += pair
                        }
                    }

                    if (selected.isEmpty()) {
                        recordLeaf(node.copy(lastEco = eco))
                    } else {
                        for ((em, move) in selected) {
                            val nextPos = node.position.play(move)
                            val share = (em.games.toDouble() / totalGames).coerceIn(0.0001, 1.0)
                            val nextProb = node.reachProbability * share
                            val moveLabel = numberedSan(node.position, move)
                            val note = "$moveLabel (${Explorer.count(em.games)})"
                            queue += BranchNode(
                                position = nextPos,
                                movesUci = node.movesUci + move.uci,
                                opponentTurns = node.opponentTurns + 1,
                                reachProbability = nextProb,
                                lastScore = node.lastScore,
                                lastEco = eco,
                                annotations = if (config.includeTheory) node.annotations + note else node.annotations,
                            )
                        }
                    }
                }

                managed.pendingBranches = queue.size
                if (newCacheWrites >= 10) {
                    saveCache(McpDiskCache(explorerMem.toMap(), engineMem.toMap()))
                    newCacheWrites = 0
                }
            }

            if (newCacheWrites > 0) {
                saveCache(McpDiskCache(explorerMem.toMap(), engineMem.toMap()))
            }

            if (config.autoSave && managed.lines.isNotEmpty()) {
                val summary = saveVariantsToStore(
                    store = store,
                    storeMutex = storeMutex,
                    opening = config.opening,
                    playWhite = config.playWhite,
                    startFen = startPos.fen,
                    lines = managed.lines.toList(),
                    replaceExistingOpening = config.replaceExistingOpening,
                    skipDuplicates = config.skipDuplicates,
                    createPlaylist = config.createPlaylist,
                )
                managed.savedVariantIds = summary.savedIds
            }
            managed.pendingBranches = 0
            managed.status = "completed"
            managed.finishedAtMs = clock()
        } catch (_: CancellationException) {
            if (managed.status == "running") {
                managed.status = "cancelled"
                managed.finishedAtMs = clock()
            }
        } catch (t: Throwable) {
            managed.status = "failed"
            managed.error = t.message ?: t::class.simpleName ?: "Unbekannter Fehler"
            managed.finishedAtMs = clock()
        } finally {
            runCatching { engine?.close() }
            persistJob(managed.snapshot(clock()))
        }
    }

    private suspend fun queryWithBackoff(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
        delayMs: Long,
    ): ExplorerResult {
        if (source != ExplorerSource.GAMES && delayMs > 0) {
            delay(delayMs)
        }
        val backoffs = longArrayOf(2_000, 4_000, 8_000, 16_000, 30_000, 30_000)
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                return explorerGateway.query(source, fen, speeds, ratings, moves)
            } catch (e: Explorer.RateLimitException) {
                if (attempt >= backoffs.size) throw e
                delay(backoffs[attempt++])
            }
        }
    }

    private suspend fun loadCache(): McpDiskCache = cacheMutex.withLock {
        loadedCache?.let { return it }
        val text = store.readText("mcp-cache.json")?.takeIf { it.isNotBlank() }
        val parsed = if (text != null) {
            runCatching { cacheJson.decodeFromString(McpDiskCache.serializer(), text) }.getOrDefault(McpDiskCache())
        } else {
            McpDiskCache()
        }
        loadedCache = parsed
        parsed
    }

    private suspend fun saveCache(cache: McpDiskCache) = cacheMutex.withLock {
        loadedCache = cache
        store.writeText("mcp-cache.json", cacheJson.encodeToString(McpDiskCache.serializer(), cache))
    }

    private fun persistJob(snapshot: JobSnapshot) {
        runCatching {
            store.writeText("mcp-job-${snapshot.jobId}.json", jobJson.encodeToString(JobSnapshot.serializer(), snapshot))
        }
    }
}
