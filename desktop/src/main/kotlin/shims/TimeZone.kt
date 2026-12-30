package android.icu.util

/** ICU's one id for a place isn't in Java, so each name stands for itself. */
object TimeZone {
    fun getCanonicalID(id: String): String = id
}
