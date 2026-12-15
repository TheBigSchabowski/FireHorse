package repertoire

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import repertoire.core.EngineLine
import repertoire.core.EngineSession
import repertoire.core.Position
import repertoire.core.UciIo
import repertoire.core.launchEngine
import repertoire.core.splitCommandLine
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class BudgetFakeEngine : UciIo {
    val sent = mutableListOf<String>()
    val out = Channel<String>(Channel.UNLIMITED)

    override fun send(line: String) {
        sent += line
        when {
            line == "uci" -> {
                out.trySend("id name BudgetLc0")
                out.trySend("uciok")
            }
            line == "isready" -> out.trySend("readyok")
            line.startsWith("go ") -> {
                out.trySend("info depth 8 multipv 1 score cp 25 pv e2e4")
                out.trySend("bestmove e2e4")
            }
        }
    }

    override suspend fun readLine(): String? = out.receiveCatching().getOrNull()

    override fun close() {
        out.close()
    }
}

class EngineCommandTest {
    @Test
    fun splitCommandLineHandlesQuotesSpacesAndEscapes() {
        assertEquals(
            listOf("ssh", "-T", "colab-t4", "/usr/local/bin/lc0-gpu", "--weights=/my path/net.pb.gz"),
            splitCommandLine("""ssh -T colab-t4 /usr/local/bin/lc0-gpu "--weights=/my path/net.pb.gz""""),
        )
        assertEquals(
            listOf("/bin/sh", "-c", "echo hi"),
            splitCommandLine("/bin/sh -c 'echo hi'"),
        )
        assertFailsWith<IllegalArgumentException> {
            splitCommandLine("""ssh "unclosed""")
        }
    }

    @Test
    fun engineSessionSupportsNodesAndMovetime() = runTest {
        val fake = BudgetFakeEngine()
        val session = EngineSession(fake)
        session.start(emptyMap())

        var seenNodes = emptyList<EngineLine>()
        assertTrue(session.analyse(Position.START, nodes = 50000L) { seenNodes = it })
        assertEquals("go nodes 50000", fake.sent.last())
        assertEquals("e2e4", seenNodes.single().pv.first())

        var seenTime = emptyList<EngineLine>()
        assertTrue(session.analyse(Position.START, movetimeMs = 750) { seenTime = it })
        assertEquals("go movetime 750", fake.sent.last())
        assertEquals(8, seenTime.single().depth)
    }

    @Test
    fun launchEngineRunsWrapperScriptWithArguments() = runBlocking {
        val dir = Files.createTempDirectory("fh-engine-cmd-test").toFile()
        val script = dir.resolve("fake-uci.sh")
        script.writeText(
            """
            #!/bin/sh
            TAG="${'$'}{1:-Wrapper}"
            while IFS= read -r line; do
              case "${'$'}line" in
                uci)
                  echo "id name ${'$'}TAG"
                  echo "uciok"
                  ;;
                isready)
                  echo "readyok"
                  ;;
                go*)
                  echo "info depth 5 multipv 1 score cp 18 pv e2e4"
                  echo "bestmove e2e4"
                  ;;
                quit)
                  exit 0
                  ;;
              esac
            done
            """.trimIndent(),
        )
        script.setExecutable(true)
        try {
            val session = EngineSession(launchEngine("\"${script.absolutePath}\" \"Colab-Lc0\""))
            try {
                withTimeout(5000) {
                    session.start(emptyMap())
                    assertEquals("Colab-Lc0", session.name)
                    var lines = emptyList<EngineLine>()
                    assertTrue(session.analyse(Position.START, nodes = 1000L) { lines = it })
                    assertEquals("e2e4", lines.single().pv.first())
                }
            } finally {
                session.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
