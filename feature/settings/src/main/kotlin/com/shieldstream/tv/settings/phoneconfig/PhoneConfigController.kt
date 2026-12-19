package com.shieldstream.tv.settings.phoneconfig

import com.shieldstream.tv.domain.ApiKeysRepository
import com.shieldstream.tv.domain.ApiService
import com.shieldstream.tv.domain.KeyCheck
import com.shieldstream.tv.domain.SettingsRepository
import com.shieldstream.tv.domain.SourceProvider
import com.shieldstream.tv.domain.OpenCatalogProviders
import com.shieldstream.tv.domain.StremioAddons
import com.shieldstream.tv.domain.mapConcurrent
import com.shieldstream.tv.model.AppLanguage
import com.shieldstream.tv.model.SubtitlePreference
import com.shieldstream.tv.settings.SetupAudioPreference
import com.shieldstream.tv.strings.R as StringsR
import com.shieldstream.tv.strings.Texts
import com.shieldstream.tv.strings.keyNameResource
import com.shieldstream.tv.strings.sectionResource
import com.shieldstream.tv.strings.titleResource
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

enum class PhoneConfigMode { EDIT, SETUP }

@Serializable
data class PhoneOptionDto(val id: String, val title: String)

@Serializable
data class PhoneKeyDto(
    val service: String,
    val title: String,
    val keyLabel: String,
    val helpUrl: String,
    val configured: Boolean,
    val last4: String? = null,
    val required: Boolean,
)

@Serializable
data class PhoneProviderGroupDto(
    val title: String,
    val providers: List<String>,
    val enabled: Boolean,
)

@Serializable
data class PhoneAddonDto(
    val id: String,
    val title: String,
    val valid: Boolean,
    val detail: String? = null,
    val logoUrl: String? = null,
    val enabled: Boolean = true,
)

@Serializable
data class PhoneAddonBackupDto(
    val version: Int = 1,
    val manifests: List<String>,
    val disabledAddonIds: List<String> = emptyList(),
    val openMoviesEnabled: Boolean = true,
)

@Serializable
data class PhoneAddonInstallDto(val manifestUrl: String)

@Serializable
data class PhoneAddonUpdateDto(
    val id: String? = null,
    val value: String? = null,
    val remove: Boolean = false,
    val test: Boolean = false,
)

@Serializable
data class PhonePreferencesDto(
    val lightweightUi: Boolean,
    val experimentalSubtitleSync: Boolean,
    val autoNextEpisode: Boolean,
)

@Serializable
data class PhoneSetupDto(
    val audio: String,
    val subtitles: String,
    val complete: Boolean,
)

@Serializable
data class PhoneConfigDto(
    val language: String,
    val debrid: String,
    val debridOptions: List<PhoneOptionDto>,
    val keys: List<PhoneKeyDto>,
    val providerGroups: List<PhoneProviderGroupDto>,
    val preferences: PhonePreferencesDto,
    val addons: List<PhoneAddonDto>,
    val setup: PhoneSetupDto? = null,
    val openMoviesEnabled: Boolean = true,
)

@Serializable
data class PhoneKeyUpdateDto(
    val service: String,
    val value: String? = null,
    val remove: Boolean = false,
)

@Serializable
data class PhoneConfigUpdateDto(
    val debrid: String,
    val providers: List<String>,
    val lightweightUi: Boolean,
    val experimentalSubtitleSync: Boolean,
    val autoNextEpisode: Boolean,
    val keys: List<PhoneKeyUpdateDto> = emptyList(),
    val addons: List<PhoneAddonUpdateDto> = emptyList(),
    val language: String? = null,
    val audio: String? = null,
    val subtitles: String? = null,
    val disabledAddonIds: List<String>? = null,
    val openMoviesEnabled: Boolean? = null,
)

sealed interface PhoneConfigUpdateResult {
    data class Success(val config: PhoneConfigDto) : PhoneConfigUpdateResult
    data class ValidationFailed(val errors: Map<String, String>) : PhoneConfigUpdateResult
}

