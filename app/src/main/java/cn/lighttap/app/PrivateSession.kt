package cn.lighttap.app

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class VisitAccess { FORMAL, DEBUG }

class PrivateSession {
    val unlocked = MutableStateFlow(false)
    private val mutableAccess = MutableStateFlow<VisitAccess?>(null)
    internal val access = mutableAccess.asStateFlow()
    var taskId: Int? = null
        private set
    fun attachTask(id: Int, recreation: Boolean) {
        if (!recreation || taskId != id) lock()
        taskId = id
    }
    fun unlock() = unlock(VisitAccess.FORMAL)
    internal fun unlock(access: VisitAccess) {
        mutableAccess.value = access
        unlocked.value = true
    }
    fun lock() {
        unlocked.value = false
        mutableAccess.value = null
        taskId = null
    }
}
object AccessVerifier {
    internal fun role(
        candidate: CharArray, regularSalt: String, regularDigest: String, debugSalt: String, debugDigest: String,
    ): VisitAccess? = try {
        when {
            debugSalt.isNotEmpty() && debugDigest.isNotEmpty() && verify(candidate.copyOf(), debugSalt, debugDigest) ->
                VisitAccess.DEBUG
            verify(candidate.copyOf(), regularSalt, regularDigest) -> VisitAccess.FORMAL
            else -> null
        }
    } finally { candidate.fill('\u0000') }

    fun verify(candidate: CharArray, salt64: String, digest64: String): Boolean {
        return try {
            val spec = PBEKeySpec(candidate, Base64.getDecoder().decode(salt64), 120_000, 256)
            try {
                val result = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                MessageDigest.isEqual(result, Base64.getDecoder().decode(digest64))
            } finally { spec.clearPassword() }
        } finally { candidate.fill('\u0000') }
    }
}
class EntryTapCounter(private val now: () -> Long) {
    private var start = 0L
    private var count = 0
    fun tap(): Boolean {
        val time = now()
        if (count == 0 || time - start > 3_000 || time < start) { start = time; count = 0 }
        count++
        return if (count == 7) { count = 0; true } else false
    }
}
