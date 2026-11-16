package nl.giejay.android.tv.immich.assets

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.setFragmentResultListener
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.VerticalGridPresenter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.giejay.android.tv.immich.album.AlbumDetailsFragmentDirections
import nl.giejay.android.tv.immich.api.model.Asset
import nl.giejay.android.tv.immich.api.util.ApiUtil
import nl.giejay.android.tv.immich.card.Card
import nl.giejay.android.tv.immich.home.HomeFragmentDirections
import nl.giejay.android.tv.immich.shared.fragment.VerticalCardGridFragment
import nl.giejay.android.tv.immich.shared.prefs.*
import nl.giejay.android.tv.immich.shared.util.toCard
import nl.giejay.android.tv.immich.shared.util.toSliderItems
import nl.giejay.mediaslider.util.LoadMore
import nl.giejay.mediaslider.config.MediaSliderConfiguration
import nl.giejay.android.tv.immich.shared.cache.FavoriteCache
import timber.log.Timber

abstract class GenericAssetFragment : VerticalCardGridFragment<Asset>() {
    protected lateinit var currentFilter: ContentType
    protected lateinit var currentSort: PhotosOrder

    /** Photo grids that return a title here use the redesigned tile grid + date pill. */
    open val gridTitle: String? get() = null

    override val usePhotoTiles: Boolean get() = gridTitle != null
    override val photoGridTitle: String get() = nl.giejay.android.tv.immich.shared.util.Tr.t(gridTitle ?: "")

