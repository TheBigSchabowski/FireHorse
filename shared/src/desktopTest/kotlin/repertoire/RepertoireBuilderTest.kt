package repertoire

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import repertoire.core.Explorer
import repertoire.core.ExplorerMove
import repertoire.core.ExplorerOpening
import repertoire.core.ExplorerResult
import repertoire.core.ExplorerSource
import repertoire.core.FileStore
import repertoire.core.Position
import repertoire.core.Store
import repertoire.mcp.CachedEngineMove
import repertoire.mcp.EngineGateway
import repertoire.mcp.ExplorerGateway
import repertoire.mcp.ManagedEngine
import repertoire.mcp.RepertoireBuildConfig
import repertoire.mcp.RepertoireJobManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class BuilderMemoryStore : FileStore {
    val files = mutableMapOf<String, String>()
    override val location = "/mem/builder"
    override fun read(name: String): String? = files[name]
    override fun write(name: String, text: String) {
        files[name] = text
    }
}

private class DeterministicExplorerGateway(private val failFirstWith429: Boolean = false) : ExplorerGateway {
    val queries = AtomicInteger(0)
    private var tripped429 = false

    override suspend fun query(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
    ): ExplorerResult {
        if (failFirstWith429 && !tripped429) {
            tripped429 = true
            throw Explorer.RateLimitException("429 simulated")
        }
        queries.incrementAndGet()
        val pos = Position.fromFen(fen)
        val legal = pos.legalMoves().take(4)
        val explorerMoves = legal.mapIndexed { idx, move ->
            val count = when (idx) {
                0 -> 600L
                1 -> 300L
                2 -> 80L
                else -> 20L
            }
            ExplorerMove(uci = move.uci, san = pos.san(move), white = count, draws = 0, black = 0)
        }
        return ExplorerResult(
            white = explorerMoves.sumOf { it.games },
            draws = 0,
            black = 0,
            moves = explorerMoves,
            opening = ExplorerOpening("C40", "Elephant Gambit"),
        )
    }
}

/** Like a real Explorer: plenty of games early, none once the line leaves known theory. */
private class ShallowExplorerGateway(private val lastBookFullmove: Int) : ExplorerGateway {
    override suspend fun query(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
    ): ExplorerResult {
        val pos = Position.fromFen(fen)
        if (pos.fullmoveNumber > lastBookFullmove) return ExplorerResult(white = 0, draws = 0, black = 0, moves = emptyList())
        val explorerMoves = pos.legalMoves().take(3).mapIndexed { idx, move ->
            ExplorerMove(uci = move.uci, san = pos.san(move), white = listOf(700L, 200L, 100L)[idx], draws = 0, black = 0)
        }
        return ExplorerResult(white = explorerMoves.sumOf { it.games }, draws = 0, black = 0, moves = explorerMoves)
    }
}

private class DeterministicEngineGateway : EngineGateway {
    val analyses = AtomicInteger(0)

    override suspend fun open(engineSpec: String?, threads: Int?, hashMb: Int?, multipv: Int): ManagedEngine {
        return object : ManagedEngine {
            override val label = "DeterministicStockfish"
            override suspend fun analyse(
                position: Position,
                depth: Int?,
                movetimeMs: Int?,
                nodes: Long?,
                multipv: Int,
            ): List<CachedEngineMove> {
                analyses.incrementAndGet()
                val move = position.legalMoves().first()
                return listOf(
                    CachedEngineMove(
                        multipv = 1,
                        uciMove = move.uci,
                        scoreLabel = "+0,15",
                        scoreCp = 15,
                        depth = depth ?: 16,
                    ),
                )
            }

            override fun close() = Unit
        }
    }
}

