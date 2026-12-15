package pnpc.app

import pnpc.core.Link

/** Release builds pair only over USB. */
object DebugHooks {
    const val ENABLED = false
    const val PORT = 0

    fun fillTestPad(c: pnpc.core.Contribution, bytes: Long): Unit = throw UnsupportedOperationException("not in release builds")

    fun tcpLink(host: String?): Link = throw UnsupportedOperationException("not in release builds")
}
