package nl.giejay.android.tv.immich.slider

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.navigation.fragment.findNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.giejay.android.tv.immich.api.ApiClient
import nl.giejay.android.tv.immich.api.ApiClientConfig
import nl.giejay.android.tv.immich.shared.prefs.API_KEY
import nl.giejay.android.tv.immich.shared.prefs.DEBUG_MODE
import nl.giejay.android.tv.immich.shared.prefs.DISABLE_SSL_VERIFICATION
import nl.giejay.android.tv.immich.shared.prefs.HOST_NAME
import nl.giejay.android.tv.immich.shared.prefs.PreferenceManager
import nl.giejay.android.tv.immich.shared.util.WhatsAppRecipient
import nl.giejay.android.tv.immich.shared.util.WhatsAppSender
import nl.giejay.android.tv.immich.shared.viewmodel.KeyEventsViewModel
import nl.giejay.mediaslider.config.MediaSliderConfiguration
import nl.giejay.mediaslider.model.SliderItem
import nl.giejay.mediaslider.view.MediaSliderFragment
import nl.giejay.mediaslider.view.MediaSliderView
import nl.giejay.android.tv.immich.ui.UiStyleProvider
import nl.giejay.android.tv.immich.shared.cache.FavoriteCache
import timber.log.Timber

class ImmichMediaSlider : MediaSliderFragment() {

    companion object {
        var pendingOpenedFromRandom: Boolean = false
    }

    private lateinit var apiClient: ApiClient
    private lateinit var config: MediaSliderConfiguration
    private lateinit var keyEvents: KeyEventsViewModel
    private var openedFromRandom: Boolean = false

    @SuppressLint("UnsafeOptInUsageError")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        openedFromRandom = arguments?.let {
            if (it.containsKey("openedFromRandom")) {
                it.getBoolean("openedFromRandom")
            } else {
                val fromRandom = pendingOpenedFromRandom
                pendingOpenedFromRandom = false
                it.putBoolean("openedFromRandom", fromRandom)
                fromRandom
            }
        } ?: false

        this.onAssetFavoriteChanged = { itemHolder, isFavorite ->
            if (view is MediaSliderView) {
                val item = itemHolder.mainItem
                val id = itemHolder.ids().firstOrNull()
                
                if (id != null) {
                    performToggleFavorite(id, item, view)
                }
            }
        }

        Timber.i("Loading ${this.javaClass.simpleName}")

        val bundle = ImmichMediaSliderArgs.fromBundle(requireArguments())
        this.config = bundle.config

        keyEvents = ViewModelProvider(requireActivity())[KeyEventsViewModel::class.java]

        if (config.items.isEmpty()) {
            Toast.makeText(requireContext(), nl.giejay.android.tv.immich.shared.util.Tr.t("No items to play"), Toast.LENGTH_SHORT).show()
            findNavController().popBackStack()
            return
        }

        setupApiClient()