class PhoneConfigController @Inject constructor(
    private val apiKeys: ApiKeysRepository,
    private val settings: SettingsRepository,
    private val texts: Texts,
) {
    private var selectedSetupLanguage: AppLanguage? = null
    private val addonTestResults = mutableMapOf<String, String>()

    // Only the explicit, authenticated backup endpoint exposes manifest URLs.
    // Other service keys are never included in the exported document.
    suspend fun installAddon(manifestUrl: String, mode: PhoneConfigMode = PhoneConfigMode.EDIT): PhoneConfigUpdateResult {
        val candidate = StremioAddons.parse(manifestUrl).singleOrNull()
        if (candidate == null || !candidate.isValid)
            return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:0" to "URL del manifest no válida."))
        val current = StremioAddons.parse(apiKeys.keys.value[ApiService.AIOSTREAMS].orEmpty())
        if (current.none { it.id == candidate.id }) {
            if (current.size >= 32) return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:0" to "Máximo de 32 addons."))
            when (val result = apiKeys.check(ApiService.AIOSTREAMS, candidate.manifestUrl)) {
                is KeyCheck.Invalid -> return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:0" to result.message))
                is KeyCheck.Valid -> addonTestResults[candidate.id] = result.detail ?: "Manifest compatible"
            }
            apiKeys.set(ApiService.AIOSTREAMS, StremioAddons.serialize(current + candidate))
        }
        val persisted = StremioAddons.parse(apiKeys.keys.value[ApiService.AIOSTREAMS].orEmpty())
        if (persisted.none { it.id == candidate.id })
            return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:0" to "El addon no se ha guardado en la TV."))
        settings.setDisabledAddonIds(settings.disabledAddonIds.first() - candidate.id)
        settings.setSourceProviders(settings.sourceProviders.first() + SourceProvider.AIOSTREAMS)
        return PhoneConfigUpdateResult.Success(snapshot(mode))
    }

    suspend fun backupAddons(): PhoneAddonBackupDto {
        val addons = StremioAddons.parse(apiKeys.keys.value[ApiService.AIOSTREAMS].orEmpty()).filter { it.isValid }
        val disabled = settings.disabledAddonIds.first()
        return PhoneAddonBackupDto(
            manifests = addons.map { it.manifestUrl },
            disabledAddonIds = addons.filter { it.id in disabled }.map { it.id },
            openMoviesEnabled = settings.openMoviesEnabled.first(),
        )
    }

    suspend fun restoreAddons(
        backup: PhoneAddonBackupDto,
        mode: PhoneConfigMode = PhoneConfigMode.EDIT,
    ): PhoneConfigUpdateResult {
        require(backup.version == 1 && backup.manifests.size <= 32 && backup.disabledAddonIds.size <= 32) {
            "Copia de addons no compatible."
        }
        val imported = backup.manifests.mapIndexed { index, value ->
            val addon = StremioAddons.parse(value).singleOrNull()
            if (addon == null || !addon.isValid) {
                return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:$index" to "Manifest no válido."))
            }
            addon
        }.distinctBy { it.id }
        val current = StremioAddons.parse(apiKeys.keys.value[ApiService.AIOSTREAMS].orEmpty())
        val existingIds = current.map { it.id }.toSet()
        val added = imported.filter { it.id !in existingIds }
        require(current.size + added.size <= 32) { "Máximo de 32 addons." }
        for ((index, addon) in added.withIndex()) {
            when (val result = apiKeys.check(ApiService.AIOSTREAMS, addon.manifestUrl)) {
                is KeyCheck.Valid -> Unit
                is KeyCheck.Invalid -> return PhoneConfigUpdateResult.ValidationFailed(mapOf("addon:$index" to result.message))
            }
        }
        val merged = current + added
        if (added.isNotEmpty()) apiKeys.set(ApiService.AIOSTREAMS, StremioAddons.serialize(merged))
        val importedIds = imported.map { it.id }.toSet()
        val disabled = settings.disabledAddonIds.first()
        settings.setDisabledAddonIds((disabled - importedIds) + backup.disabledAddonIds.filter { it in importedIds })
        settings.setOpenMoviesEnabled(backup.openMoviesEnabled)
        if (merged.isNotEmpty()) settings.setSourceProviders(settings.sourceProviders.first() + SourceProvider.AIOSTREAMS)
        return PhoneConfigUpdateResult.Success(snapshot(mode))
    }

    suspend fun snapshot(mode: PhoneConfigMode = PhoneConfigMode.EDIT): PhoneConfigDto {
        val keys = apiKeys.keys.value
        val debrid = settings.debridService.first()
        val enabledProviders = settings.sourceProviders.first()
        val disabledAddons = settings.disabledAddonIds.first()
        val setup = if (mode == PhoneConfigMode.SETUP) {
            PhoneSetupDto(
                audio = when {
                    settings.spanishOnlySources.first() -> SetupAudioPreference.SPANISH_ONLY
                    settings.spanishFirst.first() -> SetupAudioPreference.SPANISH
                    else -> SetupAudioPreference.ORIGINAL
                }.name,
                subtitles = settings.subtitlePreference.first().name,
                complete = setupComplete(keys),
            )
        } else {
            null
        }
        val addons = StremioAddons.parse(keys[ApiService.AIOSTREAMS].orEmpty())
        val metadata = addons.mapConcurrent { addon ->
            runCatching { apiKeys.addonMetadata(addon.manifestUrl) }.getOrNull()
        }
        return PhoneConfigDto(
            language = (if (mode == PhoneConfigMode.SETUP) selectedSetupLanguage ?: settings.language else settings.language).name.lowercase(),
            debrid = debrid.name,
            debridOptions = emptyList(),
            keys = ApiService.entries
                .filter { !it.isDebrid && (mode == PhoneConfigMode.EDIT || it != ApiService.AIOSTREAMS) }
                .map { service ->
                    val key = keys[service]
                    PhoneKeyDto(
                        service = service.name,
                        title = texts.get(service.titleResource),
                        keyLabel = texts.get(service.keyNameResource),
                        helpUrl = service.url,
                        configured = !key.isNullOrBlank(),
                        last4 = key?.takeLast(4),
                        required = service.required,
                    )
                },
            providerGroups = OpenCatalogProviders.groups.map { group ->
                PhoneProviderGroupDto(
                    title = OpenCatalogProviders.groupName(group) + " · contenido abierto verificado",
                    providers = group.map { it.name },
                    enabled = group.all { it in enabledProviders },
                )
            },
            preferences = PhonePreferencesDto(
                lightweightUi = settings.lightweightUi.first(),
                experimentalSubtitleSync = settings.experimentalSubtitleSync.first(),
                autoNextEpisode = settings.autoNextEpisode.first(),
            ),
            addons = addons.mapIndexed { index, addon ->
                PhoneAddonDto(
                    id = addon.id,
                    title = metadata[index]?.name?.takeUnless { it.isBlank() } ?: addon.host,
                    valid = addon.isValid,
                    detail = addonTestResults[addon.id],
                    logoUrl = metadata[index]?.logoUrl?.takeUnless { it.isBlank() },
                    enabled = addon.id !in disabledAddons,
                )
            },
            setup = setup,
            openMoviesEnabled = settings.openMoviesEnabled.first(),
        )
    }

    suspend fun update(
        request: PhoneConfigUpdateDto,
        mode: PhoneConfigMode = PhoneConfigMode.EDIT,
    ): PhoneConfigUpdateResult {
        val debrid = settings.debridService.first()
        val providers = request.providers.map { it.toEnum<SourceProvider>() }.toSet()
        // A fresh configuration may not have any addon yet.
        require(request.keys.map { it.service }.distinct().size == request.keys.size) {
            texts.get(StringsR.string.settings_phone_config_invalid_request)
        }
        val setupChanges = if (mode == PhoneConfigMode.SETUP) {
            Triple(
                request.language?.toEnum<AppLanguage>(),
                request.audio?.toEnum<SetupAudioPreference>(),
                request.subtitles?.toEnum<SubtitlePreference>(),
            )
        } else {
            require(request.language == null && request.audio == null && request.subtitles == null) {
                texts.get(StringsR.string.settings_phone_config_invalid_request)
            }
            null
        }

        val changes = request.keys.map { change ->
            val service = change.service.toEnum<ApiService>()
            require(!service.isDebrid) { texts.get(StringsR.string.settings_phone_config_invalid_request) }
            Triple(service, change.value?.trim(), change.remove)
        }
        val errors = linkedMapOf<String, String>()
        for ((service, value, remove) in changes) {
            val required = service.required
            when {
                remove && required -> errors[service.name] = texts.get(StringsR.string.settings_phone_config_required_key)
                remove && value != null -> errors[service.name] = texts.get(StringsR.string.settings_phone_config_invalid_request)
                !remove && value != null && value.isEmpty() -> errors[service.name] = texts.get(StringsR.string.settings_phone_config_key_required)
            }
        }
        val updatedAddons = StremioAddons.parse(apiKeys.keys.value[ApiService.AIOSTREAMS].orEmpty()).toMutableList()
        request.addons.forEachIndexed { index, change ->
            val errorKey = "addon:$index"
            val value = change.value?.trim()
            val existingIndex = change.id?.let { id -> updatedAddons.indexOfFirst { it.id == id } } ?: -1
            when {
                change.id != null && existingIndex < 0 -> errors[errorKey] = texts.get(StringsR.string.settings_phone_config_invalid_request)
                change.remove && (change.id == null || value != null) ->
                    errors[errorKey] = texts.get(StringsR.string.settings_phone_config_invalid_request)
                change.test && (change.id == null || change.remove || value != null) ->
                    errors[errorKey] = texts.get(StringsR.string.settings_phone_config_invalid_request)
                !change.remove && !change.test && value.isNullOrEmpty() ->
                    errors[errorKey] = texts.get(StringsR.string.settings_phone_config_key_required)
            }
            if (errors.containsKey(errorKey)) return@forEachIndexed
            if (change.remove) {
                updatedAddons.removeAt(existingIndex)
                change.id?.let { addonTestResults.remove(it) }
                return@forEachIndexed
            }
            if (change.test) {
                val addon = updatedAddons[existingIndex]
                when (val result = apiKeys.check(ApiService.AIOSTREAMS, addon.manifestUrl)) {
                    is KeyCheck.Valid -> addonTestResults[addon.id] =
                        result.detail ?: texts.get(StringsR.string.settings_connected)
                    is KeyCheck.Invalid -> {
                        addonTestResults.remove(addon.id)
                        errors[errorKey] = result.message
                    }
                }
                return@forEachIndexed
            }

            val candidate = StremioAddons.parse(value.orEmpty()).singleOrNull()
            if (candidate == null || !candidate.isValid) {
                errors[errorKey] = texts.get(StringsR.string.settings_phone_config_one_manifest)
                return@forEachIndexed
            }
            if (updatedAddons.any { it.id == candidate.id && it.id != change.id }) {
                errors[errorKey] = texts.get(StringsR.string.settings_phone_config_addon_exists)
                return@forEachIndexed
            }
            when (val result = apiKeys.check(ApiService.AIOSTREAMS, candidate.manifestUrl)) {
                is KeyCheck.Valid -> {
                    change.id?.let { addonTestResults.remove(it) }
                    if (change.id == null) {
                        updatedAddons += candidate
                    } else {
                        updatedAddons[existingIndex] = candidate
                    }
                }
                is KeyCheck.Invalid -> errors[errorKey] = result.message
            }
        }
        if (errors.isNotEmpty()) return PhoneConfigUpdateResult.ValidationFailed(errors)

        for ((service, value, remove) in changes) {
            if (remove || value == null) continue
            when (val result = apiKeys.check(service, value)) {
                is KeyCheck.Valid -> Unit
                is KeyCheck.Invalid -> errors[service.name] = result.message
            }
        }
        if (errors.isNotEmpty()) return PhoneConfigUpdateResult.ValidationFailed(errors)

        if (request.keys.isEmpty() && request.addons.isNotEmpty() && request.addons.all { it.test }) {
            return PhoneConfigUpdateResult.Success(snapshot(mode))
        }
        for ((service, value, remove) in changes) {
            when {
                remove -> apiKeys.set(service, null)
                value != null -> apiKeys.set(service, value)
            }
        }
        if (request.addons.any { !it.test }) {
            apiKeys.set(ApiService.AIOSTREAMS, StremioAddons.serialize(updatedAddons))
        }
        val openProviders = if (mode == PhoneConfigMode.SETUP) settings.sourceProviders.first().intersect(OpenCatalogProviders.supported)
            else providers.intersect(OpenCatalogProviders.supported)
        settings.setSourceProviders(openProviders + if (updatedAddons.isNotEmpty()) setOf(SourceProvider.AIOSTREAMS) else emptySet())
        request.disabledAddonIds?.let { ids -> settings.setDisabledAddonIds(ids.toSet().intersect(updatedAddons.map { it.id }.toSet())) }
        request.openMoviesEnabled?.let { settings.setOpenMoviesEnabled(it) }
        settings.setLightweightUi(request.lightweightUi)
        settings.setExperimentalSubtitleSync(request.experimentalSubtitleSync)
        settings.setAutoNextEpisode(request.autoNextEpisode)
        if (setupChanges != null) {
            val (language, audio, subtitles) = setupChanges
            if (language != null) {
                settings.setLanguage(language)
                selectedSetupLanguage = language
            }
            if (audio != null) {
                settings.setSpanishOnlySources(audio == SetupAudioPreference.SPANISH_ONLY)
                settings.setSpanishFirst(audio != SetupAudioPreference.ORIGINAL)
            }
            if (subtitles != null) settings.setSubtitlePreference(subtitles)
        }
        return PhoneConfigUpdateResult.Success(snapshot(mode))
    }

    private fun setupComplete(keys: Map<ApiService, String?>): Boolean =
        !keys[ApiService.TMDB].isNullOrBlank()

    private inline fun <reified T : Enum<T>> String.toEnum(): T =
        enumValues<T>().firstOrNull { it.name == this }
            ?: throw IllegalArgumentException(texts.get(StringsR.string.settings_phone_config_invalid_request))
}
