package com.reaream.app.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/** Works on the app's real token store: the app on the device is signed out of YouTube afterwards. */
@RunWith(AndroidJUnit4::class)
class YouTubeTokenStoreTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // Other tests open the same stores, so this one starts from and leaves them empty.
    @Before
    @After
    fun clearStores() {
        // dji_camera shares the master key that the test deletes.
        for (name in listOf(YOUTUBE_PREFS, DJI_PREFS)) {
            // commit() waits for the app's pending apply(), which would otherwise write the file back after the delete.
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteSharedPreferences(name)
        }
    }

    /** What a restore onto another device leaves behind: the store file without the key that encrypted it. */
    @Test
    fun storeWhoseKeystoreKeyIsGoneOpensSignedOutAndUsable() {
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
        YOUTUBE_PREFS,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    private companion object {
        const val YOUTUBE_PREFS = "youtube_auth"
        const val DJI_PREFS = "dji_camera"
    }
}
