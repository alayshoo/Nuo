package com.alayshoo.nuo.desktop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class QuantumSafeTest {
    /** Stands in for Hello: the key, as long as RSA leaves it. */
    private object Hello : KeyGuard {
        override val id = "hello"
        override val label = "Windows Hello"
        override fun available() = true
        override fun wrap(key: ByteArray, window: Long) = key.copyOf(QuantumSafe.HelloKeyBytes)
        override fun open(wrapped: ByteArray, window: Long): ByteArray {
            assertEquals(QuantumSafe.HelloKeyBytes, wrapped.size)
            return wrapped.copyOf(32)
        }
    }

    private object SignIn : KeyGuard {
        override val id = "sign-in"
        override val label = "Sign-in"
        override fun available() = true
        override fun wrap(key: ByteArray, window: Long) = byteArrayOf(7) + key.reversedArray()
        override fun open(wrapped: ByteArray, window: Long) = wrapped.drop(1).toByteArray().reversedArray()
    }

    private val key = ByteArray(32) { (it + 1).toByte() }

    private fun check(over: KeyGuard) {
        val guard = QuantumSafe(Hello, over)
        // Found again by a computer paired before.
        assertEquals("hello", guard.id)
        val now = guard.wrap(key, 0)
        assertArrayEquals(key, guard.open(now, 0))
        assertNull(guard.renewed(now))

        val before = Hello.wrap(key, 0)
        assertArrayEquals(key, guard.open(before, 0))
        val renewed = guard.renewed(before)!!
        assertArrayEquals(key, guard.open(renewed, 0))
        assertNull(guard.renewed(renewed))
    }

    @Test
    fun aKeyFromBeforeOpensAndIsWrappedAgain() = check(SignIn)

    @Test
    fun aWrapThatDoesntOpenAgainNeverReplacesAGoodOne() {
        val broken = object : KeyGuard by SignIn { override fun open(wrapped: ByteArray, window: Long) = ByteArray(QuantumSafe.HelloKeyBytes) }
        assertNull(QuantumSafe(Hello, broken).renewed(Hello.wrap(key, 0)))
    }

    @Test
    fun soItDoesUnderTheRealWindowsSignIn() {
        assumeTrue(onWindows)
        check(WindowsSignIn())
    }
}
