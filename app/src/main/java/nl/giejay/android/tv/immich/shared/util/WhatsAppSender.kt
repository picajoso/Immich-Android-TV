package nl.giejay.android.tv.immich.shared.util

import arrow.core.Either
import nl.giejay.android.tv.immich.BuildConfig
import nl.giejay.android.tv.immich.api.ApiClientFactory
import nl.giejay.android.tv.immich.api.util.ApiUtil
import nl.giejay.android.tv.immich.shared.prefs.API_KEY
import nl.giejay.android.tv.immich.shared.prefs.DEBUG_MODE
import nl.giejay.android.tv.immich.shared.prefs.DISABLE_SSL_VERIFICATION
import nl.giejay.android.tv.immich.shared.prefs.PreferenceManager
import nl.giejay.mediaslider.model.MetaDataType
import nl.giejay.mediaslider.model.SliderItem
import nl.giejay.mediaslider.model.SliderItemType
import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class WhatsAppRecipient(
    val jid: String,
    val name: String,
    val isGroup: Boolean = false,
    val isPinned: Boolean = false
)

object WhatsAppSender {

    private const val PREF_PINNED_RECIPIENTS = "whatsapp_pinned_recipients"

    private val gowaClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun isConfigured(): Boolean =
        BuildConfig.GOWA_URL.isNotBlank() && BuildConfig.GOWA_PHONE.isNotBlank()

    fun selfRecipient(): WhatsAppRecipient? =
        BuildConfig.GOWA_PHONE.takeIf { it.isNotBlank() }?.let { phone ->
            val jid = if (phone.contains("@")) phone else "$phone@s.whatsapp.net"
            WhatsAppRecipient(jid = jid, name = "Yo mismo", isGroup = false, isPinned = true)
        }

