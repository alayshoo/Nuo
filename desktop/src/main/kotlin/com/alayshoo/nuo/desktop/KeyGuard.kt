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
    /** The same key wrapped as [wrap] does now, if [wrapped] is from when it did it less well; null if it's fine. Asks nothing of the user. */
    fun renewed(wrapped: ByteArray): ByteArray? = null

    class Cancelled : Exception("cancelled")
    class GuardFailed(what: String) : Exception(what)
}

/** Every guard this computer could use, the best first. */
fun guards(): List<KeyGuard> =
    if (onWindows) listOf(QuantumSafe(WindowsHello()), WindowsSignIn()) else listOf(NoGuard)

val onWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

/**
 * Windows Hello's keys are RSA, which a quantum computer breaks: from a copy
 * of the disk it could one day work out this computer's key. So what Hello
 * wrapped is wrapped again under [over], the Windows sign-in, which is AES and
 * hashes only (but on a computer in a company's domain, where Windows keeps a
 * spare of it under RSA). Opening takes both: the account, then Hello's prompt.
 */
class QuantumSafe(private val hello: KeyGuard, private val over: KeyGuard = WindowsSignIn()) : KeyGuard by hello {
    override fun wrap(key: ByteArray, window: Long) = over.wrap(hello.wrap(key, window), window)

    override fun open(wrapped: ByteArray, window: Long) = hello.open(if (bare(wrapped)) wrapped else over.open(wrapped, window), window)

    override fun renewed(wrapped: ByteArray): ByteArray? {
        if (!bare(wrapped)) return null
        // Opened once before it takes the place of the only good one.
        return over.wrap(wrapped, 0).takeIf { over.open(it, 0).contentEquals(wrapped) }
    }

    /** From before this: Hello's own, exactly as long as its RSA key. Wrapped again it's always longer. */
    private fun bare(wrapped: ByteArray) = wrapped.size == HelloKeyBytes

    companion object { const val HelloKeyBytes = 256 }
}

/** Off Windows, which is only for working on the app: the key is kept as it is. */
object NoGuard : KeyGuard {
    override val id = "none"
    override val label = "Nothing: this isn't Windows"
    override fun available() = true
    override fun wrap(key: ByteArray, window: Long) = key.copyOf()
    override fun open(wrapped: ByteArray, window: Long) = wrapped.copyOf()
}
