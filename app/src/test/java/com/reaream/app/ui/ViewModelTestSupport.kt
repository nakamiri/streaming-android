package com.reaream.app.ui

import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.reaream.app.data.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File

/** A settings store of its own, so no test sees another test's settings or pending writes. */
internal class TestSettingsStore(directory: File) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val repository = SettingsRepository(
        PreferenceDataStoreFactory.create(scope = scope) { File(directory, "settings.preferences_pb") },
    )

    fun close() = scope.cancel()
}

/** Clears [viewModel] the way the activity's end does, so `onCleared` releases its threads and sockets. */
internal fun clearViewModel(viewModel: ViewModel) {
    val store = ViewModelStore()
    ViewModelProvider(store, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = viewModel as T
    })[viewModel.javaClass]
    // Off-device CameraX has no camera implementation to start.
    mockkObject(ProcessCameraProvider.Companion)
    try {
        every { ProcessCameraProvider.getInstance(any()) } returns mockk(relaxed = true)
        store.clear()
    } finally {
        unmockkObject(ProcessCameraProvider.Companion)
    }
}
