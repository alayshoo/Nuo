package com.alayshoo.nuo.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary

/**
 * Windows Hello: the key is wrapped by an RSA key Windows holds, in the
 * security chip where there is one, and gives the use of only after a face,
 * fingerprint or PIN. Another program running as the user can't open it
 * without that prompt showing. RSA is all Hello offers, so it's used under
 * [QuantumSafe], never alone.
 */
class WindowsHello : KeyGuard {
    override val id = "hello"
    override val label = "Windows Hello"

    override fun available(): Boolean = onWindows && runCatching {
        val name = PointerByReference()
        // Set up on this account: there's a default key.
        Ngc.lib.NgcGetDefaultDecryptionKeyName(WString(sid()), 0, 0, name) == 0 && !name.value?.getWideString(0).isNullOrEmpty()
    }.getOrDefault(false)

    override fun wrap(key: ByteArray, window: Long): ByteArray = provider { p ->
        val h = PointerByReference()
        check(N.NCryptCreatePersistedKey(p, h, WString("RSA"), WString(keyName()), 0, Overwrite), "make a key")
        handle(h.value) { k ->
            set(k, "Length", QuantumSafe.HelloKeyBytes * 8)
            set(k, "Key Usage", AllowDecrypt)
            // Asks each time, rather than count on a sign-in a moment ago. Older versions of Windows know it by another name.
            if (N.NCryptSetProperty(k, WString("NgcCacheType"), dword(AuthMandatory), 4, 0) != 0) set(k, "NgcCacheTypeProperty", AuthMandatory)
            over(k, window)
            check(N.NCryptFinalizeKey(k, 0), "make a key")
            crypt("wrap the key") { out, size, n -> N.NCryptEncrypt(k, key, key.size, null, out, size, n, PadPkcs1) }
        }
    }

    override fun open(wrapped: ByteArray, window: Long): ByteArray = provider { p ->
        val h = PointerByReference()
        check(N.NCryptOpenKey(p, h, WString(keyName()), 0, 0), "find the key")
        handle(h.value) { k ->
            over(k, window)
            set(k, "PinCacheIsGestureRequired", 1)
            // One call, with room to spare: asking for the size first could prompt twice.
            val out = ByteArray(wrapped.size)
            val n = IntByReference()
            check(N.NCryptDecrypt(k, wrapped, wrapped.size, null, out, out.size, n, PadPkcs1), "open the key")
            out.copyOf(n.value).also { out.fill(0) }
        }
    }

    override fun forget() {
        runCatching {
            provider { p ->
                val h = PointerByReference()
                // Deleting frees it too.
                if (N.NCryptOpenKey(p, h, WString(keyName()), 0, 0) == 0) N.NCryptDeleteKey(h.value, 0)
            }
        }
    }

    private fun <T> provider(use: (Pointer) -> T): T {
        val p = PointerByReference()
        check(N.NCryptOpenStorageProvider(p, WString("Microsoft Passport Key Storage Provider"), 0), "reach Windows Hello")
        return handle(p.value, use)
    }

    private fun <T> handle(h: Pointer, use: (Pointer) -> T): T = try { use(h) } finally { N.NCryptFreeObject(h) }

    /** The prompt sits over the app's window. */
    private fun over(k: Pointer, window: Long) {
        if (window != 0L) N.NCryptSetProperty(k, WString("HWND Handle"), long(window), Native.POINTER_SIZE, 0)
    }

    private fun set(k: Pointer, name: String, value: Int) = check(N.NCryptSetProperty(k, WString(name), dword(value), 4, 0), "set up the key")

    private fun crypt(what: String, call: (ByteArray?, Int, IntByReference) -> Int): ByteArray {
        val n = IntByReference()
        check(call(null, 0, n), what)
        val out = ByteArray(n.value)
        check(call(out, out.size, n), what)
        return out.copyOf(n.value)
    }

    private fun check(status: Int, what: String) = when (status) {
        0 -> Unit
        UserCancelled, ErrorCancelled -> throw KeyGuard.Cancelled()
        else -> throw KeyGuard.GuardFailed("Windows Hello couldn't $what (0x${Integer.toHexString(status)}).")
    }

    private fun sid() = Advapi32Util.getAccountByName(com.sun.jna.platform.win32.Secur32Util.getUserNameEx(SamCompatible)).sidString

    /** The user, then the app's own name for it, as Hello wants them. */
    private fun keyName() = "${sid()}//Nuo/Desktop/LocalKey"

    private companion object {
        val N: NCrypt by lazy { NCrypt.lib }
        const val SamCompatible = 2
        const val Overwrite = 0x80
        const val AllowDecrypt = 1
        const val AuthMandatory = 1
        const val PadPkcs1 = 2
        const val UserCancelled = 0x80090036.toInt()
        const val ErrorCancelled = 0x800704C7.toInt()
        fun dword(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }
        fun long(v: Long) = ByteArray(Native.POINTER_SIZE) { (v ushr (8 * it)).toByte() }
    }
}

/**
 * The user's Windows sign-in (DPAPI), for a computer without Hello: the files
 * can't be read from the disk or by another account, but any program the
 * user runs could ask for the key.
 */
class WindowsSignIn : KeyGuard {
    override val id = "sign-in"
    override val label = "Your Windows sign-in"
    override fun available() = onWindows
    override fun wrap(key: ByteArray, window: Long): ByteArray = Crypt32Util.cryptProtectData(key, 0)
    override fun open(wrapped: ByteArray, window: Long): ByteArray = try {
        Crypt32Util.cryptUnprotectData(wrapped, 0)
    } catch (e: Exception) {
        throw KeyGuard.GuardFailed("Windows couldn't open Nuo's key. It opens only for the account that paired this computer.")
    }
}

@Suppress("FunctionName")
private interface NCrypt : StdCallLibrary {
    fun NCryptOpenStorageProvider(provider: PointerByReference, name: WString, flags: Int): Int
    fun NCryptCreatePersistedKey(provider: Pointer, key: PointerByReference, algorithm: WString, name: WString, spec: Int, flags: Int): Int
    fun NCryptOpenKey(provider: Pointer, key: PointerByReference, name: WString, spec: Int, flags: Int): Int
    fun NCryptSetProperty(handle: Pointer, name: WString, value: ByteArray, size: Int, flags: Int): Int
    fun NCryptFinalizeKey(key: Pointer, flags: Int): Int
    fun NCryptEncrypt(key: Pointer, input: ByteArray, size: Int, padding: Pointer?, output: ByteArray?, room: Int, written: IntByReference, flags: Int): Int
    fun NCryptDecrypt(key: Pointer, input: ByteArray, size: Int, padding: Pointer?, output: ByteArray?, room: Int, written: IntByReference, flags: Int): Int
    fun NCryptDeleteKey(key: Pointer, flags: Int): Int
    fun NCryptFreeObject(handle: Pointer): Int

    companion object { val lib: NCrypt by lazy { Native.load("ncrypt", NCrypt::class.java) } }
}

@Suppress("FunctionName")
private interface Ngc : StdCallLibrary {
    fun NgcGetDefaultDecryptionKeyName(sid: WString, reserved1: Int, reserved2: Int, name: PointerByReference): Int

    companion object { val lib: Ngc by lazy { Native.load("cryptngc", Ngc::class.java) } }
}
