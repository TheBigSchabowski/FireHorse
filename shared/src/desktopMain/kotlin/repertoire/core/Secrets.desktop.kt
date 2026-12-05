package repertoire.core

/**
 * On desktop platforms, `ssh.json` relies on owner-only (0600) POSIX file permissions set by
 * [DirectoryStore], so secret payloads are stored directly as JSON text.
 */
actual fun sealSecret(plain: String): String = plain

/** Returns the stored desktop secret text unchanged. */
actual fun unsealSecret(stored: String): String = stored