    fun getPinnedRecipients(): List<WhatsAppRecipient> {
        val raw = PreferenceManager.sharedPreference.getString(PREF_PINNED_RECIPIENTS, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val jid = obj.optString("jid").trim()
                    val name = obj.optString("name").trim()
                    if (jid.isNotBlank() && name.isNotBlank()) {
                        add(
                            WhatsAppRecipient(
                                jid = jid,
                                name = name,
                                isGroup = obj.optBoolean("isGroup", jid.endsWith("@g.us")),
                                isPinned = true
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to parse pinned WhatsApp recipients")
            emptyList()
        }
    }

    fun togglePinnedRecipient(recipient: WhatsAppRecipient): Boolean {
        val current = getPinnedRecipients().toMutableList()
        val existingIdx = current.indexOfFirst { it.jid == recipient.jid }
        val nowPinned: Boolean
        if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            nowPinned = false
        } else {
            current.add(recipient.copy(isPinned = true))
            nowPinned = true
        }
        val arr = JSONArray()
        current.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("jid", item.jid)
                    put("name", item.name)
                    put("isGroup", item.isGroup)
                }
            )
        }
        PreferenceManager.sharedPreference.edit()
            .putString(PREF_PINNED_RECIPIENTS, arr.toString())
            .apply()
        return nowPinned
    }

    fun fetchChats(limit: Int = 50): Either<String, List<WhatsAppRecipient>> =
        fetchRecipientList("/chats?limit=$limit", skipArchived = true)

    fun fetchContacts(): Either<String, List<WhatsAppRecipient>> =
        fetchRecipientList("/user/my/contacts", skipArchived = false)
            .map { list -> list.sortedBy { it.name.lowercase(Locale.getDefault()) } }

    fun fetchGroups(): Either<String, List<WhatsAppRecipient>> =
        fetchRecipientList("/user/my/groups", skipArchived = false)
            .map { list -> list.sortedBy { it.name.lowercase(Locale.getDefault()) } }

    private fun fetchRecipientList(
        path: String,
        skipArchived: Boolean
    ): Either<String, List<WhatsAppRecipient>> {
        if (BuildConfig.GOWA_URL.isBlank()) {
            return Either.Left("GOWA no configurado")
        }
        val req = gowaRequestBuilder(path).get().build()
        gowaClient.newCall(req).execute().use { resp ->
            val raw = resp.body()?.string().orEmpty()
            if (!resp.isSuccessful) {
                return Either.Left(parseErrorMessage(raw, resp.code()))
            }
            return try {
                val data = JSONObject(raw)
                    .optJSONObject("results")
                    ?.optJSONArray("data")
                    ?: JSONArray()
                val seen = HashSet<String>()
                val list = buildList {
                    for (i in 0 until data.length()) {
                        val obj = data.optJSONObject(i) ?: continue
                        val jid = obj.optString("jid").ifBlank { obj.optString("JID") }.trim()
                        if (jid.isBlank() || jid == "status@broadcast" || !seen.add(jid)) continue
                        if (skipArchived && obj.optBoolean("archived", false)) continue
                        val rawName = obj.optString("name").ifBlank { obj.optString("Name") }.trim()
                        val displayName = rawName.ifBlank { jid.substringBefore("@") }
                        add(
                            WhatsAppRecipient(
                                jid = jid,
                                name = displayName,
                                isGroup = jid.endsWith("@g.us"),
                                isPinned = false
                            )
                        )
                    }
                }
                Either.Right(list)
            } catch (e: Exception) {
                Timber.w(e, "Failed parsing GOWA recipient list from $path")
                Either.Left(e.message ?: "Error al leer lista de WhatsApp")
            }
        }
    }

    fun sendAsset(
        assetId: String,
        item: SliderItem,
        targetPhone: String = BuildConfig.GOWA_PHONE
    ): Either<String, Unit> {
        if (!isConfigured()) {
            return Either.Left("GOWA not configured")
        }

        val isVideo = item.type == SliderItemType.VIDEO
        val sourceUrl = if (isVideo) {
            ApiUtil.getFileUrl(assetId, "VIDEO")
        } else {
            ApiUtil.getThumbnailUrl(assetId, "preview")
        } ?: return Either.Left("Missing asset URL")

        val immichClient = ApiClientFactory.getClient(
            PreferenceManager.get(DISABLE_SSL_VERIFICATION),
            PreferenceManager.get(API_KEY),
            PreferenceManager.get(DEBUG_MODE)
        )

        val mediaBytes = immichClient.newCall(Request.Builder().url(sourceUrl).build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                return Either.Left("Immich HTTP ${resp.code()}")
            }
            resp.body()?.bytes() ?: return Either.Left("Empty media body")
        }

        val endpoint = if (isVideo) "/send/video" else "/send/image"
        val fieldName = if (isVideo) "video" else "image"
        val fileName = if (isVideo) "$assetId.mp4" else "$assetId.jpg"
        val mimeType = MediaType.parse(if (isVideo) "video/mp4" else "image/jpeg")

        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("phone", targetPhone.ifBlank { BuildConfig.GOWA_PHONE })
            .addFormDataPart(fieldName, fileName, RequestBody.create(mimeType, mediaBytes))

        buildCaption(item)?.let { caption ->
            bodyBuilder.addFormDataPart("caption", caption)
        }

        val req = gowaRequestBuilder(endpoint)
            .post(bodyBuilder.build())
            .build()

        gowaClient.newCall(req).execute().use { resp ->
            val raw = resp.body()?.string().orEmpty()
            Timber.d("GOWA response ${resp.code()}: $raw")
            if (!resp.isSuccessful) {
                return Either.Left(parseErrorMessage(raw, resp.code()))
            }
        }
        return Either.Right(Unit)
    }

    private fun gowaRequestBuilder(path: String): Request.Builder {
        val gowaUrl = BuildConfig.GOWA_URL.trimEnd('/') + path
        val reqBuilder = Request.Builder().url(gowaUrl)
        if (BuildConfig.GOWA_DEVICE_ID.isNotBlank()) {
            reqBuilder.addHeader("X-Device-Id", BuildConfig.GOWA_DEVICE_ID)
        }
        if (BuildConfig.GOWA_USER.isNotBlank() && BuildConfig.GOWA_PASSWORD.isNotBlank()) {
            reqBuilder.addHeader("Authorization", Credentials.basic(BuildConfig.GOWA_USER, BuildConfig.GOWA_PASSWORD))
        }
        return reqBuilder
    }

    private fun parseErrorMessage(raw: String, code: Int): String {
        return try {
            JSONObject(raw).optString("message").ifBlank { "HTTP $code" }
        } catch (_: Exception) {
            "HTTP $code"
        }
    }

    private fun buildCaption(item: SliderItem): String? {
        val parts = mutableListOf<String>()
        val details = item.details
        val dateMillis = details?.dateMillis
        if (dateMillis != null) {
            val tz = details.timeZoneId?.takeIf { it.isNotBlank() && TimeZone.getAvailableIDs().contains(it) }
                ?.let { TimeZone.getTimeZone(it) }
                ?: TimeZone.getDefault()
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).apply { timeZone = tz }
            parts.add(fmt.format(Date(dateMillis)))
        } else {
            item.metaData[MetaDataType.DATE]?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        }
        val place = listOfNotNull(
            (details?.city ?: item.metaData[MetaDataType.CITY])?.takeIf { it.isNotBlank() },
            (details?.country ?: item.metaData[MetaDataType.COUNTRY])?.takeIf { it.isNotBlank() }
        ).joinToString(", ")
        if (place.isNotBlank()) parts.add(place)
        item.metaData[MetaDataType.PEOPLE]?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString(" · ").takeIf { it.isNotBlank() }
    }
}
