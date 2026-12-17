package repertoire

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import repertoire.core.EngineEntry
import repertoire.core.ExplorerMove
import repertoire.core.ExplorerOpening
import repertoire.core.ExplorerResult
import repertoire.core.ExplorerSource
import repertoire.core.FileStore
import repertoire.core.GameTree
import repertoire.core.Library
import repertoire.core.Position
import repertoire.core.Settings
import repertoire.core.SshAuth
import repertoire.core.SshCredential
import repertoire.core.SshHost
import repertoire.core.SshSecrets
import repertoire.core.Store
import repertoire.core.TreeGame
import repertoire.mcp.CachedEngineMove
import repertoire.mcp.EngineGateway
import repertoire.mcp.ExplorerGateway
import repertoire.mcp.FireHorseMcpServer
import repertoire.mcp.ManagedEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class McpMemoryStore : FileStore {
    val files = mutableMapOf<String, String>()
    override val location = "/mem/firehorse"
    override fun read(name: String): String? = files[name]
    override fun write(name: String, text: String) {
        files[name] = text
    }
}

private class TestExplorerGateway : ExplorerGateway {
    override suspend fun query(
        source: ExplorerSource,
        fen: String,
        speeds: List<String>,
        ratings: List<Int>,
        moves: Int,
    ): ExplorerResult {
        return ExplorerResult(
            white = 100,
            draws = 50,
            black = 50,
            opening = ExplorerOpening("C40", "Elephant Gambit"),
            moves = listOf(
                ExplorerMove(uci = "e1g1", san = "O-O", white = 60, draws = 20, black = 20, averageRating = 1950),
                ExplorerMove(uci = "f3e5", san = "Nxe5", white = 40, draws = 30, black = 30, averageRating = 1900),
            ),
        )
    }
}

private class TestEngineGateway : EngineGateway {
    var lastNodes: Long? = null
    var lastDepth: Int? = null
    override suspend fun open(engineSpec: String?, threads: Int?, hashMb: Int?, multipv: Int): ManagedEngine {
        return object : ManagedEngine {
            override val label = "FakeGPU-Lc0"
            override suspend fun analyse(
                position: Position,
                depth: Int?,
                movetimeMs: Int?,
                nodes: Long?,
                multipv: Int,
            ): List<CachedEngineMove> {
                lastNodes = nodes
                lastDepth = depth
                val first = position.legalMoves().first()
                return listOf(
                    CachedEngineMove(
                        multipv = 1,
                        uciMove = first.uci,
                        scoreLabel = "+0,42",
                        scoreCp = 42,
                        depth = depth ?: 14,
                    ),
                )
            }

            override fun close() = Unit
        }
    }
}

class McpServerTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun newServer(): Triple<Store, TestEngineGateway, FireHorseMcpServer> {
        val store = Store(McpMemoryStore())
        store.saveLibrary(
            Library(
                settings = Settings(
                    lichessToken = "lip_SUPER_SECRET_TOKEN",
                    engines = listOf(
                        EngineEntry("Stockfish 17", "/usr/local/bin/stockfish", threads = 8, hashMb = 512),
                        EngineEntry("Remote Mac", "/opt/homebrew/bin/stockfish", sshHostId = "mac1"),
                    ),
                    engine = "/usr/local/bin/stockfish",
                    sshHosts = listOf(SshHost("mac1", "Mein Mac", "192.168.1.10", user = "linus", auth = SshAuth.PASSWORD)),
                ),
            ),
        )
        store.saveSshSecrets(SshSecrets(credentials = mapOf("mac1" to SshCredential(password = "secret_pw"))))
        val engineGw = TestEngineGateway()
        return Triple(store, engineGw, FireHorseMcpServer(store, TestExplorerGateway(), engineGw, appVersion = "2.8.1"))
    }

    private suspend fun callTool(server: FireHorseMcpServer, name: String, args: JsonObject = buildJsonObject {}): JsonObject {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject { put("name", name); put("arguments", args) })
        }
        val resp = server.handleRequestForTest(req)!!
        val result = resp["result"]!!.jsonObject
        assertFalse(result["isError"]!!.jsonPrimitive.boolean, "Tool $name failed: $result")
        val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        return json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun stdioProtocolHandlesInitializeToolsResourcesAndPrompts() {
        val (_, _, server) = newServer()
        try {
            val requests = listOf(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}""",
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":2,"method":"ping"}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""",
                """{"jsonrpc":"2.0","id":4,"method":"resources/list"}""",
                """{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"firehorse://engines"}}""",
                """{"jsonrpc":"2.0","id":6,"method":"prompts/list"}""",
                """{"jsonrpc":"2.0","id":7,"method":"prompts/get","params":{"name":"build-opening-repertoire","arguments":{"opening":"Elephant Gambit","startMoves":"1. e4 e5 2. Nf3 d5","playWhite":"false"}}}""",
            ).joinToString("\n") + "\n"

            val out = ByteArrayOutputStream()
            server.runStdio(ByteArrayInputStream(requests.toByteArray(StandardCharsets.UTF_8)), out)
            val lines = out.toString(StandardCharsets.UTF_8).lineSequence().filter { it.isNotBlank() }.toList()
            assertEquals(7, lines.size, "Expected 7 JSON-RPC responses, got: $lines")

            val responses = lines.map { json.parseToJsonElement(it).jsonObject }.associateBy { it["id"]!!.jsonPrimitive.int }
            val initResult = responses[1]!!["result"]!!.jsonObject
            assertEquals("2025-03-26", initResult["protocolVersion"]!!.jsonPrimitive.content)
            assertEquals("2.8.1", initResult["serverInfo"]!!.jsonObject["version"]!!.jsonPrimitive.content)

            val toolNames = responses[3]!!["result"]!!.jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            assertEquals(18, toolNames.size)
            assertTrue("repertoire_build_start" in toolNames)
            assertTrue("engine_analyse" in toolNames)

            val enginesResText = responses[5]!!["result"]!!.jsonObject["contents"]!!.jsonArray
                .first().jsonObject["text"]!!.jsonPrimitive.content
            assertFalse(enginesResText.contains("secret_pw"))
            assertFalse(enginesResText.contains("lip_SUPER_SECRET_TOKEN"))

            val promptMsgs = responses[7]!!["result"]!!.jsonObject["messages"]!!.jsonArray
            assertTrue(promptMsgs.first().toString().contains("Elephant Gambit"))
        } finally {
            server.close()
        }
    }

    @Test
    fun statusNeverLeaksSecretsAndCrudRoundtripWorks() = runBlocking {
        val (_, _, server) = newServer()
        try {
            val status = callTool(server, "firehorse_status")
            assertEquals(true, status["hasLichessToken"]!!.jsonPrimitive.boolean)
            assertFalse(status.toString().contains("lip_SUPER_SECRET_TOKEN"))
            assertFalse(status.toString().contains("secret_pw"))

            val created = callTool(
                server,
                "save_variant",
                buildJsonObject {
                    put("opening", "Elephant Gambit")
                    put("name", "Variante 1")
                    put("moves", "1. e4 e5 2. Nf3 d5 3. exd5 Bd6")
                    put("playWhite", false)
                    put("theory", "Spiele ((Bd6)) aktiv.")
                },
            )
            assertEquals("created", created["status"]!!.jsonPrimitive.content)
            val id1 = created["variant"]!!.jsonObject["id"]!!.jsonPrimitive.content

            val batch = callTool(
                server,
                "batch_save_variants",
                buildJsonObject {
                    put("opening", "Elephant Gambit")
                    put("playWhite", false)
                    put("skipDuplicates", true)
                    put("createPlaylist", "Elephant Top")
                    put(
                        "variants",
                        buildJsonArray {
                            add(buildJsonObject { put("name", "Dup"); put("moves", "1. e4 e5 2. Nf3 d5 3. exd5 Bd6") })
                            add(buildJsonObject { put("name", "Variante 2"); put("moves", "1. e4 e5 2. Nf3 d5 3. Nxe5 Bd6") })
                        },
                    )
                },
            )
            assertEquals(1, batch["added"]!!.jsonPrimitive.int)
            assertEquals(1, batch["skippedDuplicates"]!!.jsonPrimitive.int)
            assertNotNull(batch["playlistId"])

            val listed = callTool(server, "list_variants", buildJsonObject { put("query", "schwarz 2...d5") })
            assertEquals(2, listed["totalMatching"]!!.jsonPrimitive.int)

            val got = callTool(server, "get_variant", buildJsonObject { put("id", id1) })
            assertTrue(got["pgn"]!!.jsonPrimitive.content.contains("Elephant Gambit"))
            assertEquals("Spiele ((Bd6)) aktiv.", got["theory"]!!.jsonPrimitive.content)

            callTool(server, "manage_notes", buildJsonObject { put("action", "set"); put("opening", "Elephant Gambit"); put("text", "Gambit Idee") })
            val notes = callTool(server, "manage_notes", buildJsonObject { put("action", "get"); put("opening", "Elephant Gambit") })
            assertEquals("Gambit Idee", notes["text"]!!.jsonPrimitive.content)

            val archived = callTool(server, "archive_variants", buildJsonObject { put("archived", true); put("ids", buildJsonArray { add(JsonPrimitive(id1)) }) })
            assertEquals(1, archived["updatedCount"]!!.jsonPrimitive.int)

            val exported = callTool(server, "export_library", buildJsonObject { put("format", "json"); put("includeArchived", true) })
            assertEquals(2, exported["count"]!!.jsonPrimitive.int)

            val deleted = callTool(server, "delete_variants", buildJsonObject { put("opening", "Elephant Gambit") })
            assertEquals(2, deleted["deletedCount"]!!.jsonPrimitive.int)
        } finally {
            server.close()
        }
    }

    @Test
    fun positionExplorerAndEngineAnalyseToolsWork() = runBlocking {
        val (store, engineGw, server) = newServer()
        try {
            val pos = callTool(server, "position_info", buildJsonObject { put("moves", "1. e4 e5 2. Nf3 d5") })
            assertEquals(true, pos["whiteToMove"]!!.jsonPrimitive.boolean)
            assertEquals(3, pos["fullmoveNumber"]!!.jsonPrimitive.int)
            assertTrue(pos["legalMoves"]!!.jsonArray.isNotEmpty())

            val exp = callTool(server, "explorer_query", buildJsonObject { put("source", "lichess"); put("moves", "1. e4 e5 2. Nf3 d5") })
            assertEquals(200, exp["games"]!!.jsonPrimitive.int)
            assertEquals("C40", exp["eco"]!!.jsonPrimitive.content)

            // Also test local GameTree source ("games") via default StoreExplorerGateway.
            val tree = GameTree().apply { add(TreeGame(white = "a", black = "b", result = "1-0"), listOf("e4", "e5", "Nf3", "d5")) }
            store.saveGameTree(tree)
            val localServer = FireHorseMcpServer(store, null, engineGw)
            val gamesExp = callTool(localServer, "explorer_query", buildJsonObject { put("source", "games"); put("moves", "1. e4 e5") })
            assertEquals(1, gamesExp["games"]!!.jsonPrimitive.int)
            localServer.close()

            val analysis = callTool(
                server,
                "engine_analyse",
                buildJsonObject {
                    put("moves", "1. e4 e5 2. Nf3 d5")
                    put("nodes", 50000)
                    put("multipv", 1)
                },
            )
            assertEquals("FakeGPU-Lc0", analysis["engine"]!!.jsonPrimitive.content)
            assertEquals(50000L, engineGw.lastNodes)
            assertEquals(null, engineGw.lastDepth)
            assertEquals(1, analysis["lines"]!!.jsonArray.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun unknownEngineCommandsAreRefusedSoNothingCanReadTheToken() = runBlocking {
        val (store, _, _) = newServer()
        // The real gateway, as in the shipped app: it must not run a command an MCP client made up.
        val server = FireHorseMcpServer(store, TestExplorerGateway(), null)
        val marker = java.io.File.createTempFile("firehorse-mcp", ".marker").apply { delete() }
        try {
            for (tool in listOf("engine_analyse", "repertoire_build_start")) {
                val req = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 7)
                    put("method", "tools/call")
                    put(
                        "params",
                        buildJsonObject {
                            put("name", tool)
                            put(
                                "arguments",
                                buildJsonObject {
                                    put("moves", "1. e4 e5")
                                    put("opening", "Test")
                                    put("playWhite", false)
                                    put("engine", "touch ${marker.absolutePath}")
                                    put("depth", 1)
                                },
                            )
                        },
                    )
                }
                val result = server.handleRequestForTest(req)!!["result"]!!.jsonObject
                if (tool == "engine_analyse") {
                    assertTrue(result["isError"]!!.jsonPrimitive.boolean, "engine_analyse must refuse: $result")
                    assertTrue(result.toString().contains("nicht eingerichtet"))
                } else {
                    // The job starts asynchronously and has to fail without starting the command.
                    val jobId = json.parseToJsonElement(
                        result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content,
                    ).jsonObject["jobId"]!!.jsonPrimitive.content
                    var status = ""
                    repeat(100) {
                        status = callTool(server, "repertoire_build_status", buildJsonObject { put("jobId", jobId) })["status"]!!.jsonPrimitive.content
                        if (status != "running") return@repeat
                        kotlinx.coroutines.delay(20)
                    }
                    assertEquals("failed", status)
                }
            }
            Thread.sleep(200)
            assertFalse(marker.exists(), "An unknown engine command was executed")
        } finally {
            marker.delete()
            server.close()
        }
    }

    @Test
    fun builderFilesNeverContainTheToken() = runBlocking {
        val memory = McpMemoryStore()
        val store = Store(memory)
        store.saveLibrary(Library(settings = Settings(lichessToken = "lip_SUPER_SECRET_TOKEN")))
        val server = FireHorseMcpServer(store, TestExplorerGateway(), TestEngineGateway())
        try {
            val started = callTool(
                server,
                "repertoire_build_start",
                buildJsonObject {
                    put("opening", "Elephant Gambit")
                    put("startMoves", "1. e4 e5 2. Nf3 d5")
                    put("playWhite", false)
                    put("maxFullMoves", 5)
                    put("maxVariants", 2)
                    put("requestDelayMs", 0)
                    put("includeTheory", true)
                },
            )
            val jobId = started["jobId"]!!.jsonPrimitive.content
            var snap = started
            repeat(200) {
                snap = callTool(server, "repertoire_build_status", buildJsonObject { put("jobId", jobId) })
                if (snap["status"]!!.jsonPrimitive.content != "running") return@repeat
                kotlinx.coroutines.delay(20)
            }
            assertEquals("completed", snap["status"]!!.jsonPrimitive.content, snap.toString())
            assertFalse(snap.toString().contains("lip_SUPER_SECRET_TOKEN"))
            for ((name, text) in memory.files) {
                if (name == "library.json") continue
                assertFalse(text.contains("lip_SUPER_SECRET_TOKEN"), "$name contains the lichess token")
            }
            val exported = callTool(server, "export_library", buildJsonObject { put("format", "json"); put("withProgress", true) })
            assertFalse(exported.toString().contains("lip_SUPER_SECRET_TOKEN"))
        } finally {
            server.close()
        }
    }
}
