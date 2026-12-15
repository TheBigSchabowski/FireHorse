package repertoire.core

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Registers JSch's BouncyCastle lightweight crypto bridges once so modern OpenSSH algorithms
 * (Ed25519, Curve25519/XDH, ChaCha20-Poly1305) work identically on Android API 26+ and Desktop
 * JVM 21 without touching global JCA providers.
 */
private val ensureCryptoInitialized: Unit by lazy {
    JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
    JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
    JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
    JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
    JSch.setConfig("chacha20-poly1305@openssh.com", "com.jcraft.jsch.bc.ChaCha20Poly1305")
}

private fun newJsch(): JSch {
    ensureCryptoInitialized
    return JSch()
}

actual fun generateAppSshKey(comment: String): GeneratedSshKey {
    val jsch = newJsch()
    val pair = KeyPair.genKeyPair(jsch, KeyPair.ED25519)
    try {
        val privOut = ByteArrayOutputStream()
        val pubOut = ByteArrayOutputStream()
        pair.setPublicKeyComment(comment)
        pair.writeOpenSSHv1PrivateKey(privOut, null)
        pair.writePublicKey(pubOut, comment)
        return GeneratedSshKey(
            privateKey = privOut.toByteArray().decodeToString().trim() + "\n",
            publicKey = pubOut.toByteArray().decodeToString().trim(),
        )
    } finally {
        pair.dispose()
    }
}

actual suspend fun probeSshHost(
    host: SshHost,
    secrets: SshSecrets,
    bootstrapPassword: String?,
    installPublicKey: String?,
): SshProbeResult = withContext(Dispatchers.IO) {
    val jsch = newJsch()
    val session = connectSession(jsch, host, secrets, bootstrapPassword)
    try {
        val hk = session.hostKey
            ?: throw IllegalStateException("Der Server „${host.name}“ hat keinen SSH-Schlüssel geliefert.")
        val hostKeyStr = "${hk.type} ${hk.key}"
        val fingerprint = hk.getFingerPrint(jsch)

        if (!installPublicKey.isNullOrBlank()) {
            installAuthorizedKey(session, host, installPublicKey.trim())
        }

        val (cores, engines) = discoverRemoteHost(session)
        SshProbeResult(
            hostKey = hostKeyStr,
            fingerprint = fingerprint,
            cores = cores,
            engines = engines,
        )
    } finally {
        session.disconnect()
    }
}

actual suspend fun launchSshEngine(
    host: SshHost,
    secrets: SshSecrets,
    remotePath: String,
): UciIo = withContext(Dispatchers.IO) {
    val jsch = newJsch()
    val session = connectSession(jsch, host, secrets, bootstrapPassword = null)
    val channel = try {
        (session.openChannel("exec") as ChannelExec).apply {
            setCommand(buildLaunchCommand(remotePath))
        }
    } catch (e: Exception) {
        session.disconnect()
        throw IllegalStateException("Engine auf „${host.name}“ ließ sich nicht starten: ${e.message}")
    }

    val stdout = channel.inputStream
    val stderr = channel.errStream
    val stdin = channel.outputStream
    try {
        channel.connect(8_000)
    } catch (e: Exception) {
        channel.disconnect()
        session.disconnect()
        throw IllegalStateException("Befehl auf „${host.name}“ ließ sich nicht ausführen: ${e.message}")
    }

    // Decouple stdout/stdin via channels and daemon threads so UciIo.send() is non-blocking on Main.
    val incoming = Channel<String>(Channel.UNLIMITED)
    val outgoing = Channel<String>(Channel.UNLIMITED)

    // Probe the first lines or sentinel errors while feeding the incoming channel.
    val remoteError = AtomicReference<String?>(null)
    thread(isDaemon = true, name = "ssh-out ${host.name}") {
        try {
            stdout.bufferedReader().forEachLine { line ->
                when (line) {
                    "FIREHORSE_ERR:NO_FILE" -> remoteError.set("Auf „${host.name}“ liegt unter „$remotePath“ keine Datei.")
                    "FIREHORSE_ERR:NOT_EXEC" -> remoteError.set("„$remotePath“ auf „${host.name}“ ist nicht ausführbar (chmod +x).")
                    else -> incoming.trySend(line)
                }
            }
        } catch (_: IOException) {
            // Closed from our side or network drop.
        } finally {
            // Also surface stderr text if the remote command failed before speaking UCI.
            val errText = runCatching { stderr.bufferedReader().readText().trim() }.getOrNull().orEmpty()
            if (errText.isNotEmpty()) {
                remoteError.compareAndSet(null, "Engine-Fehler auf „${host.name}“: ${errText.lineSequence().first()}")
            }
            incoming.close()
        }
    }

    thread(isDaemon = true, name = "ssh-in ${host.name}") {
        val writer = stdin.bufferedWriter()
        try {
            while (true) {
                val next = outgoing.tryReceive().getOrNull()
                    ?: kotlinx.coroutines.runBlocking { outgoing.receiveCatching().getOrNull() }
                    ?: break
                writer.write(next)
                writer.newLine()
                writer.flush()
            }
        } catch (_: IOException) {
            // Remote process or SSH channel closed.
        } finally {
            runCatching { writer.close() }
        }
    }

    object : UciIo {
        override fun send(line: String) {
            outgoing.trySend(line)
        }

        override suspend fun readLine(): String? {
            val line = incoming.receiveCatching().getOrNull()
            val err = remoteError.get()
            if (line == null && err != null) {
                throw IllegalStateException(err)
            }
            return line
        }

        override fun close() {
            thread(isDaemon = true, name = "ssh-close ${host.name}") {
                // Give the remote UCI engine a brief moment to react to "quit" cleanly.
                outgoing.close()
                val deadline = System.currentTimeMillis() + 400
                while (!channel.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(40)
                }
                runCatching { channel.disconnect() }
                runCatching { session.disconnect() }
            }
        }
    }
}

