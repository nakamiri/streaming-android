package com.reaream.app.data

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/** Works on the app's real token store: the app on the device is signed out of YouTube afterwards. */
@RunWith(AndroidJUnit4::class)
class YouTubeTokenStoreTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** What a restore onto another device leaves behind: the store file without the key that encrypted it. */
    @Test
    fun storeWhoseKeystoreKeyIsGoneOpensSignedOutAndUsable() {
        // An earlier failed run can leave a store that only the app's own opening repairs.
        YouTubeAuthManager(context)
        signedInStore().edit().putString("access_token", "token").putString("channel_name", "before").commit()
        assertNotNull(YouTubeAuthManager(context).account.value)
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)

        val reopened = YouTubeAuthManager(context)

        assertNull(reopened.account.value)
        assertNull(reopened.getChannelName())
        reopened.setChannelName("after")
        assertEquals("after", YouTubeAuthManager(context).getChannelName())
    }

    /** The store as the app opens it. */
    private fun signedInStore() = EncryptedSharedPreferences.create(
        context,
        "youtube_auth",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}
