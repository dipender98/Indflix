package com.indstream

import android.content.Context
import android.widget.Toast
import com.indstream.foryou.AppSession
import com.indstream.foryou.ForYouRefresh

object Settings {

    const val KEY_LINK = "https://store.wyzie.io/redeem"

    const val TMDB_LINK = "https://www.themoviedb.org/settings/api"

    private const val PREFS = "indstream_settings"
    private const val KEY = "wyzie_api_key"
    private const val TMDB_KEY = "tmdb_api_key"
    private const val AI_KEY = "ai_api_key"
    private const val AI_KEY_PREFIX = "ai_api_key_"
    private const val AI_MODEL = "ai_model"
    private const val AI_BASE = "ai_base_url"
    private const val AI_MODEL_PREFIX = "ai_model_"
    private const val AI_BASE_PREFIX = "ai_base_"
    private const val AI_PROVIDER = "ai_provider"
    private const val FORYOU_MODE = "foryou_refresh_mode"
    private const val SERVER_OFF_PREFIX = "server_off_"
    private const val CATALOGUE_OFF_PREFIX = "catalogue_off_"
    private const val CATALOGUE_PROVIDER = "catalogue_provider"
    private const val CATALOGUE_ORDER = "catalogue_order"
    private const val STREMIO_NUVIO_ADDONS = "stremio_addons"
    private const val STREMIO_NUVIO_OFF_PREFIX = "stremio_off_"
    private const val SHUFFLE_ROWS = "shuffle_rows"
    private const val WORKER_COUNT = "worker_count"
    private const val PROVIDER_PRIORITY = "provider_priority"
    private const val PROVIDER_PRIORITY_ORDER = "provider_priority_order"
    private const val M3U_ENABLED = "m3u_enabled"
    private const val M3U_SOURCES = "m3u_sources"
    private const val BETTER_POSTERS = "better_posters"
    private const val CLOUDFLARE_DNS = "cloudflare_dns"
    private const val GITHUB_PROXY = "github_proxy"
    private const val BANDWIDTH_LIMIT = "bandwidth_limit_mbps"
    private const val CUSTOM_DNS = "custom_dns"
    private const val CUSTOM_GITHUB_PROXY = "custom_github_proxy"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cached: String? = null

    @Volatile
    private var loaded = false

    fun init(context: Context) {
        appContext = context.applicationContext
        AppSession.attach(context)
        load()
    }

    fun appContextOrNull(): Context? = appContext

    fun apiKey(): String? {
        if (!loaded) load()
        return cached?.takeIf { it.isNotBlank() }
    }

    fun isValidKey(raw: String?): Boolean = normalizeKey(raw).length >= 8

    fun normalizeKey(raw: String?): String = raw?.trim().orEmpty()

