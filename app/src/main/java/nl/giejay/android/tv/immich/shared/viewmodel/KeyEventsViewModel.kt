package nl.giejay.android.tv.immich.shared.viewmodel

import android.view.KeyEvent
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import nl.giejay.android.tv.immich.shared.cache.FavoriteCache
import timber.log.Timber

class KeyEventsViewModel : ViewModel() {

    private val keyEventState = MutableStateFlow<KeyEvent?>(null)
    val state: StateFlow<KeyEvent?>
        get() = keyEventState

    // Single-event flow (replay = 0) so opening a screen never replays an old delete press
    private val deleteEventTriggerState = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val deleteEventTrigger: SharedFlow<Unit>
        get() = deleteEventTriggerState

    // Single-event flow for DPAD_UP when not consumed by child views (e.g. MediaSliderView)
    private val upEventTriggerState = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val upEventTrigger: SharedFlow<Unit>
        get() = upEventTriggerState

    private val assetDeletedState = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val assetDeleted: SharedFlow<String>
        get() = assetDeletedState

    fun postKeyEvent(keyEvent: KeyEvent?){
        keyEventState.value = keyEvent
    }

    fun postDeleteEvent() {
        Timber.d("VIEWMODEL: postDeleteEvent called")
        deleteEventTriggerState.tryEmit(Unit)
    }

    fun postUpEvent() {
        upEventTriggerState.tryEmit(Unit)
    }

    fun notifyAssetDeleted(assetId: String) {
        Timber.d("VIEWMODEL: notifyAssetDeleted $assetId")
        FavoriteCache.deletedIds.add(assetId)
        assetDeletedState.tryEmit(assetId)
    }
}