        // Listen for delete button (PROG_RED) normal press events
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                keyEvents.deleteEventTrigger.collect {
                    deleteCurrentItem()
                }
            }
        }

        // Listen for DPAD_UP in Random viewer to jump to the photo's chronological month matrix
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                keyEvents.upEventTrigger.collect {
                    openCurrentAssetDateMatrix()
                }
            }
        }

        setDefaultExoFactory(
            DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(mapOf("x-api-key" to PreferenceManager.get(API_KEY)))
        )

        // photo only + info pill / info panel, styled by the active interface style
        if (view is MediaSliderView) {
            view.enableViewerOverlay(UiStyleProvider.viewerStyle())
            view.onToggleFavoriteRequested = { toggleFavoriteCurrentItem(view) }
            if (nl.giejay.android.tv.immich.shared.util.WhatsAppSender.isConfigured()) {
                view.onSendWhatsAppRequested = { sendCurrentItemToWhatsApp(view) }
            }
        }

        loadMediaSliderView(config)

        val savedIndex = arguments?.getInt("savedSliderIndex", -1) ?: -1
        if (savedIndex in config.items.indices && view is MediaSliderView) {
            view.setCurrentIndex(savedIndex)
        }

        setupKeyInterceptor(view)
    }

    override fun onResume() {
        super.onResume()

        if (FavoriteCache.deletedIds.isNotEmpty()) {
            val filtered = config.items.filter { holder -> holder.ids().none { it in FavoriteCache.deletedIds } }
            if (filtered.size != config.items.size) {
                config.items = filtered
                if (config.items.isEmpty()) {
                    findNavController().popBackStack()
                    return
                }
                (view as? MediaSliderView)?.post {
                    (view as? MediaSliderView)?.setItems(config.items)
                }
            }
        }
        
        // Aplicar cache global a los items del slider
        Timber.d("VISOR: onResume - Aplicando cache a ${config.items.size} items")
        var updatedCount = 0
        
        config.items.forEach { itemHolder ->
            val ids = itemHolder.ids()
            ids.forEach { assetId ->
                val cachedValue = FavoriteCache.overrides[assetId]
                if (cachedValue != null && itemHolder.mainItem.isFavorite != cachedValue) {
                    itemHolder.mainItem.isFavorite = cachedValue
                    updatedCount++
                    Timber.d("VISOR: Item $assetId actualizado desde cache -> $cachedValue")
                }
            }
        }
        
        if (updatedCount > 0) {
            Timber.d("VISOR: Aplicados $updatedCount cambios del cache")
            
            // Forzar actualización visual usando el método correcto
            view?.let { currentView ->
                if (currentView is MediaSliderView) {
                    // Post para asegurar que la vista está lista
                    currentView.post {
                        currentView.updateFavoriteIcon()
                        Timber.d("VISOR: Icono de favorito refrescado")
                    }
                }
            }
        }
    }

    private fun setupApiClient() {
        apiClient = ApiClient.getClient(
            ApiClientConfig(
                PreferenceManager.get(HOST_NAME),
                PreferenceManager.get(API_KEY),
                PreferenceManager.get(DISABLE_SSL_VERIFICATION),
                PreferenceManager.get(DEBUG_MODE)
            )
        )
    }

    private fun setupKeyInterceptor(view: View) {
        if (view is MediaSliderView) {
            view.onLongPressCenterListener = {
                toggleFavoriteCurrentItem(view)
            }
        }
    }

    private fun openCurrentAssetDateMatrix() {
        if (!openedFromRandom) return
        val sliderView = view as? MediaSliderView ?: return
        if (sliderView.isControllerVisible()) return
        val currentPosition = sliderView.getCurrentIndex()
        if (currentPosition !in config.items.indices) return

        val currentHolder = config.items[currentPosition]
        val assetId = currentHolder.ids().firstOrNull() ?: return
        val details = currentHolder.mainItem.details
        val dateMillis = details?.dateMillis
        if (dateMillis == null) {
            Toast.makeText(requireContext(), "Fecha no disponible", Toast.LENGTH_SHORT).show()
            return
        }

        arguments?.putInt("savedSliderIndex", currentPosition)

        val tz = details.timeZoneId?.takeIf { it.isNotBlank() && java.util.TimeZone.getAvailableIDs().contains(it) }
            ?.let { java.util.TimeZone.getTimeZone(it) }
            ?: java.util.TimeZone.getTimeZone("UTC")
        val cal = java.util.Calendar.getInstance(tz).apply { timeInMillis = dateMillis }
        val year = cal.get(java.util.Calendar.YEAR)
        val month = cal.get(java.util.Calendar.MONTH) + 1
        val timeBucket = "%04d-%02d-01T00:00:00.000Z".format(java.util.Locale.US, year, month)

        Timber.d("VISOR: Jumping to date matrix for asset $assetId -> bucket $timeBucket")
        val navigateTo = { focusId: String ->
            findNavController().navigate(
                nl.giejay.android.tv.immich.R.id.photoGridFragment,
                bundleOf(
                    "timeBucket" to timeBucket,
                    "focusAssetId" to focusId
                )
            )
        }
        val client = nl.giejay.android.tv.immich.shared.util.currentApiClient()
        if (currentHolder.mainItem.type != nl.giejay.mediaslider.model.SliderItemType.VIDEO || client == null) {
            navigateTo(assetId)
            return
        }
        // A video that is the motion part of a photo is hidden in the timeline: focus its photo instead
        lifecycleScope.launch {
            val still = withContext(Dispatchers.IO) { client.stillOfLiveVideo(assetId, dateMillis) }
            navigateTo(still?.id ?: assetId)
        }
    }

    private fun toggleFavoriteCurrentItem(view: MediaSliderView) {
        val currentPosition = view.getCurrentIndex()
        
        if (currentPosition in config.items.indices) {
            val currentItemHolder = config.items[currentPosition]
            val assetId = currentItemHolder.ids().firstOrNull()
            
            if (assetId != null) {
                val item = currentItemHolder.mainItem 
                performToggleFavorite(assetId, item, view)
            }
        }
    }

    private enum class RecipientBrowseMode { CHATS, GROUPS, CONTACTS }

    private sealed class PickerRow(val label: String) {
        class Recipient(val recipient: WhatsAppRecipient, val isSelf: Boolean, label: String) : PickerRow(label)
        class Action(val targetMode: RecipientBrowseMode, label: String) : PickerRow(label)
    }

    private fun sendCurrentItemToWhatsApp(view: MediaSliderView) {
        val currentPosition = view.getCurrentIndex()
        if (currentPosition !in config.items.indices) return
        val currentItemHolder = config.items[currentPosition]
        val assetId = currentItemHolder.ids().firstOrNull() ?: return
        val item = currentItemHolder.mainItem

        lifecycleScope.launch(Dispatchers.IO) {
            val chatsResult = try {
                WhatsAppSender.fetchChats(50)
            } catch (e: Exception) {
                arrow.core.Either.Left(e.message ?: "Error de red")
            }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                val initialList = chatsResult.fold(
                    { error ->
                        Timber.w("WhatsApp fetchChats failed: $error")
                        Toast.makeText(requireContext(), "No se pudieron cargar chats recientes ($error)", Toast.LENGTH_SHORT).show()
                        emptyList()
                    },
                    { it }
                )
                showWhatsAppRecipientPicker(assetId, item, initialList)
            }
        }
    }

    private fun buildWhatsAppPickerRows(
        remoteRecipients: List<WhatsAppRecipient>,
        mode: RecipientBrowseMode
    ): List<PickerRow> {
        val rows = mutableListOf<PickerRow>()
        val seenJids = HashSet<String>()

        WhatsAppSender.selfRecipient()?.let { self ->
            seenJids.add(self.jid)
            rows.add(PickerRow.Recipient(self, isSelf = true, label = "⭐ ${self.name}"))
        }

        WhatsAppSender.getPinnedRecipients().forEach { pinned ->
            if (seenJids.add(pinned.jid)) {
                val icon = if (pinned.isGroup) "★ 👥" else "★"
                rows.add(PickerRow.Recipient(pinned, isSelf = false, label = "$icon ${pinned.name}"))
            }
        }

        remoteRecipients.forEach { remote ->
            if (seenJids.add(remote.jid)) {
                val icon = if (remote.isGroup) "👥" else "💬"
                rows.add(PickerRow.Recipient(remote, isSelf = false, label = "$icon ${remote.name}"))
            }
        }

        if (mode != RecipientBrowseMode.CHATS) {
            rows.add(PickerRow.Action(RecipientBrowseMode.CHATS, "← Volver a chats recientes"))
        }
        if (mode != RecipientBrowseMode.GROUPS) {
            rows.add(PickerRow.Action(RecipientBrowseMode.GROUPS, "👥 Ver todos los grupos…"))
        }
        if (mode != RecipientBrowseMode.CONTACTS) {
            rows.add(PickerRow.Action(RecipientBrowseMode.CONTACTS, "📇 Ver toda la agenda de contactos…"))
        }
        return rows
    }

    private fun showWhatsAppRecipientPicker(
        assetId: String,
        item: SliderItem,
        initialRemote: List<WhatsAppRecipient>
    ) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (14 * density).toInt()

        var currentRemote = initialRemote
        var currentMode = RecipientBrowseMode.CHATS
        val rows = buildWhatsAppPickerRows(currentRemote, currentMode).toMutableList()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1C1F26"))
            setPadding(padH, padV, padH, padV)
        }

        val titleView = TextView(ctx).apply {
            text = "Enviar por WhatsApp"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        val subtitleView = TextView(ctx).apply {
            text = "OK: enviar · Mantener OK: fijar / desfijar arriba"
            setTextColor(Color.parseColor("#B0B7C3"))
            textSize = 13f
            setPadding(0, 0, 0, (10 * density).toInt())
        }

        val selectorDrawable = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_selected), ColorDrawable(Color.parseColor("#4D8AB4F8")))
            addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(Color.parseColor("#4D8AB4F8")))
            addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(Color.parseColor("#668AB4F8")))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }

        val listView = ListView(ctx).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            divider = ColorDrawable(Color.parseColor("#2A2F3A"))
            dividerHeight = 1
            selector = selectorDrawable
            setDrawSelectorOnTop(false)
        }

        val adapter = object : ArrayAdapter<PickerRow>(ctx, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (super.getView(position, convertView, parent) as TextView)
                val row = getItem(position)
                tv.text = row?.label.orEmpty()
                tv.setTextColor(
                    when (row) {
                        is PickerRow.Action -> Color.parseColor("#8AB4F8")
                        else -> Color.WHITE
                    }
                )
                tv.textSize = 16f
                tv.setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                return tv
            }
        }
        listView.adapter = adapter

        container.addView(titleView)
        container.addView(subtitleView)
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * density).toInt()
            )
        )

        val dialog = AlertDialog.Builder(ctx)
            .setView(container)
            .create()

        fun refreshRows() {
            rows.clear()
            rows.addAll(buildWhatsAppPickerRows(currentRemote, currentMode))
            adapter.notifyDataSetChanged()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.getOrNull(position)) {
                is PickerRow.Recipient -> {
                    dialog.dismiss()
                    sendAssetToRecipient(assetId, item, row.recipient)
                }
                is PickerRow.Action -> {
                    val targetMode = row.targetMode
                    val loadingMsg = when (targetMode) {
                        RecipientBrowseMode.CHATS -> "Cargando chats recientes…"
                        RecipientBrowseMode.GROUPS -> "Cargando grupos de WhatsApp…"
                        RecipientBrowseMode.CONTACTS -> "Cargando agenda de contactos…"
                    }
                    Toast.makeText(ctx, loadingMsg, Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        val res = try {
                            when (targetMode) {
                                RecipientBrowseMode.CHATS -> WhatsAppSender.fetchChats(50)
                                RecipientBrowseMode.GROUPS -> WhatsAppSender.fetchGroups()
                                RecipientBrowseMode.CONTACTS -> WhatsAppSender.fetchContacts()
                            }
                        } catch (e: Exception) {
                            arrow.core.Either.Left(e.message ?: "Error de red")
                        }
                        withContext(Dispatchers.Main) {
                            if (!isAdded || !dialog.isShowing) return@withContext
                            res.fold(
                                { err ->
                                    Toast.makeText(ctx, "Error cargando lista: $err", Toast.LENGTH_SHORT).show()
                                },
                                { list ->
                                    currentMode = targetMode
                                    currentRemote = list
                                    refreshRows()
                                    listView.setSelection(0)
                                }
                            )
                        }
                    }
                }
                null -> Unit
            }
        }

        listView.setOnItemLongClickListener { _, _, position, _ ->
            val row = rows.getOrNull(position) as? PickerRow.Recipient ?: return@setOnItemLongClickListener false
            if (row.isSelf) {
                Toast.makeText(ctx, "Yo mismo siempre está fijado arriba", Toast.LENGTH_SHORT).show()
                return@setOnItemLongClickListener true
            }
            val nowPinned = WhatsAppSender.togglePinnedRecipient(row.recipient)
            Toast.makeText(
                ctx,
                if (nowPinned) "★ Fijado arriba: ${row.recipient.name}" else "Desfijado: ${row.recipient.name}",
                Toast.LENGTH_SHORT
            ).show()
            refreshRows()
            listView.setSelection(0)
            true
        }

        dialog.show()
        listView.post {
            listView.requestFocus()
            listView.setSelection(0)
        }
    }

    private fun sendAssetToRecipient(assetId: String, item: SliderItem, recipient: WhatsAppRecipient) {
        Toast.makeText(requireContext(), "📤 Enviando a ${recipient.name}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                WhatsAppSender.sendAsset(assetId, item, recipient.jid)
            } catch (e: Exception) {
                arrow.core.Either.Left(e.message ?: "Error de red")
            }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                result.fold(
                    { error ->
                        Toast.makeText(requireContext(), "Error WhatsApp: $error", Toast.LENGTH_LONG).show()
                    },
                    { _ ->
                        Toast.makeText(requireContext(), "✅ Enviada a ${recipient.name}", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    private fun performToggleFavorite(assetId: String, sliderItem: nl.giejay.mediaslider.model.SliderItem, view: MediaSliderView) {
        val newStatus = !sliderItem.isFavorite

        lifecycleScope.launch(Dispatchers.IO) {
            apiClient.toggleFavorite(assetId, newStatus).fold(
                { error -> 
                    withContext(Dispatchers.Main) {
                        Toast.makeText(requireContext(), "Error: $error", Toast.LENGTH_SHORT).show()
                    }
                },
                { _ ->
                    withContext(Dispatchers.Main) {
                        sliderItem.isFavorite = newStatus
                        view.updateFavoriteIcon()
                        
                        val msg = if (newStatus) "❤️ Favorito" else "💔 No Favorito"
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()

                        FavoriteCache.overrides[assetId] = newStatus
                        Timber.d("VISOR: Guardado en FavoriteCache: $assetId -> $newStatus")
                        Timber.d("VISOR: Cache ahora tiene ${FavoriteCache.overrides.size} elementos")
                        
                        setFragmentResult("asset_favorite_changed", bundleOf(
                            "assetId" to assetId,
                            "isFavorite" to newStatus
                        ))
                        
                        Timber.d("VISOR: Evento enviado")
                    }
                }
            )
        }
    }

    private fun deleteCurrentItem() {
        Timber.d("VISOR: deleteCurrentItem() called")
        val view = this@ImmichMediaSlider.view
        if (view !is MediaSliderView) {
            Timber.e("VISOR: View is not MediaSliderView!")
            return
        }

        val currentPosition = view.getCurrentIndex()
        Timber.d("VISOR: Current position: $currentPosition, total items: ${config.items.size}")

        if (currentPosition in config.items.indices) {
            val currentItemHolder = config.items[currentPosition]
            val assetId = currentItemHolder.ids().firstOrNull()
            Timber.d("VISOR: Asset ID: $assetId")

            if (assetId != null) {
                moveToTrash(assetId, currentPosition)
            } else {
                Timber.e("VISOR: Asset ID is null!")
            }
        } else {
            Timber.e("VISOR: Current position not in config.items.indices!")
        }
    }

    private fun moveToTrash(assetId: String, position: Int) {
        Toast.makeText(requireContext(), "🗑️ Enviada a la papelera", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch(Dispatchers.IO) {
            apiClient.moveToTrash(assetId).fold(
                { error ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(requireContext(), "Error: $error", Toast.LENGTH_SHORT).show()
                    }
                },
                { _ ->
                    withContext(Dispatchers.Main) {
                        // Remove from config items by creating a new list without deleted item
                        config.items = config.items.filterIndexed { index, _ -> index != position }

                        // If there are still items, reload slider
                        if (config.items.isNotEmpty()) {
                            view?.let { currentView ->
                                if (currentView is MediaSliderView) {
                                    currentView.post {
                                        currentView.setItems(config.items)
                                    }
                                }
                            }
                        } else {
                            // No more items, go back
                            findNavController().popBackStack()
                        }

                        // Notify global deleted cache + FragmentResult for other views
                        keyEvents.notifyAssetDeleted(assetId)
                        setFragmentResult("asset_deleted", bundleOf("assetId" to assetId))
                    }
                }
            )
        }
    }
}
