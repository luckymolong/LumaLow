package io.github.muntashirakon.crypto.spake2

/**
 * Kadb 1.2.1 was compiled against the original SPAKE2 package name. The maintained
 * artifact uses com.flyfish233; this thin adapter keeps the pairing call ABI intact.
 */
class Spake2Context(
    role: Spake2Role,
    clientName: ByteArray,
    serverName: ByteArray
) {
    private val delegate = com.flyfish233.crypto.spake2.Spake2Context(
        when (role) {
            Spake2Role.Alice -> com.flyfish233.crypto.spake2.Spake2Role.Alice
            Spake2Role.Bob -> com.flyfish233.crypto.spake2.Spake2Role.Bob
        },
        clientName,
        serverName
    )

    fun generateMessage(password: ByteArray): ByteArray = delegate.generateMessage(password)
    fun processMessage(peerMessage: ByteArray?): ByteArray = delegate.processMessage(peerMessage)
    fun destroy() = delegate.destroy()
}

enum class Spake2Role { Alice, Bob }
