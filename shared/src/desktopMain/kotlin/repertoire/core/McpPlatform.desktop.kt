package repertoire.core

actual fun mcpExecutableHint(): String {
    val running = runCatching { ProcessHandle.current().info().command().orElse("") }.getOrDefault("")
    val fileName = running.substringAfterLast('/').substringAfterLast('\\')
    if (fileName.equals("FireHorse", ignoreCase = true) || fileName.equals("FireHorse.exe", ignoreCase = true)) {
        return running
    }
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in os -> "/Applications/FireHorse.app/Contents/MacOS/FireHorse"
        "win" in os -> "FireHorse.exe"
        else -> "/opt/firehorse/bin/FireHorse"
    }
}