class RepertoireBuilderTest {
    @Test
    fun buildsElephantRepertoireWithTopMovesEverySecondDeviationAndAutoSave() = runBlocking {
        val store = Store(BuilderMemoryStore())
        val explorer = DeterministicExplorerGateway(failFirstWith429 = false)
        val engine = DeterministicEngineGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = RepertoireJobManager(store, Mutex(), explorer, engine, scope)

        try {
            val started = manager.start(
                RepertoireBuildConfig(
                    opening = "Elephant Gambit",
                    nameTemplate = "Variante {n}",
                    startMoves = "1. e4 e5 2. Nf3 d5",
                    playWhite = false,
                    maxFullMoves = 6,
                    maxVariants = 6,
                    rootTopMoves = 3,
                    branchEveryNthOpponentMove = 2,
                    deviationMoves = 2,
                    branchPhaseOffset = 0,
                    minGames = 10,
                    minSharePercent = 1.0,
                    requestDelayMs = 0,
                    depth = 12,
                    autoSave = true,
                    createPlaylist = "Elephant Playlist",
                ),
            )

            var snap = manager.status(started.jobId)!!
            repeat(100) {
                if (snap.status != "running") return@repeat
                delay(25)
                snap = manager.status(started.jobId)!!
            }

            assertEquals("completed", snap.status, "Job error: ${snap.error}")
            assertEquals(6, snap.variantsGenerated)
            assertEquals(
                listOf("Variante 1", "Variante 2", "Variante 3", "Variante 4", "Variante 5", "Variante 6"),
                snap.lines.map { it.name },
            )
            // Within one first opponent move, higher reach probability lines come first (best-first queue).
            val startPly = 4
            for ((_, group) in snap.lines.groupBy { it.uciMoves[startPly] }) {
                for (i in 0 until group.size - 1) {
                    assertTrue(group[i].reachProbability >= group[i + 1].reachProbability - 1e-9)
                }
            }
            // Balancing: each of the 3 root moves gets at least one variant.
            assertEquals(3, snap.lines.map { it.uciMoves[startPly] }.toSet().size, snap.lines.joinToString("\n") { it.compactSan + " p=" + it.reachProbability })

            val savedLib = store.loadLibrary()
            assertEquals(6, savedLib.variants.size)
            assertTrue(savedLib.variants.all { it.opening == "Elephant Gambit" && !it.playWhite })
            assertEquals(1, savedLib.playlists.size)
            assertEquals("Elephant Playlist", savedLib.playlists.single().name)

            // Running a second time reuses the persisted disk cache (0 new Explorer/Engine calls).
            val prevQueries = explorer.queries.get()
            val prevAnalyses = engine.analyses.get()
            val second = manager.start(
                RepertoireBuildConfig(
                    opening = "Elephant Gambit",
                    nameTemplate = "Variante {n}",
                    startMoves = "1. e4 e5 2. Nf3 d5",
                    playWhite = false,
                    maxFullMoves = 6,
                    maxVariants = 6,
                    rootTopMoves = 3,
                    branchEveryNthOpponentMove = 2,
                    deviationMoves = 2,
                    branchPhaseOffset = 0,
                    minGames = 10,
                    minSharePercent = 1.0,
                    requestDelayMs = 0,
                    depth = 12,
                    autoSave = true,
                    skipDuplicates = true,
                ),
            )
            var snap2 = manager.status(second.jobId)!!
            repeat(100) {
                if (snap2.status != "running") return@repeat
                delay(20)
                snap2 = manager.status(second.jobId)!!
            }
            assertEquals("completed", snap2.status)
            assertEquals(prevQueries, explorer.queries.get(), "Explorer cache should have answered all queries")
            assertEquals(prevAnalyses, engine.analyses.get(), "Engine cache should have answered all analyses")
            assertEquals(6, store.loadLibrary().variants.size, "skipDuplicates should avoid adding duplicates")
        } finally {
            manager.closeAll()
            scope.cancel()
        }
    }

    @Test
    fun linesOutOfBookAreContinuedByTheEngineUpToMaxFullMoves() = runBlocking {
        val store = Store(BuilderMemoryStore())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = RepertoireJobManager(store, Mutex(), ShallowExplorerGateway(lastBookFullmove = 4), DeterministicEngineGateway(), scope)
        try {
            val started = manager.start(
                RepertoireBuildConfig(
                    opening = "Elephant Gambit",
                    startMoves = "1. e4 e5 2. Nf3 d5",
                    playWhite = false,
                    maxFullMoves = 8,
                    maxVariants = 3,
                    rootTopMoves = 3,
                    minGames = 10,
                    requestDelayMs = 0,
                    depth = 10,
                    autoSave = false,
                ),
            )
            var snap = manager.status(started.jobId)!!
            repeat(200) {
                if (snap.status != "running") return@repeat
                delay(25)
                snap = manager.status(started.jobId)!!
            }
            assertEquals("completed", snap.status, "Job error: ${snap.error}")
            assertEquals(3, snap.variantsGenerated)
            // Every line runs through Black's 8th move (16 plies), although the Explorer stops after move 4.
            assertTrue(snap.lines.all { it.uciMoves.size == 16 }, snap.lines.joinToString { it.compactSan })

            // With the fallback switched off, lines end where the Explorer data ends (old behaviour).
            val legacy = manager.start(
                RepertoireBuildConfig(
                    opening = "Elephant Gambit",
                    startMoves = "1. e4 e5 2. Nf3 d5",
                    playWhite = false,
                    maxFullMoves = 8,
                    maxVariants = 3,
                    rootTopMoves = 3,
                    minGames = 10,
                    requestDelayMs = 0,
                    depth = 10,
                    autoSave = false,
                    engineFallbackOutOfBook = false,
                ),
            )
            var legacySnap = manager.status(legacy.jobId)!!
            repeat(200) {
                if (legacySnap.status != "running") return@repeat
                delay(25)
                legacySnap = manager.status(legacy.jobId)!!
            }
            assertEquals("completed", legacySnap.status, "Job error: ${legacySnap.error}")
            assertTrue(legacySnap.lines.all { it.uciMoves.size < 16 })
        } finally {
            manager.closeAll()
            scope.cancel()
        }
    }

    @Test
    fun rateLimitRetriesAndSucceeds() = runBlocking {
        val store = Store(BuilderMemoryStore())
        val explorer = DeterministicExplorerGateway(failFirstWith429 = true)
        val engine = DeterministicEngineGateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = RepertoireJobManager(store, Mutex(), explorer, engine, scope)

        try {
            val started = manager.start(
                RepertoireBuildConfig(
                    opening = "Elephant Gambit",
                    startMoves = "1. e4 e5 2. Nf3 d5",
                    playWhite = false,
                    maxFullMoves = 3,
                    maxVariants = 1,
                    minGames = 10,
                    requestDelayMs = 0,
                    depth = 10,
                    autoSave = false,
                ),
            )
            var snap = manager.status(started.jobId)!!
            repeat(200) {
                if (snap.status != "running") return@repeat
                delay(50)
                snap = manager.status(started.jobId)!!
            }
            assertEquals("completed", snap.status, "Job error: ${snap.error}")
            assertEquals(1, snap.variantsGenerated)
        } finally {
            manager.closeAll()
            scope.cancel()
        }
    }
}
