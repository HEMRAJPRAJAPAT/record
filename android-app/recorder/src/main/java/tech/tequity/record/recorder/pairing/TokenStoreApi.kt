package tech.tequity.record.recorder.pairing

/**
 * Context-free abstraction over device token persistence, so that [PairingViewModel] can be
 * unit tested without an Android [android.content.Context]. [AndroidTokenStore] is the
 * production implementation, backed by `tech.tequity.record.common.auth.TokenStore`.
 */
interface TokenStoreApi {
    fun save(token: String)
    fun get(): String?
    fun clear()
}