private fun connectSession(
    jsch: JSch,
    host: SshHost,
    secrets: SshSecrets,
    bootstrapPassword: String?,
): Session {
    val cleanHost = host.host.trim()
    val cleanUser = host.user.trim()
    check(cleanHost.isNotEmpty() && cleanUser.isNotEmpty()) { "Host und Benutzername müssen angegeben sein." }

    // Configure TOFU host key pinning when a key is already recorded.
    val hasPinnedKey = host.hostKey.isNotBlank()
    if (hasPinnedKey) {
        val knownHostEntry = if (host.port == 22) cleanHost else "[$cleanHost]:${host.port}"
        val line = "$knownHostEntry ${host.hostKey}\n"
        jsch.setKnownHosts(ByteArrayInputStream(line.toByteArray(Charsets.UTF_8)))
    }

    val usePasswordAuth = bootstrapPassword != null || host.auth == SshAuth.PASSWORD
    if (!usePasswordAuth) {
        when (host.auth) {
            SshAuth.APP_KEY -> {
                val priv = secrets.appPrivateKey.trim()
                if (priv.isEmpty()) {
                    throw IllegalStateException("Es ist noch kein App-SSH-Schlüssel vorhanden.")
                }
                jsch.addIdentity("firehorse-app", priv.toByteArray(Charsets.UTF_8), null, null)
            }
            SshAuth.CUSTOM_KEY -> {
                val cred = secrets.credentials[host.id]
                val priv = cred?.privateKey?.trim().orEmpty()
                if (priv.isEmpty()) {
                    throw IllegalStateException("Für „${host.name}“ ist kein privater SSH-Schlüssel gespeichert.")
                }
                val passBytes = cred?.passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
                jsch.addIdentity("firehorse-${host.id}", priv.toByteArray(Charsets.UTF_8), null, passBytes)
            }
            SshAuth.PASSWORD -> Unit
        }
    }

    val session = jsch.getSession(cleanUser, cleanHost, host.port)
    session.timeout = 10_000
    session.setServerAliveInterval(15_000)
    session.setServerAliveCountMax(2)

    if (hasPinnedKey) {
        session.setConfig("StrictHostKeyChecking", "yes")
        // Ensure JSch negotiates the exact host key algorithm that was pinned during pairing.
        val pinnedType = host.hostKey.substringBefore(' ').trim()
        val keyAlgs = (listOf(pinnedType) + DEFAULT_HOST_KEY_ALGS).distinct().joinToString(",")
        session.setConfig("server_host_key", keyAlgs)
    } else {
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("server_host_key", DEFAULT_HOST_KEY_ALGS.joinToString(","))
    }

    if (usePasswordAuth) {
        val pw = bootstrapPassword ?: secrets.credentials[host.id]?.password.orEmpty()
        if (pw.isEmpty()) {
            throw IllegalStateException("Für „${host.name}“ ist kein Passwort gespeichert.")
        }
        session.setPassword(pw.toByteArray(Charsets.UTF_8))
        // macOS OpenSSH uses PAM keyboard-interactive by default; UIKeyboardInteractive handles it transparently.
        session.userInfo = PasswordUserInfo(pw)
        session.setConfig("PreferredAuthentications", "keyboard-interactive,password,publickey")
    } else {
        session.setConfig("PreferredAuthentications", "publickey")
    }

    try {
        session.connect(8_000)
    } catch (e: JSchException) {
        throw IllegalStateException(translateSshError(host, e), e)
    }
    return session
}

