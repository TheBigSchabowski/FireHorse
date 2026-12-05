package repertoire.core

import kotlinx.serialization.Serializable

/** How FireHorse authenticates to a coupled SSH computer. */
@Serializable
enum class SshAuth {
    /** Classic username + password (works with macOS PAM keyboard-interactive too). */
    PASSWORD,

    /** App-generated Ed25519 keypair stored locally; its public key sits in ~/.ssh/authorized_keys. */
    APP_KEY,

    /** User-supplied private OpenSSH key (with optional passphrase). */
    CUSTOM_KEY,
}

/**
 * A remote computer coupled via SSH so chess engines installed there (e.g. Stockfish on a Mac)
 * can run for analysis and as an opponent from a phone or another device.
 */
@Serializable
data class SshHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val auth: SshAuth = SshAuth.PASSWORD,
    /** Pinned SSH server host key ("<type> <base64>") captured on first pairing (TOFU). */
    val hostKey: String = "",
    /** Human-readable fingerprint ("SHA256:...") shown to the user for verification. */
    val fingerprint: String = "",
    /** Logical CPU cores detected on the remote machine, used to bound the Threads setting. */
    val cores: Int = 4,
) {
    /** Compact display form like "user@192.168.1.10" or "user@host:2222". */
    val addressLabel: String get() = if (port == 22) "$user@$host" else "$user@$host:$port"
}

/**
 * Sensitive credentials for coupled SSH hosts; stored separately from `library.json` in `ssh.json`
 * (encrypted via Android KeyStore on mobile, 0600 on desktop) and never included in exports.
 */
@Serializable
data class SshCredential(
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
)

/** All local SSH secrets: per-host credentials plus the app's reusable Ed25519 keypair. */
@Serializable
data class SshSecrets(
    val credentials: Map<String, SshCredential> = emptyMap(),
    val appPrivateKey: String = "",
    val appPublicKey: String = "",
)

/** Result of connecting to an SSH host to verify access, pin its host key, and discover engines. */
data class SshProbeResult(
    val hostKey: String,
    val fingerprint: String,
    val cores: Int,
    val engines: List<String>,
)

/** Generated Ed25519 OpenSSH keypair returned by [generateAppSshKey]. */
data class GeneratedSshKey(val privateKey: String, val publicKey: String)

/** Generates a fresh Ed25519 keypair in OpenSSH format for passwordless login on coupled hosts. */
expect fun generateAppSshKey(comment: String = "firehorse"): GeneratedSshKey

/**
 * Connects to [host], verifies (or initially pins) its host key, optionally installs
 * [installPublicKey] into `~/.ssh/authorized_keys` using [bootstrapPassword], and detects CPU
 * cores as well as installed UCI engines. Throws [IllegalStateException] with a German explanation
 * if the connection or authentication fails.
 */
expect suspend fun probeSshHost(
    host: SshHost,
    secrets: SshSecrets,
    bootstrapPassword: String? = null,
    installPublicKey: String? = null,
): SshProbeResult

/**
 * Opens an SSH exec channel running the UCI engine at [remotePath] on [host]. All network I/O is
 * decoupled from the caller's thread so Compose UI calls to [UciIo.send] never block the main
 * thread or trigger `NetworkOnMainThreadException` on Android.
 */
expect suspend fun launchSshEngine(host: SshHost, secrets: SshSecrets, remotePath: String): UciIo