    override fun onCreate(savedInstanceState: Bundle?) {
        val sortingKey = getSortingKey()
        val filterKey = getFilterKey()
        currentSort = PreferenceManager.get(sortingKey)
        currentFilter = PreferenceManager.get(filterKey)
        if (PreferenceManager.get(SHOW_ONLY_VIDEOS)) {
            currentFilter = ContentType.VIDEO
        }

        
        super.onCreate(savedInstanceState)
        
        val cols = try {
            PreferenceManager.get(GRID_COLUMN_COUNT)
        } catch (e: Exception) { 4 }
        
        (gridPresenter as? VerticalGridPresenter)?.numberOfColumns = cols
        
        PreferenceManager.subscribeMultiple(listOf(sortingKey, filterKey, GRID_COLUMN_COUNT)) { state ->
            if(state[sortingKey.key()] != currentSort || state[filterKey.key()] != currentFilter){
                clearState()
                currentSort = state[sortingKey.key()] as PhotosOrder
                currentFilter = state[filterKey.key()] as ContentType
                fetchInitialItems()
            }
        }

        // Listener para actualizaciones inmediatas (cuando el fragmento sobrevive)
        setFragmentResultListener("asset_favorite_changed") { _, bundle ->
            val assetId = bundle.getString("assetId")
            val isFavorite = bundle.getBoolean("isFavorite")

            if (assetId != null) {
                Timber.d("GenericAsset: Evento recibido $assetId -> $isFavorite")

                // 1. Guardar en cache global (persiste entre destrucciones)
                FavoriteCache.overrides[assetId] = isFavorite

                // 2. Actualizar vista inmediatamente si está disponible
                updateCardInAdapter(assetId, isFavorite)

                // 3. Actualizar memoria (lista de assets)
                updateAssetInMemory(assetId, isFavorite)
            }
        }

        // Listener para borrado de assets (cuando se borra desde el visor)
        setFragmentResultListener("asset_deleted") { _, bundle ->
            val assetId = bundle.getString("assetId")
            if (assetId != null) {
                Timber.d("GenericAsset: Asset borrado $assetId")
                FavoriteCache.deletedIds.add(assetId)
                removeAssetEverywhere(assetId)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                keyEvents.deleteEventTrigger.collect {
                    deleteFocusedAsset()
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                keyEvents.assetDeleted.collect { assetId ->
                    removeAssetEverywhere(assetId)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        
        // Aplicar cache global al volver (crucial cuando el fragmento se recrea o vuelve del visor)
        Timber.d("GenericAsset: onResume - Aplicando cache global")
        applyDeletedCacheToAdapter()
        applyGlobalCacheToAdapter()
    }

    private fun deleteFocusedAsset() {
        val grid = gridView ?: return
        if (!grid.hasFocus()) return
        val pos = grid.selectedPosition
        if (pos !in 0 until adapter.size()) return
        val card = adapter.get(pos) as? Card ?: return
        val assetId = card.id

        Toast.makeText(requireContext(), "🗑️ Enviada a la papelera", Toast.LENGTH_SHORT).show()
        ioScope.launch {
            apiClient.moveToTrash(assetId).fold(
                { error ->
                    withContext(Dispatchers.Main) {
                        if (isAdded) {
                            Toast.makeText(requireContext(), "Error: $error", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                { _ ->
                    withContext(Dispatchers.Main) {
                        keyEvents.notifyAssetDeleted(assetId)
                        if (isAdded) {
                            removeAssetEverywhere(assetId)
                        }
                    }
                }
            )
        }
    }

    protected fun removeAssetEverywhere(assetId: String) {
        val removed = removeCardFromAdapter(assetId)
        removeAssetFromMemory(assetId)
        if (removed && usePhotoTiles) {
            refreshFocusedCardAfterRemoval()
        }
    }

    private fun refreshFocusedCardAfterRemoval() {
        view?.post {
            if (!isAdded) return@post
            val size = adapter.size()
            if (size == 0) {
                updateDatePill(null, null)
            } else {
                val pos = (gridView?.selectedPosition ?: currentSelectedIndex).coerceIn(0, size - 1)
                currentSelectedIndex = pos
                (adapter.get(pos) as? Card)?.let { onCardFocused(it, pos) }
            }
        }
    }

    private fun applyDeletedCacheToAdapter() {
        if (FavoriteCache.deletedIds.isEmpty()) return
        var anyRemoved = false
        for (assetId in FavoriteCache.deletedIds.toList()) {
            if (removeCardFromAdapter(assetId)) {
                anyRemoved = true
            }
            removeAssetFromMemory(assetId)
        }
        if (anyRemoved && usePhotoTiles) {
            refreshFocusedCardAfterRemoval()
        }
    }
    
    /**
     * Actualiza un Card en el adaptador visual
     */
    protected fun updateCardInAdapter(assetId: String, isFavorite: Boolean) {
        if (adapter == null || adapter.size() == 0) {
            Timber.d("GenericAsset: Adaptador no disponible para actualizar")
            return
        }
        
        val count = adapter.size()
        for (i in 0 until count) {
            val item = adapter.get(i)
            if (item is Card && item.id == assetId) {
                item.isFavorite = isFavorite
                (adapter as? ArrayObjectAdapter)?.notifyArrayItemRangeChanged(i, 1)
                Timber.d("GenericAsset: Card actualizado en adaptador en posición $i")
                return
            }
        }
        
        Timber.d("GenericAsset: Card $assetId no encontrado en adaptador")
    }
    
    /**
     * Actualiza un Asset en la memoria (lista assets)
     */
    protected fun updateAssetInMemory(assetId: String, isFavorite: Boolean) {
        val index = assets.indexOfFirst { it.id == assetId }
        if (index != -1) {
            val mutable = assets.toMutableList()
            mutable[index] = mutable[index].copy(isFavorite = isFavorite)
            assets = mutable
            Timber.d("GenericAsset: Asset actualizado en memoria en índice $index")
        }
    }

    /**
     * Elimina un Card del adaptador visual
     */
    private fun removeCardFromAdapter(assetId: String): Boolean {
        if (adapter == null || adapter.size() == 0) {
            return false
        }

        val count = adapter.size()
        for (i in 0 until count) {
            val item = adapter.get(i)
            if (item is Card && item.id == assetId) {
                (adapter as? ArrayObjectAdapter)?.removeItems(i, 1)
                Timber.d("GenericAsset: Card eliminado del adaptador en posición $i")
                return true
            }
        }
        return false
    }

    /**
     * Elimina un Asset de la memoria (lista de assets)
     */
    private fun removeAssetFromMemory(assetId: String) {
        if (assets.any { it.id == assetId }) {
            assets = assets.filterNot { it.id == assetId }
        }
        assetsStillToRender.removeAll { it.id == assetId }
    }

    /**
     * Aplica el cache global de favoritos al adaptador
     * Se ejecuta en onResume para capturar cambios hechos en otras pantallas
     */
    private fun applyGlobalCacheToAdapter() {
        if (FavoriteCache.overrides.isEmpty()) {
            Timber.d("GenericAsset: Cache global vacío")
            return
        }
        
        if (adapter == null || adapter.size() == 0) {
            Timber.d("GenericAsset: Adaptador no disponible")
            return
        }
        
        var updatedCount = 0
        val count = adapter.size()
        
        for (i in 0 until count) {
            val item = adapter.get(i) ?: continue
            
            if (item is Card) {
                val cachedValue = FavoriteCache.overrides[item.id]
                if (cachedValue != null && item.isFavorite != cachedValue) {
                    item.isFavorite = cachedValue
                    (adapter as? ArrayObjectAdapter)?.notifyArrayItemRangeChanged(i, 1)
                    updatedCount++
                }
            }
        }
        
        if (updatedCount > 0) {
            Timber.d("GenericAsset: Aplicados $updatedCount cambios del cache global")
        }
        
        // También actualizar memoria
        applyGlobalCacheToMemory()
    }
    
    /**
     * Aplica el cache global a la lista de assets en memoria
     */
    private fun applyGlobalCacheToMemory() {
        if (assets.isEmpty() || FavoriteCache.overrides.isEmpty()) return
        
        if (assets is MutableList) {
            var updatedCount = 0
            for (i in assets.indices) {
                val asset = assets[i]
                val cachedValue = FavoriteCache.overrides[asset.id]
                if (cachedValue != null && asset.isFavorite != cachedValue) {
                    (assets as MutableList)[i] = asset.copy(isFavorite = cachedValue)
                    updatedCount++
                }
            }
            if (updatedCount > 0) {
                Timber.d("GenericAsset: Aplicados $updatedCount cambios a memoria")
            }
        }
    }

    override fun filterItems(items: List<Asset>): List<Asset> {
        return items.filter {
            it.id !in FavoriteCache.deletedIds &&
                (currentFilter == ContentType.ALL || it.type.lowercase() == currentFilter.toString().lowercase())
        }
    }

    open fun getSortingKey(): EnumByTitlePref<PhotosOrder>{
        return ALL_ASSETS_SORTING
    }

    open fun getFilterKey(): EnumByTitlePref<ContentType>{
        return FILTER_CONTENT_TYPE
    }

    override fun sortItems(items: List<Asset>): List<Asset> {
        return items.sortedWith(currentSort.sort)
    }

    override fun onCardFocused(card: Card, index: Int) {
        if (!usePhotoTiles) return
        // adapter order normally equals the order of `assets`; fall back to a lookup by id
        val asset = assets.getOrNull(index)?.takeIf { it.id == card.id }
            ?: assets.firstOrNull { it.id == card.id }
        updateDatePill(
            asset?.let { it.exifInfo?.dateTimeOriginal ?: it.fileModifiedAt },
            asset?.exifInfo?.city,
            asset?.exifInfo?.timeZone
        )
    }

    override fun setData(assets: List<Asset>) {
        super.setData(assets)
        // first batch: show the date of the first photo until the user moves the focus
        if (usePhotoTiles && isDatePillEmpty()) {
            this.assets.firstOrNull()?.let { first ->
                updateDatePill(first.exifInfo?.dateTimeOriginal ?: first.fileModifiedAt, first.exifInfo?.city, first.exifInfo?.timeZone)
            }
        }
    }

    override fun onItemSelected(card: Card, indexOf: Int) {
        // no use case yet
    }

    open fun showMediaCount(): Boolean {
        return false
    }

    override fun openPopUpMenu() {
        findNavController().navigate(
            HomeFragmentDirections.actionGlobalToSettingsDialog("generic_asset_settings")
        )
    }

    /** Opens the viewer on the first photo and starts the slideshow (Favorites: "Slideshow"). */
    protected fun startSlideshow() {
        val first = adapter.get(0) as? Card ?: return
        nl.giejay.mediaslider.config.MediaSliderConfiguration.autoStartSlideshow = true
        onItemClicked(first)
    }

    override fun onItemClicked(card: Card) {
        val toSliderItems = assets.toSliderItems(keepOrder = true, mergePortrait = false)
        val loadMore: LoadMore = suspend {
            val moreAssets = loadMoreAssets()
            // also load the data in the overview
            setDataOnMain(moreAssets)
            moreAssets.toSliderItems(true, false)
        }

        nl.giejay.android.tv.immich.slider.ImmichMediaSlider.pendingOpenedFromRandom = (this is RandomAssetsFragment)

        findNavController().navigate(
            AlbumDetailsFragmentDirections.actionToPhotoSlider(
                MediaSliderConfiguration(
                    toSliderItems.indexOfFirst { it.ids().contains(card.id) },
                    PreferenceManager.get(SLIDER_INTERVAL),
                    PreferenceManager.get(SLIDER_ONLY_USE_THUMBNAILS),
                    isVideoSoundEnable = true,
                    toSliderItems,
                    loadMore,
                    { item -> manualUpdatePosition(this.assets.indexOfFirst { item.ids().contains(it.id) }) },
                    animationSpeedMillis = PreferenceManager.get(SLIDER_ANIMATION_SPEED),
                    maxCutOffHeight = PreferenceManager.get(SLIDER_MAX_CUT_OFF_HEIGHT),
                    maxCutOffWidth = PreferenceManager.get(SLIDER_MAX_CUT_OFF_WIDTH),
                    transformation = PreferenceManager.get(SLIDER_GLIDE_TRANSFORMATION),
                    debugEnabled = PreferenceManager.get(DEBUG_MODE),
                    enableSlideAnimation = PreferenceManager.get(SCREENSAVER_ANIMATE_ASSET_SLIDE),
                    gradiantOverlay = false,
                    metaDataConfig = PreferenceManager.getAllMetaData(MetaDataScreen.VIEWER)
                )
            )
        )
    }

    override fun getBackgroundPicture(it: Asset): String? {
        val showBackground = PreferenceManager.get(nl.giejay.android.tv.immich.shared.prefs.LOAD_BACKGROUND_IMAGE)
        if (!showBackground) return null
        return ApiUtil.getFileUrl(it.id, "IMAGE")
    }

    override fun createCard(a: Asset): Card {
        return a.toCard()
    }
}
