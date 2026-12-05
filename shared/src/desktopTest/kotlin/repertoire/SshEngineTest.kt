package repertoire

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import repertoire.core.DirectoryStore
import repertoire.core.EngineLine
import repertoire.core.EngineSession
import repertoire.core.Position
import repertoire.core.SshAuth
import repertoire.core.Store
import repertoire.core.generateAppSshKey
import repertoire.ui.AppViewModel
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.PublicKey
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshEngineTest {

    @Test
    fun generatesValidEd25519OpenSshKeypair() {
        val pair = generateAppSshKey("firehorse-test")
        assertTrue(pair.privateKey.contains("BEGIN OPENSSH PRIVATE KEY"))
        assertTrue(pair.publicKey.startsWith("ssh-ed25519 "))
        assertTrue(pair.publicKey.endsWith("firehorse-test"))
    }

    @Test
    fun pairsWithPasswordBootstrapsAppKeyPinsHostKeyDiscoversAndAnalysesViaSsh() = runBlocking {
        val tempRoot = Files.createTempDirectory("fh-ssh-test").toFile()
        val fakeHome = File(tempRoot, "home").apply { mkdirs() }
        val enginesDir = File(fakeHome, "Documents/EroeffnungsPuzzle/Engines").apply { mkdirs() }
        val fakeStockfish = File(enginesDir, "fake-stockfish")
        fakeStockfish.writeText(
            """
            #!/bin/sh
            while IFS= read -r line; do
                case "${'$'}line" in
                    uci)
                        echo "id name MacStockfish 17"
                        echo "option name Threads type spin default 1 min 1 max 64"
                        echo "option name Hash type spin default 16 min 1 max 4096"
                        echo "option name MultiPV type spin default 1 min 1 max 5"
                        echo "uciok"
                        ;;
                    isready)
                        echo "readyok"
                        ;;
                    go*)
                        echo "info depth 12 multipv 1 score cp 34 pv e2e4 e7e5"
                        echo "bestmove e2e4"
                        ;;
                    quit)
                        exit 0
                        ;;
                esac
            done
            """.trimIndent(),
        )
        fakeStockfish.setExecutable(true)

        val hostKeyFile = File(tempRoot, "hostkey.ser")
        val server = startTestSshServer(hostKeyFile, fakeHome)
        try {
            val storeDir = File(tempRoot, "appstore").apply { mkdirs() }
            val vm = AppViewModel(Store(DirectoryStore(storeDir)))

            // 1. Pair using password + automatic app key bootstrap (password must NOT be saved).
            val paired = vm.pairSshHost(
                name = "Mein Mac",
                host = "127.0.0.1",
                port = server.port,
                user = "macuser",
                auth = SshAuth.PASSWORD,
                password = "secret",
                installAppKeyWithPassword = true,
            )
            assertEquals(SshAuth.APP_KEY, paired.auth)
            assertTrue(paired.hostKey.isNotBlank())
            assertTrue(paired.fingerprint.startsWith("SHA256:"))
            assertFalse(vm.sshSecrets.credentials.containsKey(paired.id))
            assertTrue(vm.sshSecrets.appPrivateKey.isNotBlank())
            assertTrue(fakeStockfish.absolutePath in vm.remoteEnginesToOffer(paired.id))

            // 2. Add the discovered remote engine and run a real UCI analysis over SSH.
            vm.addRemoteEngine(paired.id, fakeStockfish.absolutePath)
            val entry = vm.library.settings.chosenEngine!!
            assertEquals(paired.id, entry.sshHostId)
            assertEquals("MacStockfish 17 (Mein Mac)", entry.name)

            val session = EngineSession(vm.openEngineIo(entry))
            try {
                session.start(mapOf("Threads" to "2", "Hash" to "64", "MultiPV" to "1"))
                var lines = emptyList<EngineLine>()
                withTimeoutOrNull(5_000) {
                    session.analyse(Position.START, depth = 12) { lines = it }
                }
                assertEquals(1, lines.size)
                assertEquals(12, lines.single().depth)
                assertEquals(34, lines.single().score.cp)
                assertEquals(listOf("e2e4", "e7e5"), lines.single().pv)
            } finally {
                session.close()
            }

            // 3. Missing remote binary surfaces a clear German error; re-scanning with APP_KEY works without password.
            val missingErr = assertFailsWith<IllegalStateException> {
                vm.addRemoteEngine(paired.id, "/gibt/es/nicht/stockfish")
            }
            assertTrue(missingErr.message!!.contains("keine Datei"), "Expected missing-file message, got: ${missingErr.message}")

            // Password-only pairing (without installing app key) also connects and pins cleanly.
            val pwHost = vm.pairSshHost(
                name = "Passwort-Mac",
                host = "127.0.0.1",
                port = server.port,
                user = "macuser",
                auth = SshAuth.PASSWORD,
                password = "secret",
                installAppKeyWithPassword = false,
            )
            assertEquals(SshAuth.PASSWORD, pwHost.auth)
            assertEquals("secret", vm.sshSecrets.credentials[pwHost.id]?.password)
            vm.refreshSshHost(pwHost.id)

            vm.refreshSshHost(paired.id)

            server.stop(true)
            val rotatedKeyFile = File(tempRoot, "hostkey-rotated.ser")
            val rotatedServer = startTestSshServer(rotatedKeyFile, fakeHome, fixedPort = server.port)
            try {
                val err = assertFailsWith<IllegalStateException> {
                    vm.refreshSshHost(paired.id)
                }
                assertTrue(err.message!!.contains("Fingerabdruck"), "Expected TOFU warning, got: ${err.message}")
            } finally {
                rotatedServer.stop(true)
            }
        } finally {
            server.stop(true)
            tempRoot.deleteRecursively()
        }
    }

    private fun startTestSshServer(hostKeyFile: File, fakeHome: File, fixedPort: Int = 0): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = fixedPort
        server.keyPairProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
        server.passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            username == "macuser" && password == "secret"
        }
        server.publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
            if (username != "macuser") return@PublickeyAuthenticator false
            val authKeys = File(fakeHome, ".ssh/authorized_keys")
            if (!authKeys.isFile) return@PublickeyAuthenticator false
            val entries = AuthorizedKeyEntry.readAuthorizedKeys(authKeys.toPath())
            entries.any { entry ->
                val resolved: PublicKey = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
                KeyUtils.compareKeys(resolved, key)
            }
        }
        server.setCommandFactory { _: ChannelSession, command: String ->
            LocalShellCommand(command, fakeHome)
        }
        server.start()
        return server
    }

    private class LocalShellCommand(private val command: String, private val fakeHome: File) : Command {
        private var input: InputStream? = null
        private var output: OutputStream? = null
        private var error: OutputStream? = null
        private var callback: ExitCallback? = null
        private var process: Process? = null

        override fun setInputStream(inStream: InputStream) {
            input = inStream
        }

        override fun setOutputStream(out: OutputStream) {
            output = out
        }

        override fun setErrorStream(err: OutputStream) {
            error = err
        }

        override fun setExitCallback(exitCallback: ExitCallback) {
            callback = exitCallback
        }

        override fun start(channel: ChannelSession, env: Environment) {
            val pb = ProcessBuilder("/bin/sh", "-c", command)
            pb.environment()["HOME"] = fakeHome.absolutePath
            val p = pb.start()
            process = p
            thread(isDaemon = true) {
                runCatching {
                    input?.let { pump(it, p.outputStream) }
                    p.outputStream.close()
                }
            }
            val tOut = thread(isDaemon = true) {
                runCatching { output?.let { pump(p.inputStream, it) } }
            }
            val tErr = thread(isDaemon = true) {
                runCatching { error?.let { pump(p.errorStream, it) } }
            }
            thread(isDaemon = true) {
                val code = p.waitFor()
                tOut.join(1_000)
                tErr.join(1_000)
                callback?.onExit(code)
            }
        }

        private fun pump(src: InputStream, dst: OutputStream) {
            val buf = ByteArray(1024)
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        }

        override fun destroy(channel: ChannelSession) {
            process?.destroyForcibly()
        }
    }
}
