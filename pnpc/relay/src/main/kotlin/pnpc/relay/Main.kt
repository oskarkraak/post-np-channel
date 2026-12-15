package pnpc.relay

import java.io.File
import kotlin.system.exitProcess

/** From the jar's manifest, set by the build from gradle.properties; "dev" when run from classes. */
val VERSION: String = Relay::class.java.`package`?.implementationVersion ?: "dev"
private const val KEY_PASSWORD = "pnpc-relay"

private val USAGE = """PNPC relay $VERSION

Usage: java -jar pnpc-relay-$VERSION.jar [options]

  --port N            TCP port to listen on (default 7443)
  --data DIR          where mailboxes and the TLS key live (default ./pnpc-relay-data)
  --bind ADDRESS      listen on one address only (default: all)
  --name HOST         the host name or IP address phones use, for the printed relay address
  --mailbox-mb N      largest amount one mailbox may hold (default 4096)
  --total-gb N        largest amount all mailboxes may hold (default 100)
  --expire-days N     delete packets nobody collected after N days (default 30)

The relay keeps packets only until the recipient has them, and can't read or forge them.
On first start it creates a TLS key in the data folder and prints the relay address to enter
in PNPC, including the key's fingerprint.
"""

/** Creates the relay's TLS key pair and self-signed certificate with the JDK's keytool. */
fun ensureKeystore(file: File) {
    if (file.exists()) return
    file.parentFile.mkdirs()
    val keytool = File(System.getProperty("java.home"), "bin/" + if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool")
    val cmd = listOf(
        keytool.path, "-genkeypair", "-alias", "relay", "-keyalg", "EC", "-groupname", "secp256r1",
        "-sigalg", "SHA256withECDSA", "-validity", "36500", "-dname", "CN=PNPC relay",
        "-keystore", file.path, "-storetype", "PKCS12", "-storepass", KEY_PASSWORD, "-keypass", KEY_PASSWORD,
    )
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0 && file.exists()) { "keytool failed: $out" }
}

fun startRelay(config: Config): Relay {
    val ks = File(config.dataDir, "relay.p12")
    ensureKeystore(ks)
    return Relay(config).also { it.start(ks, KEY_PASSWORD.toCharArray()) }
}

fun main(args: Array<String>) {
    var config = Config()
    var name: String? = null
    var i = 0
    fun value(): String = args.getOrNull(++i) ?: run { System.err.println(USAGE); exitProcess(2) }
    try {
        while (i < args.size) {
            when (args[i]) {
                "--port" -> config = config.copy(port = value().toInt())
                "--data" -> config = config.copy(dataDir = File(value()))
                "--bind" -> config = config.copy(bind = value())
                "--name" -> name = value()
                "--mailbox-mb" -> config = config.copy(maxMailboxBytes = value().toLong() shl 20)
                "--total-gb" -> config = config.copy(maxTotalBytes = value().toLong() shl 30)
                "--expire-days" -> config = config.copy(expireMs = value().toLong() * 86_400_000L)
                "--help", "-h" -> { println(USAGE); return }
                "--version" -> { println(VERSION); return }
                else -> { System.err.println("Unknown option ${args[i]}\n\n$USAGE"); exitProcess(2) }
            }
            i++
        }
    } catch (e: NumberFormatException) {
        System.err.println("Bad number: ${e.message}")
        exitProcess(2)
    }
    val relay = startRelay(config)
    val fp = relay.fingerprint.joinToString("") { "%02x".format(it) }
    val host = name ?: "<this server's public address>"
    println("PNPC relay $VERSION listening on port ${relay.port}, data in ${config.dataDir.absolutePath}")
    println()
    println("Relay address to enter in PNPC:")
    println("  $host:${relay.port}#$fp")
    println()
    Runtime.getRuntime().addShutdownHook(Thread { relay.close() })
}