    fun save(context: Context, raw: String): Boolean {
        val key = normalizeKey(raw)
        if (key.isNotEmpty() && !isValidKey(key)) return false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, key).apply()
        }
        cached = key
        loaded = true
        appContext = context.applicationContext
        return true
    }

    fun clear(context: Context) {
        save(context, "")
    }

    fun tmdbApiKey(): String? {
        if (!tmdbLoaded) loadTmdb()
        return tmdbCached?.takeIf { it.isNotBlank() }
    }

    fun isValidTmdbKey(raw: String?): Boolean {
        val k = normalizeKey(raw)
        return k.length >= 32 && !k.startsWith("eyJ")
    }

    fun tmdbKeyProblem(raw: String?): String? {
        val k = normalizeKey(raw)
        if (k.isEmpty()) return null
        if (k.startsWith("eyJ")) return "That's the Read Access Token - paste the API Key (v3)"
        if (k.length < 32) return "Key looks too short (need the 32-char API Key)"
        return null
    }

    fun saveTmdb(context: Context, raw: String): Boolean {
        val key = normalizeKey(raw)
        if (key.isNotEmpty() && !isValidTmdbKey(key)) return false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(TMDB_KEY, key).apply()
        }
        tmdbCached = key
        tmdbLoaded = true
        appContext = context.applicationContext
        return true
    }

    fun clearTmdb(context: Context) {
        saveTmdb(context, "")
    }

    private val aiKeys = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var aiModels: Map<String, String> = emptyMap()

    @Volatile
    private var aiBases: Map<String, String> = emptyMap()

    @Volatile
    private var serverOff: Set<String> = emptySet()

    @Volatile
    private var serversLoaded = false

    @Volatile
    private var catalogueOff: Set<String> = emptySet()

    @Volatile
    private var catalogueLoaded = false

    @Volatile
    private var catalogueProviderCached: String? = null

    @Volatile
    private var catalogueProviderLoaded = false

    @Volatile
    private var catalogueOrderCached: List<String> = emptyList()

    @Volatile
    private var catalogueOrderLoaded = false

    @Volatile
    private var stremioNuvioUrls: List<String>? = null

    @Volatile
    private var stremioNuvioOff: Set<String> = emptySet()

    @Volatile
    private var stremioNuvioLoaded = false

    @Volatile
    private var shuffleRowsCached: Boolean? = null

    @Volatile
    private var m3uEnabledCached: Boolean? = null

    @Volatile
    private var m3uSourcesCached: List<String>? = null

    @Volatile
    private var betterPostersCached: Boolean? = null

    @Volatile
    private var cloudflareDnsCached: Boolean? = null

    @Volatile
    private var githubProxyCached: Boolean? = null

    @Volatile
    private var bandwidthLimitCached: Int? = null

    @Volatile
    private var customDnsCached: String? = null

    @Volatile
    private var customGithubProxyCached: String? = null

    @Volatile
    private var aiProviderCached: String? = null

    @Volatile
    private var aiLoaded = false

    fun aiApiKey(provider: String? = null): String? {
        if (!aiLoaded) loadAi()
        val id = provider?.trim()?.takeIf { it.isNotBlank() }
            ?: aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        return aiKeys[id]?.takeIf { it.isNotBlank() }
    }

    fun aiProviderId(): String {
        if (!aiLoaded) loadAi()
        return aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
    }

    fun aiModel(provider: String? = null): String {
        if (!aiLoaded) loadAi()
        val id = provider?.trim()?.takeIf { it.isNotBlank() }
            ?: aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        return aiModels[id].orEmpty()
    }

    fun aiBaseUrl(provider: String? = null): String {
        if (!aiLoaded) loadAi()
        val id = provider?.trim()?.takeIf { it.isNotBlank() }
            ?: aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        return aiBases[id].orEmpty()
    }

    fun saveAi(context: Context, provider: String, rawKey: String, model: String, baseUrl: String) {
        if (!aiLoaded) loadAi()
        val key = normalizeKey(rawKey)
        val id = provider.trim().ifBlank { "openrouter" }
        val cleanModel = model.trim()
        val cleanBase = baseUrl.trim().trimEnd('/')
        val owner = aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(AI_PROVIDER, id)
            if (id == owner) edit.remove(AI_KEY)
            if (key.isBlank()) edit.remove(AI_KEY_PREFIX + id) else edit.putString(AI_KEY_PREFIX + id, key)
            if (cleanModel.isBlank()) edit.remove(AI_MODEL_PREFIX + id)
            else edit.putString(AI_MODEL_PREFIX + id, cleanModel)
            if (cleanBase.isBlank()) edit.remove(AI_BASE_PREFIX + id)
            else edit.putString(AI_BASE_PREFIX + id, cleanBase)
            edit.apply()
        }
        if (key.isBlank()) aiKeys.remove(id) else aiKeys[id] = key
        aiModels = aiModels + (id to cleanModel)
        aiBases = aiBases + (id to cleanBase)
        aiProviderCached = id
        aiLoaded = true
        appContext = context.applicationContext
    }

    fun clearAi(context: Context, provider: String? = null) {
        if (!aiLoaded) loadAi()
        val id = provider?.trim()?.takeIf { it.isNotBlank() }
            ?: aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        val owner = aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(AI_KEY_PREFIX + id)
                .remove(AI_MODEL_PREFIX + id)
                .remove(AI_BASE_PREFIX + id)
            if (id == owner) edit.remove(AI_MODEL).remove(AI_BASE).remove(AI_KEY)
            edit.apply()
        }
        aiKeys.remove(id)
        aiModels = aiModels - id
        aiBases = aiBases - id
        aiLoaded = true
        appContext = context.applicationContext
    }

    @Volatile
    private var forYouModeCached: String? = null

    @Volatile
    private var forYouModeLoaded = false

    fun forYouRefreshMode(): ForYouRefresh.Mode {
        if (!forYouModeLoaded) loadForYouMode()
        return ForYouRefresh.Mode.from(forYouModeCached)
    }

    fun saveForYouRefreshMode(context: Context, mode: ForYouRefresh.Mode) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(FORYOU_MODE, mode.id).apply()
        }
        forYouModeCached = mode.id
        forYouModeLoaded = true
        appContext = context.applicationContext
    }

    private fun loadForYouMode() {
        val ctx = appContext ?: return
        forYouModeCached = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FORYOU_MODE, "").orEmpty()
        }.getOrDefault("")
        forYouModeLoaded = true
    }

    private fun loadAi() {
        val ctx = appContext ?: return
        runCatching {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            aiProviderCached = prefs.getString(AI_PROVIDER, "").orEmpty()
            aiKeys.clear()
            val models = HashMap<String, String>()
            val bases = HashMap<String, String>()
            prefs.all.forEach { (name, value) ->
                val text = (value as? String).orEmpty()
                when {
                    name.startsWith(AI_KEY_PREFIX) -> if (text.isNotBlank()) {
                        aiKeys[name.removePrefix(AI_KEY_PREFIX)] = text
                    }
                    name.startsWith(AI_MODEL_PREFIX) -> models[name.removePrefix(AI_MODEL_PREFIX)] = text
                    name.startsWith(AI_BASE_PREFIX) && name != AI_BASE -> bases[name.removePrefix(AI_BASE_PREFIX)] = text
                }
            }
            val owner = aiProviderCached?.takeIf { it.isNotBlank() } ?: "openrouter"
            if (!models.containsKey(owner)) models[owner] = prefs.getString(AI_MODEL, "").orEmpty()
            if (!bases.containsKey(owner)) bases[owner] = prefs.getString(AI_BASE, "").orEmpty()
            aiModels = models
            aiBases = bases
            val legacy = prefs.getString(AI_KEY, "").orEmpty()
            if (legacy.isNotBlank()) aiKeys.putIfAbsent(owner, legacy)
        }
        aiLoaded = true
    }

    fun serverEnabled(id: String): Boolean {
        if (!serversLoaded) loadServers()
        return !serverOff.contains(id)
    }

    fun saveServerEnabled(context: Context, id: String, on: Boolean) {
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (on) edit.remove(SERVER_OFF_PREFIX + id)
            else edit.putBoolean(SERVER_OFF_PREFIX + id, true)
            edit.apply()
        }
        serverOff = if (on) serverOff - id else serverOff + id
        serversLoaded = true
        appContext = context.applicationContext
    }

    fun saveAllServersEnabled(context: Context, ids: Collection<String>, on: Boolean) {
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            ids.forEach { id ->
                if (on) edit.remove(SERVER_OFF_PREFIX + id)
                else edit.putBoolean(SERVER_OFF_PREFIX + id, true)
            }
            edit.apply()
        }
        serverOff = if (on) serverOff - ids else serverOff + ids
        serversLoaded = true
        appContext = context.applicationContext
    }

    fun resetAllServers(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            prefs.all.keys.filter { it.startsWith(SERVER_OFF_PREFIX) }.forEach { edit.remove(it) }
            edit.apply()
        }
        serverOff = emptySet()
        serversLoaded = true
        appContext = context.applicationContext
    }

    private fun loadServers() {
        val ctx = appContext ?: return
        serverOff = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
                .filter { (name, value) -> name.startsWith(SERVER_OFF_PREFIX) && value == true }
                .map { (name, _) -> name.removePrefix(SERVER_OFF_PREFIX) }
                .toSet()
        }.getOrDefault(emptySet())
        serversLoaded = true
    }

    fun catalogueEnabled(id: String): Boolean {
        if (!catalogueLoaded) loadCatalogue()
        return !catalogueOff.contains(id)
    }

    fun saveCatalogueEnabled(context: Context, id: String, on: Boolean) {
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (on) edit.remove(CATALOGUE_OFF_PREFIX + id)
            else edit.putBoolean(CATALOGUE_OFF_PREFIX + id, true)
            edit.apply()
        }
        catalogueOff = if (on) catalogueOff - id else catalogueOff + id
        catalogueLoaded = true
        appContext = context.applicationContext
    }

    fun saveAllCatalogueEnabled(context: Context, ids: Collection<String>, on: Boolean) {
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            ids.forEach { id ->
                if (on) edit.remove(CATALOGUE_OFF_PREFIX + id)
                else edit.putBoolean(CATALOGUE_OFF_PREFIX + id, true)
            }
            edit.apply()
        }
        catalogueOff = if (on) catalogueOff - ids else catalogueOff + ids
        catalogueLoaded = true
        appContext = context.applicationContext
    }

    private fun loadCatalogue() {
        val ctx = appContext
        catalogueOff = if (ctx == null) emptySet() else runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
                .filter { (name, value) -> name.startsWith(CATALOGUE_OFF_PREFIX) && value == true }
                .map { (name, _) -> name.removePrefix(CATALOGUE_OFF_PREFIX) }
                .toSet()
        }.getOrDefault(emptySet())
        catalogueLoaded = true
    }

    fun catalogueOrder(): List<String> {
        if (!catalogueOrderLoaded) loadCatalogueOrder()
        return catalogueOrderCached
    }

    fun saveCatalogueOrder(context: Context, keys: Collection<String>) {
        val clean = keys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (clean.isEmpty()) edit.remove(CATALOGUE_ORDER)
            else edit.putString(CATALOGUE_ORDER, clean.joinToString("\n"))
            edit.apply()
        }
        catalogueOrderCached = clean
        catalogueOrderLoaded = true
        appContext = context.applicationContext
    }

    private fun loadCatalogueOrder() {
        val ctx = appContext
        catalogueOrderCached = if (ctx == null) emptyList() else runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CATALOGUE_ORDER, "").orEmpty()
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        }.getOrDefault(emptyList())
        catalogueOrderLoaded = true
    }

    fun catalogueProvider(): String {
        if (!catalogueProviderLoaded) loadCatalogueProvider()
        return catalogueProviderCached?.takeIf { it.isNotBlank() } ?: Catalogue.Provider.PREFERRED
    }

    fun saveCatalogueProvider(context: Context, provider: Catalogue.Provider) {
        val id = provider.id
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(CATALOGUE_PROVIDER, id).apply()
        }
        catalogueProviderCached = id
        catalogueProviderLoaded = true
        appContext = context.applicationContext
    }

    private fun loadCatalogueProvider() {
        val ctx = appContext
        catalogueProviderCached = if (ctx == null) "" else runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(CATALOGUE_PROVIDER, "").orEmpty()
        }.getOrDefault("")
        catalogueProviderLoaded = true
    }

    fun stremioNuvioAddonUrls(): List<String> {
        if (!stremioNuvioLoaded) loadStremioNuvio()
        return stremioNuvioUrls ?: StremioNuvioAddons.DEFAULT_URLS
    }

    fun stremioNuvioAddonEnabled(url: String): Boolean {
        if (!stremioNuvioLoaded) loadStremioNuvio()
        return !stremioNuvioOff.contains(url)
    }

    fun saveStremioNuvioAddons(context: Context, urls: Collection<String>) {
        if (!stremioNuvioLoaded) loadStremioNuvio()
        val clean = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val keep = clean.toSet()
        val removedDisabled = stremioNuvioOff - keep
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(STREMIO_NUVIO_ADDONS, clean.joinToString("\n"))
            removedDisabled.forEach { edit.remove(STREMIO_NUVIO_OFF_PREFIX + it) }
            edit.apply()
        }
        stremioNuvioUrls = clean
        stremioNuvioOff = stremioNuvioOff - removedDisabled
        stremioNuvioLoaded = true
        appContext = context.applicationContext
    }

    fun saveStremioNuvioAddonEnabled(context: Context, url: String, on: Boolean) {
        if (!stremioNuvioLoaded) loadStremioNuvio()
        runCatching {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (on) edit.remove(STREMIO_NUVIO_OFF_PREFIX + url)
            else edit.putBoolean(STREMIO_NUVIO_OFF_PREFIX + url, true)
            edit.apply()
        }
        stremioNuvioOff = if (on) stremioNuvioOff - url else stremioNuvioOff + url
        stremioNuvioLoaded = true
        appContext = context.applicationContext
    }

    private fun loadStremioNuvio() {
        val ctx = appContext ?: return
        runCatching {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            stremioNuvioUrls = if (!prefs.contains(STREMIO_NUVIO_ADDONS)) {
                StremioNuvioAddons.DEFAULT_URLS
            } else {
                prefs.getString(STREMIO_NUVIO_ADDONS, "").orEmpty()
                    .split('\n')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
            }
            stremioNuvioOff = prefs.all
                .filter { (name, value) -> name.startsWith(STREMIO_NUVIO_OFF_PREFIX) && value == true }
                .map { (name, _) -> name.removePrefix(STREMIO_NUVIO_OFF_PREFIX) }
                .toSet()
        }
        stremioNuvioLoaded = true
    }

    fun m3uEnabled(): Boolean {
        if (m3uEnabledCached == null) loadM3uEnabled()
        return m3uEnabledCached == true
    }

    fun saveM3uEnabled(context: Context, on: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(M3U_ENABLED, on).apply()
        }
        m3uEnabledCached = on
        appContext = context.applicationContext
    }

    fun m3uSources(): List<String> {
        if (m3uSourcesCached == null) loadM3uSources()
        return m3uSourcesCached ?: M3uPlaylists.DEFAULT_SOURCES
    }

    fun saveM3uSources(context: Context, urls: Collection<String>) {
        val clean = urls.mapNotNull { M3uPlaylists.normalizeSource(it) }.distinct()
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(M3U_SOURCES, clean.joinToString("\n")).apply()
        }
        m3uSourcesCached = clean
        appContext = context.applicationContext
    }

    private fun loadM3uEnabled() {
        val ctx = appContext ?: return
        m3uEnabledCached = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(M3U_ENABLED, false)
        }.getOrDefault(false)
    }

    private fun loadM3uSources() {
        val ctx = appContext ?: return
        m3uSourcesCached = runCatching {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.contains(M3U_SOURCES)) {
                M3uPlaylists.DEFAULT_SOURCES
            } else {
                prefs.getString(M3U_SOURCES, "").orEmpty()
                    .split('\n')
                    .mapNotNull { M3uPlaylists.normalizeSource(it) }
                    .distinct()
            }
        }.getOrDefault(M3uPlaylists.DEFAULT_SOURCES)
    }

    fun shuffleRows(): Boolean {
        if (shuffleRowsCached == null) {
            val ctx = appContext
            shuffleRowsCached = ctx?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getBoolean(SHUFFLE_ROWS, false)
                }.getOrDefault(false)
            } ?: false
        }
        return shuffleRowsCached == true
    }

    fun saveShuffleRows(context: Context, on: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(SHUFFLE_ROWS, on).apply()
        }
        shuffleRowsCached = on
        appContext = context.applicationContext
    }

    fun betterPostersEnabled(): Boolean {
        if (betterPostersCached == null) {
            val ctx = appContext
            betterPostersCached = ctx?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getBoolean(BETTER_POSTERS, true)
                }.getOrDefault(true)
            } ?: true
        }
        return betterPostersCached == true
    }

    const val PRIORITY_AUTO = "auto"
    const val PRIORITY_DEFAULT = "moviebox"
    private const val PRIORITY_LAYOUT = "provider_priority_layout"
    private const val PRIORITY_LAYOUT_VERSION = 2

    @Volatile
    private var providerPriorityOrderCached: List<String>? = null

    fun providerPriorityOrder(): List<String> {
        val valid = ServerFarm.allServers.map { it.id }
        providerPriorityOrderCached?.let { cached ->
            return (cached.filter { it in valid } + valid).distinct()
        }
        val prefs = appContext?.let {
            runCatching { it.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull()
        }
        val savedOrder = prefs?.getString(PROVIDER_PRIORITY_ORDER, null).orEmpty()
        val legacy = prefs?.getString(PROVIDER_PRIORITY, null).orEmpty()
        val parsed = savedOrder.split(',').map { it.trim() }.filter { it in valid }
        val seed = when {
            parsed.isNotEmpty() -> parsed
            legacy in valid -> listOf(legacy)
            else -> defaultProviderPriorityOrder()
        }
        val clean = (seed + valid).distinct().filter { it in valid }
        val migrated = prefs?.let { moveMultiMoviesToMiddleOnce(it, clean) } ?: clean
        if (appContext != null) providerPriorityOrderCached = migrated
        return migrated
    }

    fun defaultProviderPriorityOrder(): List<String> {
        val valid = ServerFarm.allServers.map { it.id }
        return moveMultiMoviesToMiddle((listOf(PRIORITY_DEFAULT) + valid).distinct().filter { it in valid })
    }

    private fun moveMultiMoviesToMiddle(order: List<String>): List<String> {
        if ("multimovies" !in order) return order
        val without = order.filter { it != "multimovies" }
        val middle = without.size / 2
        return (without.take(middle) + "multimovies" + without.drop(middle)).distinct()
    }

    private fun moveMultiMoviesToMiddleOnce(
        prefs: android.content.SharedPreferences,
        order: List<String>,
    ): List<String> {
        if (prefs.getInt(PRIORITY_LAYOUT, 0) >= PRIORITY_LAYOUT_VERSION) return order
        val migrated = moveMultiMoviesToMiddle(order)
        runCatching {
            prefs.edit()
                .putString(PROVIDER_PRIORITY_ORDER, migrated.joinToString(","))
                .putString(PROVIDER_PRIORITY, migrated.firstOrNull() ?: PRIORITY_DEFAULT)
                .putInt(PRIORITY_LAYOUT, PRIORITY_LAYOUT_VERSION)
                .apply()
        }
        return migrated
    }

    fun providerPriority(): String = providerPriorityOrder().firstOrNull() ?: PRIORITY_DEFAULT

    fun saveProviderPriorityOrder(context: Context, ids: List<String>) {
        val valid = ServerFarm.allServers.map { it.id }
        val clean = (ids.filter { it in valid } + valid).distinct()
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(PROVIDER_PRIORITY_ORDER, clean.joinToString(","))
                .putString(PROVIDER_PRIORITY, clean.firstOrNull() ?: PRIORITY_DEFAULT)
                .putInt(PRIORITY_LAYOUT, PRIORITY_LAYOUT_VERSION)
                .apply()
        }
        providerPriorityOrderCached = clean
        appContext = context.applicationContext
    }

    fun saveProviderPriority(context: Context, id: String) {
        val order = providerPriorityOrder().toMutableList()
        order.remove(id)
        order.add(0, id)
        saveProviderPriorityOrder(context, order)
    }

    @Volatile
    private var workerCountCached: Int? = null

    fun workerCount(): Int {
        if (workerCountCached == null) {
            val ctx = appContext
            val raw = ctx?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getInt(WORKER_COUNT, 8)
                }.getOrDefault(8)
            } ?: 8
            workerCountCached = raw.takeIf { it in setOf(4, 8, 12, 16) } ?: 8
        }
        return workerCountCached ?: 8
    }

    fun saveWorkerCount(context: Context, count: Int) {
        val clean = count.takeIf { it in setOf(4, 8, 12, 16) } ?: 8
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(WORKER_COUNT, clean).apply()
        }
        workerCountCached = clean
        appContext = context.applicationContext
    }

    fun saveBetterPostersEnabled(context: Context, on: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(BETTER_POSTERS, on).apply()
        }
        betterPostersCached = on
        appContext = context.applicationContext
    }

    fun cloudflareDnsEnabled(): Boolean {
        if (cloudflareDnsCached == null) {
            cloudflareDnsCached = appContext?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getBoolean(CLOUDFLARE_DNS, false)
                }.getOrDefault(false)
            } ?: false
        }
        return cloudflareDnsCached == true
    }

    fun saveCloudflareDns(context: Context, on: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(CLOUDFLARE_DNS, on).apply()
        }
        cloudflareDnsCached = on
        appContext = context.applicationContext
    }

    fun githubProxyEnabled(): Boolean {
        if (githubProxyCached == null) {
            githubProxyCached = appContext?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getBoolean(GITHUB_PROXY, false)
                }.getOrDefault(false)
            } ?: false
        }
        return githubProxyCached == true
    }

    fun saveGithubProxy(context: Context, on: Boolean) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(GITHUB_PROXY, on).apply()
        }
        githubProxyCached = on
        appContext = context.applicationContext
    }

    fun bandwidthLimitMbps(): Int {
        if (bandwidthLimitCached == null) {
            bandwidthLimitCached = appContext?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getInt(BANDWIDTH_LIMIT, 2)
                }.getOrDefault(2)
            } ?: 2
        }
        val value = bandwidthLimitCached ?: 2
        return if (value <= 0 || value >= 20) 0 else value
    }

    fun saveBandwidthLimit(context: Context, mbps: Int) {
        val clean = if (mbps <= 0 || mbps >= 20) 0 else mbps
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(BANDWIDTH_LIMIT, clean).apply()
        }
        bandwidthLimitCached = clean
        appContext = context.applicationContext
    }

    fun customDns(): String {
        if (customDnsCached == null) {
            customDnsCached = appContext?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(CUSTOM_DNS, "").orEmpty()
                }.getOrDefault("")
            } ?: ""
        }
        return customDnsCached.orEmpty()
    }

    fun saveCustomDns(context: Context, raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isNotEmpty() && !clean.startsWith("http://") && !clean.startsWith("https://")) return false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(CUSTOM_DNS, clean).apply()
        }
        customDnsCached = clean
        appContext = context.applicationContext
        CloudflareDns.clearCache()
        return true
    }

    fun customGithubProxy(): String {
        if (customGithubProxyCached == null) {
            customGithubProxyCached = appContext?.let {
                runCatching {
                    it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(CUSTOM_GITHUB_PROXY, "").orEmpty()
                }.getOrDefault("")
            } ?: ""
        }
        return customGithubProxyCached.orEmpty()
    }

    fun saveCustomGithubProxy(context: Context, raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isNotEmpty() && !clean.startsWith("http://") && !clean.startsWith("https://")) return false
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(CUSTOM_GITHUB_PROXY, clean).apply()
        }
        customGithubProxyCached = clean
        appContext = context.applicationContext
        return true
    }

    @Volatile
    private var tmdbCached: String? = null

    @Volatile
    private var tmdbLoaded = false

    private fun loadTmdb() {
        val ctx = appContext ?: return
        tmdbCached = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TMDB_KEY, "").orEmpty()
        }.getOrDefault("")
        tmdbLoaded = true
    }

    @Volatile
    private var wyzieFailureNotified = false

    fun notifyWyzieFailed(reason: String) {
        val ctx = appContext ?: return
        synchronized(this) {
            if (wyzieFailureNotified) return
            wyzieFailureNotified = true
        }
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(ctx, "Wyzie subtitles failed ($reason) - using built-in", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun load() {
        val ctx = appContext ?: return
        cached = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "").orEmpty()
        }.getOrDefault("")
        loaded = true
    }
    fun openSettings(context: Context) = SettingsUi.open(context)
}