private val DEFAULT_HOST_KEY_ALGS = listOf(
    "ssh-ed25519",
    "ecdsa-sha2-nistp256",
    "ecdsa-sha2-nistp384",
    "ecdsa-sha2-nistp521",
    "rsa-sha2-512",
    "rsa-sha2-256",
    "ssh-rsa",
)

private fun translateSshError(host: SshHost, e: JSchException): String {
    val msg = e.message.orEmpty()
    val root = generateSequence<Throwable>(e) { it.cause }.lastOrNull()
    return when {
        msg.contains("HostKey has been changed", ignoreCase = true) ||
            msg.contains("reject HostKey", ignoreCase = true) ->
            "Der SSH-Fingerabdruck von „${host.name}“ hat sich geändert! Wenn das dein Gerät ist, entferne es und kopple es neu."
        msg.contains("Auth fail", ignoreCase = true) ||
            msg.contains("Auth cancel", ignoreCase = true) ||
            msg.contains("USERAUTH fail", ignoreCase = true) ->
            "Anmeldung an „${host.name}“ (${host.addressLabel}) fehlgeschlagen – Benutzername, Passwort oder SSH-Schlüssel prüfen."
        root is UnknownHostException ->
            "Gerät „${host.host}“ wurde nicht gefunden. Prüfe Hostname/IP und ob beide Geräte im selben Netzwerk sind."
        root is ConnectException || root is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) ->
            "„${host.name}“ (${host.host}:${host.port}) ist nicht erreichbar. Ist der Rechner wach, im selben WLAN und SSH dort eingeschaltet (Mac: „Entfernte Anmeldung“, Linux: sshd)? Unter Linux kann auch die Firewall Port ${host.port} sperren."
        else -> "SSH-Verbindung zu „${host.name}“ fehlgeschlagen: ${msg.ifBlank { root?.message ?: "Unbekannter Fehler" }}"
    }
}

private class PasswordUserInfo(private val password: String) : UserInfo, UIKeyboardInteractive {
    override fun getPassphrase(): String? = null
    override fun getPassword(): String = password
    override fun promptPassword(message: String?): Boolean = true
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = true
    override fun showMessage(message: String?) = Unit
    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<out String>?,
        echo: BooleanArray?,
    ): Array<String>? {
        val count = prompt?.size ?: 0
        if (count == 0) return emptyArray()
        return if (count == 1) arrayOf(password) else Array(count) { i ->
            if (prompt!![i].contains("pass", ignoreCase = true)) password else ""
        }
    }
}

private fun installAuthorizedKey(session: Session, host: SshHost, publicKey: String) {
    // Only allow a single clean public key line so shell interpolation cannot be abused.
    val cleanKey = publicKey.replace("\r", "").replace("\n", "").trim()
    val cmd = "/bin/sh -c " + shellQuote(
        """
        mkdir -p "${'$'}HOME/.ssh" && chmod 700 "${'$'}HOME/.ssh" &&
        touch "${'$'}HOME/.ssh/authorized_keys" && chmod 600 "${'$'}HOME/.ssh/authorized_keys" &&
        KEY=${shellQuote(cleanKey)} &&
        grep -qxF "${'$'}KEY" "${'$'}HOME/.ssh/authorized_keys" || printf '%s\n' "${'$'}KEY" >> "${'$'}HOME/.ssh/authorized_keys"
        """.trimIndent(),
    )
    val res = runExecCommand(session, cmd)
    if (res.exitStatus != 0) {
        val reason = res.stderr.ifBlank { res.stdout }.trim()
        throw IllegalStateException("SSH-Schlüssel konnte auf „${host.name}“ nicht hinterlegt werden: $reason")
    }
}

