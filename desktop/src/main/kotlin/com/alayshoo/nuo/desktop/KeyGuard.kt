package com.alayshoo.nuo.desktop

/**
 * Keeps this computer's own key, which everything it stores is sealed under.
 * The key is random and made here: the server's master key never comes to a
 * computer.
 */
interface KeyGuard {
    /** How it's written down, to find the same one next time. */
    val id: String
    /** What it is, for the settings page. */
    val label: String
    fun available(): Boolean
    /** Wraps [key] so only [open] gets it back. [window] is the app's, for a prompt to sit over. */
    fun wrap(key: ByteArray, window: Long): ByteArray
    /** Throws [Cancelled] if the user closed the prompt, and [GuardFailed] if it can't be opened. */
    fun open(wrapped: ByteArray, window: Long): ByteArray
    fun forget() {}

    class Cancelled : Exception("cancelled")
    class GuardFailed(what: String) : Exception(what)
}

/** Every guard this computer could use, the best first. */
fun guards(): List<KeyGuard> =
    if (onWindows) listOf(WindowsHello(), WindowsSignIn()) else listOf(NoGuard)

val onWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

/** Off Windows, which is only for working on the app: the key is kept as it is. */
object NoGuard : KeyGuard {
    override val id = "none"
    override val label = "Nothing: this isn't Windows"
    override fun available() = true
    override fun wrap(key: ByteArray, window: Long) = key.copyOf()
    override fun open(wrapped: ByteArray, window: Long) = wrapped.copyOf()
}
