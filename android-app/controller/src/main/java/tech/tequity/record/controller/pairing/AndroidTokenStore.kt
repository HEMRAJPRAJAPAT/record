package tech.tequity.record.controller.pairing

import android.content.Context
import tech.tequity.record.common.auth.TokenStore

/**
 * Production [TokenStoreApi] implementation, delegating to the shared, encrypted
 * `TokenStore` object from `:common`.
 */
class AndroidTokenStore(private val context: Context) : TokenStoreApi {
    override fun save(token: String) {
        TokenStore.save(context, token)
    }

    override fun get(): String? = TokenStore.get(context)

    override fun clear() {
        TokenStore.clear(context)
    }
}
