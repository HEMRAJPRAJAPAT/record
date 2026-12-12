package tech.tequity.record.controller.pairing

/**
 * Context-free abstraction over device token persistence, so that [ControllerPairingViewModel]
 * can be unit tested without an Android [android.content.Context]. [AndroidTokenStore] is the
 * production implementation, backed by `tech.tequity.record.common.auth.TokenStore`.
 */
interface TokenStoreApi {
    fun save(token: String)
    fun get(): String?
    fun clear()
}