private fun discoverRemoteHost(session: Session): Pair<Int, List<String>> {
    // Run inside /bin/sh so users with fish or tcsh on their Mac/PC still work reliably.
    // On the PATH only real programs count: an engine is a compiled binary (ELF on Linux, Mach-O on
    // a Mac). A name match alone is not enough – /usr/bin/obsidian, for one, is the notes app's
    // shell script. In the engine folders a script is taken too, as before.
    val script = $$"""
        CORES=$(sysctl -n hw.logicalcpu 2>/dev/null || nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)
        echo "CORES:$CORES"
        binary() {
            case "$(head -c 4 "$1" 2>/dev/null | od -An -tx1 | tr -d ' \n')" in
                7f454c46|cffaedfe|cefaedfe|feedfacf|feedface|cafebabe) return 0 ;;
            esac
            return 1
        }
        for dir in /opt/homebrew/bin /usr/local/bin /usr/bin /usr/games "$HOME/.local/bin" "$HOME/bin" "$HOME/.cargo/bin"; do
            [ -d "$dir" ] || continue
            for name in stockfish lc0 komodo dragon berserk ethereal koivisto rubichess obsidian torch fairy-stockfish pikafish leela shredder fruit crafty; do
                for f in "$dir"/$name*; do
                    [ -f "$f" ] && [ -x "$f" ] && binary "$f" && echo "ENGINE:$f"
                done
            done
        done
        # Three levels: a downloaded engine often unpacks into a folder of its own inside the one it was put in,
        # like Engines/Stockfish/stockfish/stockfish-linux-x86-64.
        for root in "$HOME/Documents/EroeffnungsPuzzle/Engines" "$HOME/.local/share/EroeffnungsPuzzle/Engines" "$HOME/Library/Application Support/org.encroissant.app/engines" "$HOME/.local/share/org.encroissant.app/engines"; do
            [ -d "$root" ] || continue
            for f in "$root"/* "$root"/*/* "$root"/*/*/*; do
                [ -f "$f" ] && [ -x "$f" ] || continue
                # Libraries are binaries too, but no engines.
                case "$f" in
                    *.so|*.so.*|*.dylib|*.dll) continue ;;
                esac
                if binary "$f"; then
                    echo "ENGINE:$f"
                    continue
                fi
                # A script (say, a wrapper starting an engine with its options) counts where it was put,
                # not deep in an unpacked download, where it is a build script.
                case "$f" in
                    "$root"/*/*/*) continue ;;
                esac
                case "${f##*.}" in
                    txt|md|json|nnue|pb|gz|bin|cff|sh|py|html|pdf) continue ;;
                esac
                echo "ENGINE:$f"
            done
        done
    """.trimIndent()
    val res = runExecCommand(session, "/bin/sh -c " + shellQuote(script))
    var cores = 4
    val engines = linkedSetOf<String>()
    for (raw in res.stdout.lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("CORES:") -> cores = line.removePrefix("CORES:").trim().toIntOrNull()?.coerceIn(1, 256) ?: 4
            line.startsWith("ENGINE:") -> line.removePrefix("ENGINE:").trim().takeIf { it.isNotEmpty() }?.let(engines::add)
        }
    }
    return cores to engines.sorted()
}

private fun buildLaunchCommand(remotePath: String): String {
    val clean = remotePath.trim()
    val inner = """
        E=${shellQuote(clean)}
        case "${'$'}E" in
            "~/"*) E="${'$'}HOME/${'$'}{E#~/}" ;;
        esac
        if [ ! -f "${'$'}E" ]; then
            echo "FIREHORSE_ERR:NO_FILE"
            exit 127
        fi
        if [ ! -x "${'$'}E" ]; then
            echo "FIREHORSE_ERR:NOT_EXEC"
            exit 126
        fi
        cd "${'$'}(dirname "${'$'}E")" && exec "${'$'}E"
    """.trimIndent()
    return "/bin/sh -c " + shellQuote(inner)
}

private data class ExecResult(val exitStatus: Int, val stdout: String, val stderr: String)

private fun runExecCommand(session: Session, command: String): ExecResult {
    val channel = session.openChannel("exec") as ChannelExec
    channel.setCommand(command)
    val stdoutBuf = ByteArrayOutputStream()
    val stderrBuf = ByteArrayOutputStream()
    val inStream = channel.inputStream
    val errStream = channel.errStream
    channel.connect(8_000)
    try {
        val tErr = thread(isDaemon = true) { runCatching { errStream.copyTo(stderrBuf) } }
        inStream.copyTo(stdoutBuf)
        tErr.join(2_000)
        // Wait briefly for channel exit status to populate after EOF.
        val deadline = System.currentTimeMillis() + 1_000
        while (!channel.isClosed && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        return ExecResult(
            exitStatus = channel.exitStatus,
            stdout = stdoutBuf.toByteArray().decodeToString(),
            stderr = stderrBuf.toByteArray().decodeToString(),
        )
    } finally {
        channel.disconnect()
    }
}

private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
