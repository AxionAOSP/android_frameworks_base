/*
 * Copyright (C) 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.ax

import android.Manifest.permission.BIND_QUICK_SETTINGS_TILE
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ResolveInfoFlags
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.IDeviceIdleController
import android.os.Looper
import android.os.PowerWhitelistManager
import android.os.Process
import android.os.RemoteException
import android.os.ServiceManager
import android.os.UserHandle
import android.service.quicksettings.IQSService
import android.service.quicksettings.IQSTileService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.view.WindowManager.LayoutParams.TYPE_QS_DIALOG
import android.view.WindowManagerGlobal
import com.android.axion.platform.AxFeatureState
import com.android.axion.platform.AxPlatformFeature
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.qs.QSTile
import com.android.systemui.qs.external.CustomTile
import com.android.systemui.qs.external.CustomTileStatePersister
import com.android.systemui.qs.external.TileServiceKey
import com.android.systemui.qs.pipeline.data.repository.InstalledTilesComponentRepository
import com.android.systemui.qs.pipeline.domain.interactor.CurrentTilesInteractor
import com.android.systemui.settings.DisplayTracker
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.util.kotlin.isComponentActuallyEnabled
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import org.json.JSONArray
import org.json.JSONObject

@SysUISingleton
class AxCustomTileController @Inject constructor(
    private val context: Context,
    @Main private val mainHandler: Handler,
    private val stateManager: AxPlatformStateManager,
    private val installedTilesRepository: InstalledTilesComponentRepository,
    private val currentTilesInteractor: CurrentTilesInteractor,
    private val customTileStatePersister: CustomTileStatePersister,
    private val activityStarter: ActivityStarter,
    private val keyguardStateController: KeyguardStateController,
    private val displayTracker: DisplayTracker,
) {

    private data class TileMeta(
        val spec: String,
        val component: ComponentName,
        val userId: Int,
        val defaultLabel: String,
        val iconRes: Int,
        val defaultIcon: Icon?,
        val isActiveTile: Boolean,
    )

    private val catalogPrefs by lazy {
        context.getSharedPreferences(PREFS_CATALOG, Context.MODE_PRIVATE)
    }
    private val entries = ConcurrentHashMap<String, TileMeta>()
    private val labelCache = ConcurrentHashMap<String, String>()
    private val remoteSessions = HashMap<String, RemoteSession>()
    private val shadeMirrors = HashMap<String, ShadeMirror>()
    private val clientListeningSpecs = HashMap<String, Set<String>>()
    @Volatile private var currentStockCustomSpecs: Set<String> = emptySet()

    @Volatile
    var supportedCustomSpecs: List<String> = emptyList()
        private set

    fun loadCachedForUser(
        userId: Int,
        userContext: Context,
        stockCustomSpecs: Set<String>,
    ): List<String> {
        currentStockCustomSpecs = stockCustomSpecs
        val bySpec = LinkedHashMap<String, TileMeta>()

        val rawJson = catalogPrefs.getString("user_$userId", null)
        if (!rawJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(rawJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val spec = obj.optString("spec")
                    if (spec in stockCustomSpecs) continue
                    val component = AxPlatformFeature.parseCustomComponent(spec) ?: continue
                    val label = obj.optString("label").ifBlank { component.shortClassName }
                    val iconRes = obj.optInt("iconRes", 0)
                    val icon =
                        if (iconRes != 0) Icon.createWithResource(component.packageName, iconRes)
                        else null
                    val isActive = obj.optBoolean("active", false)
                    bySpec[spec] =
                        TileMeta(
                            spec = spec,
                            component = component,
                            userId = userId,
                            defaultLabel = label,
                            iconRes = iconRes,
                            defaultIcon = icon,
                            isActiveTile = isActive,
                        )
                }
            }
        }

        val currentShadeTiles = currentTilesInteractor.currentTiles.value
        for (model in currentShadeTiles) {
            val spec = model.spec.spec
            if (!AxPlatformFeature.isCustomFeature(spec) || spec in stockCustomSpecs) continue
            if (bySpec.containsKey(spec)) continue
            val component = AxPlatformFeature.parseCustomComponent(spec) ?: continue
            val label = model.tile.state.label?.toString()?.takeIf { it.isNotBlank() }
                ?: component.shortClassName
            bySpec[spec] =
                TileMeta(
                    spec = spec,
                    component = component,
                    userId = userId,
                    defaultLabel = label,
                    iconRes = 0,
                    defaultIcon = null,
                    isActiveTile = false,
                )
        }

        val cachedList = bySpec.values.sortedBy { it.defaultLabel.lowercase() }
        applyCatalog(userId, cachedList)
        return supportedCustomSpecs
    }

    fun discoverForUser(
        userId: Int,
        userContext: Context,
        stockCustomSpecs: Set<String>,
    ): List<String> {
        currentStockCustomSpecs = stockCustomSpecs
        val pm = userContext.packageManager
        val fromRepo = installedTilesRepository.getInstalledTilesServiceInfos(userId)
        val serviceInfos =
            if (fromRepo.isNotEmpty()) {
                fromRepo
            } else {
                queryInstalledTileServices(pm, userId)
            }

        val discovered = ArrayList<TileMeta>(serviceInfos.size)
        val validLabelKeys = HashSet<String>(serviceInfos.size)
        for (info in serviceInfos) {
            val component = info.componentName
            val spec = AxPlatformFeature.customFeature(component)
            if (spec in stockCustomSpecs) continue
            if (component.packageName == SYSTEMUI_PKG && !info.exported) continue
            val iconRes = if (info.icon != 0) info.icon else info.applicationInfo.icon
            val labelKey =
                "$userId:${component.flattenToShortString()}:${info.labelRes}:${info.nonLocalizedLabel}:$iconRes"
            validLabelKeys.add(labelKey)
            val label =
                labelCache[labelKey]
                    ?: runCatching { info.loadLabel(pm).toString().trim() }
                        .getOrDefault("")
                        .ifEmpty {
                            runCatching { info.applicationInfo.loadLabel(pm).toString().trim() }
                                .getOrDefault(component.shortClassName)
                        }
                        .also { labelCache[labelKey] = it }
            val defaultIcon =
                if (iconRes != 0) {
                    Icon.createWithResource(component.packageName, iconRes)
                } else {
                    null
                }
            val isActiveTile =
                info.metaData?.getBoolean(TileService.META_DATA_ACTIVE_TILE, false) == true
            discovered.add(
                TileMeta(
                    spec = spec,
                    component = component,
                    userId = userId,
                    defaultLabel = label,
                    iconRes = iconRes,
                    defaultIcon = defaultIcon,
                    isActiveTile = isActiveTile,
                )
            )
        }
        labelCache.keys.retainAll(validLabelKeys)
        discovered.sortBy { it.defaultLabel.lowercase() }

        persistCatalog(userId, discovered)
        applyCatalog(userId, discovered)
        return supportedCustomSpecs
    }

    private fun persistCatalog(userId: Int, list: List<TileMeta>) {
        runCatching {
            val arr = JSONArray()
            for (meta in list) {
                arr.put(
                    JSONObject().apply {
                        put("spec", meta.spec)
                        put("label", meta.defaultLabel)
                        put("iconRes", meta.iconRes)
                        put("active", meta.isActiveTile)
                    }
                )
            }
            catalogPrefs.edit().putString("user_$userId", arr.toString()).apply()
        }
    }

    private fun applyCatalog(userId: Int, discovered: List<TileMeta>) {
        val currentShadeMap =
            currentTilesInteractor.currentTiles.value.associateBy(
                { it.spec.spec },
                { it.tile },
            )
        val persistedBySpec = HashMap<String, Tile?>()
        for (meta in discovered) {
            if (meta.isActiveTile &&
                currentShadeMap[meta.spec] == null &&
                stateManager.peekCachedState(meta.spec) == null
            ) {
                persistedBySpec[meta.spec] =
                    runCatching {
                        customTileStatePersister.readState(TileServiceKey(meta.component, userId))
                    }.getOrNull()
            }
        }
        val nextMap = discovered.associateBy { it.spec }

        runOnMain {
            val liveShadeMap =
                currentTilesInteractor.currentTiles.value.associateBy(
                    { it.spec.spec },
                    { it.tile },
                )
            val removed = entries.keys.filterNot { it in nextMap }
            removed.forEach { stopSession(it, evictBitmap = false) }

            entries.clear()
            entries.putAll(nextMap)

            for (meta in discovered) {
                val existingShadeTile = liveShadeMap[meta.spec]
                if (existingShadeTile != null) {
                    publishFromShadeTile(meta, existingShadeTile)
                } else if (stateManager.peekCachedState(meta.spec) == null) {
                    publishStaticSnapshot(meta, persistedBySpec[meta.spec])
                }
            }

            reconcileSessions()
        }

        supportedCustomSpecs = discovered.map { it.spec }
    }

    private fun resolveSingleEntryIfNeeded(spec: String): TileMeta? {
        entries[spec]?.let { return it }
        if (spec in currentStockCustomSpecs) return null
        val component = AxPlatformFeature.parseCustomComponent(spec) ?: return null
        val userId = currentTilesInteractor.userId.value
        val userContext = currentTilesInteractor.userContext.value
        val pm = userContext.packageManager
        val info =
            runCatching {
                pm.getServiceInfo(
                    component,
                    PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                )
            }.getOrNull() ?: return null
        if (info.permission != BIND_QUICK_SETTINGS_TILE) return null
        if (!pm.isComponentActuallyEnabled(info)) return null
        val iconRes = if (info.icon != 0) info.icon else info.applicationInfo.icon
        val label =
            runCatching { info.loadLabel(pm).toString().trim() }
                .getOrDefault("")
                .ifEmpty { component.shortClassName }
        val meta =
            TileMeta(
                spec = spec,
                component = component,
                userId = userId,
                defaultLabel = label,
                iconRes = iconRes,
                defaultIcon =
                    if (iconRes != 0) Icon.createWithResource(component.packageName, iconRes)
                    else null,
                isActiveTile =
                    info.metaData?.getBoolean(TileService.META_DATA_ACTIVE_TILE, false) == true,
            )
        entries[spec] = meta
        publishStaticSnapshot(meta, null)
        return meta
    }

    fun onShadeTilesChanged() {
        runOnMain {
            val currentShadeMap =
                currentTilesInteractor.currentTiles.value.associateBy(
                    { it.spec.spec },
                    { it.tile },
                )
            for ((spec, meta) in entries) {
                val shadeTile = currentShadeMap[spec]
                if (shadeTile != null) {
                    publishFromShadeTile(meta, shadeTile)
                }
            }
            reconcileSessions()
        }
    }

    fun setExplicitListeningSpecs(payload: String) {
        runOnMain {
            val delimiterIdx = payload.indexOf('|')
            val clientKey =
                if (delimiterIdx > 0) payload.substring(0, delimiterIdx) else DEFAULT_CLIENT_KEY
            val rawCsv =
                if (delimiterIdx >= 0) payload.substring(delimiterIdx + 1) else payload

            val parsed =
                if (rawCsv.isBlank() || rawCsv == "none") {
                    emptySet()
                } else {
                    rawCsv
                        .split(",")
                        .mapNotNull { AxPlatformFeature.resolve(it) }
                        .filter {
                            AxPlatformFeature.isCustomFeature(it) &&
                                resolveSingleEntryIfNeeded(it) != null
                        }
                        .toSet()
                }

            if (parsed.isEmpty()) {
                clientListeningSpecs.remove(clientKey)
            } else {
                clientListeningSpecs[clientKey] = parsed
            }
            reconcileSessions()
        }
    }

    fun onClientPidDisconnected(pid: Int) {
        runOnMain {
            val prefix = "$pid:"
            val removedAny =
                clientListeningSpecs.keys.removeAll { key ->
                    key == pid.toString() || key.startsWith(prefix)
                }
            if (removedAny) {
                reconcileSessions()
            }
        }
    }

    fun onAllRemoteClientsDisconnected() {
        runOnMain {
            if (clientListeningSpecs.isNotEmpty() ||
                remoteSessions.isNotEmpty() ||
                shadeMirrors.isNotEmpty()
            ) {
                clientListeningSpecs.clear()
                reconcileSessions()
            }
        }
    }

    fun toggle(spec: String) {
        runOnMain {
            val meta = resolveSingleEntryIfNeeded(spec) ?: return@runOnMain
            val shadeTile = findShadeTile(spec)
            if (shadeTile != null) {
                val launchesActivity =
                    (shadeTile as? CustomTile)?.qsTile?.activityLaunchForClick != null
                shadeTile.click(null)
                publishFromShadeTile(meta, shadeTile, launchedActivity = launchesActivity)
                return@runOnMain
            }
            ensureRemoteSession(meta).click()
        }
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.getMainLooper().isCurrentThread) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    private fun isActivelyListened(spec: String): Boolean =
        clientListeningSpecs.values.any { spec in it }

    private fun reconcileSessions() {
        val desired = LinkedHashSet<String>()
        for (specs in clientListeningSpecs.values) {
            desired.addAll(specs)
        }

        val activeKeys = ArrayList<String>(remoteSessions.size + shadeMirrors.size)
        activeKeys.addAll(remoteSessions.keys)
        for (key in shadeMirrors.keys) {
            if (key !in remoteSessions) activeKeys.add(key)
        }

        for (spec in activeKeys) {
            if (spec !in desired || !entries.containsKey(spec)) {
                stopSession(spec, evictBitmap = entries.containsKey(spec))
            }
        }

        for (spec in desired) {
            val meta = entries[spec] ?: continue
            val shadeTile = findShadeTile(spec)
            if (shadeTile != null) {
                remoteSessions.remove(spec)?.destroy(evictBitmap = false)
                val existing = shadeMirrors[spec]
                if (existing == null || existing.tile !== shadeTile) {
                    existing?.destroy()
                    shadeMirrors[spec] = ShadeMirror(meta, shadeTile).also { it.start() }
                }
            } else {
                shadeMirrors.remove(spec)?.destroy()
                ensureRemoteSession(meta).setListening(true)
            }
        }
    }

    private fun ensureRemoteSession(meta: TileMeta): RemoteSession {
        return remoteSessions.getOrPut(meta.spec) {
            RemoteSession(meta, currentTilesInteractor.userContext.value)
        }
    }

    private fun stopSession(spec: String, evictBitmap: Boolean) {
        shadeMirrors.remove(spec)?.destroy()
        remoteSessions.remove(spec)?.destroy(evictBitmap = evictBitmap)
    }

    private fun findShadeTile(spec: String): QSTile? =
        currentTilesInteractor.currentTiles.value.firstOrNull { it.spec.spec == spec }?.tile

    private fun publishStaticSnapshot(meta: TileMeta, persisted: Tile?) {
        val tileState = mapTileState(persisted?.state ?: Tile.STATE_INACTIVE)
        val label =
            persisted?.label?.toString()?.takeIf { it.isNotBlank() } ?: meta.defaultLabel
        val subtitle = persisted?.subtitle?.toString()?.takeIf { it.isNotBlank() }
        val persistedIcon = persisted?.icon?.takeIf { it.type == Icon.TYPE_RESOURCE }
        stateManager.broadcastFeatureState(
            meta.spec,
            AxFeatureState.newBuilder()
                .setFeature(meta.spec)
                .setTileSpec(meta.spec)
                .setCategory(AxPlatformFeature.CATEGORY_CUSTOM)
                .setPackageName(meta.component.packageName)
                .setAvailable(tileState != AxFeatureState.TILE_STATE_UNAVAILABLE)
                .setEnabled(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setActive(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setTileState(tileState)
                .setLabel(label)
                .setSecondaryLabel(subtitle)
                .setIcon(persistedIcon ?: meta.defaultIcon)
                .setLaunchedActivity(false)
                .build(),
        )
    }

    private fun publishFromShadeTile(
        meta: TileMeta,
        shadeTile: QSTile,
        launchedActivity: Boolean = false,
        iconCache: IconSanitizerCache? = null,
    ) {
        val qsState = shadeTile.state
        val rawTile = (shadeTile as? CustomTile)?.qsTile
        val tileState = mapTileState(qsState?.state ?: Tile.STATE_INACTIVE)
        val label =
            qsState?.label?.toString()?.takeIf { it.isNotBlank() } ?: meta.defaultLabel
        val subtitle = qsState?.secondaryLabel?.toString()?.takeIf { it.isNotBlank() }
        val rawIcon = rawTile?.icon
        val icon =
            if (isActivelyListened(meta.spec)) {
                sanitizeIcon(
                    rawIcon ?: meta.defaultIcon,
                    currentTilesInteractor.userContext.value,
                    meta.defaultIcon,
                    iconCache,
                )
            } else {
                rawIcon?.takeIf { it.type == Icon.TYPE_RESOURCE } ?: meta.defaultIcon
            }
        stateManager.broadcastFeatureState(
            meta.spec,
            AxFeatureState.newBuilder()
                .setFeature(meta.spec)
                .setTileSpec(meta.spec)
                .setCategory(AxPlatformFeature.CATEGORY_CUSTOM)
                .setPackageName(meta.component.packageName)
                .setAvailable(tileState != AxFeatureState.TILE_STATE_UNAVAILABLE)
                .setEnabled(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setActive(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setTileState(tileState)
                .setLabel(label)
                .setSecondaryLabel(subtitle)
                .setIcon(icon)
                .setLaunchedActivity(launchedActivity)
                .build(),
        )
    }

    private fun publishFromTile(
        meta: TileMeta,
        tile: Tile?,
        userContext: Context,
        launchedActivity: Boolean,
        iconCache: IconSanitizerCache? = null,
        evictBitmapToDefault: Boolean = false,
    ) {
        val tileState = mapTileState(tile?.state ?: Tile.STATE_INACTIVE)
        val label =
            tile?.label?.toString()?.takeIf { it.isNotBlank() } ?: meta.defaultLabel
        val subtitle = tile?.subtitle?.toString()?.takeIf { it.isNotBlank() }
        val rawIcon = tile?.icon
        val icon =
            if (evictBitmapToDefault) {
                rawIcon?.takeIf { it.type == Icon.TYPE_RESOURCE } ?: meta.defaultIcon
            } else {
                sanitizeIcon(rawIcon ?: meta.defaultIcon, userContext, meta.defaultIcon, iconCache)
            }
        stateManager.broadcastFeatureState(
            meta.spec,
            AxFeatureState.newBuilder()
                .setFeature(meta.spec)
                .setTileSpec(meta.spec)
                .setCategory(AxPlatformFeature.CATEGORY_CUSTOM)
                .setPackageName(meta.component.packageName)
                .setAvailable(tileState != AxFeatureState.TILE_STATE_UNAVAILABLE)
                .setEnabled(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setActive(tileState == AxFeatureState.TILE_STATE_ACTIVE)
                .setTileState(tileState)
                .setLabel(label)
                .setSecondaryLabel(subtitle)
                .setIcon(icon)
                .setLaunchedActivity(launchedActivity)
                .build(),
        )
    }

    private class IconSanitizerCache {
        var lastRaw: Icon? = null
        var lastSanitized: Icon? = null

        fun clear() {
            lastRaw = null
            lastSanitized = null
        }
    }

    private fun sanitizeIcon(
        icon: Icon?,
        userContext: Context,
        fallback: Icon?,
        cache: IconSanitizerCache?,
    ): Icon? {
        if (icon == null) return fallback
        if (icon.type == Icon.TYPE_RESOURCE) return icon
        val previousRaw = cache?.lastRaw
        val previousSanitized = cache?.lastSanitized
        if (previousRaw != null && previousSanitized != null && icon.sameAs(previousRaw)) {
            return previousSanitized
        }
        return runCatching {
            val drawable = icon.loadDrawable(userContext) ?: return fallback
            val existingBmp = (drawable as? BitmapDrawable)?.bitmap
            val sharedBmp =
                if (existingBmp != null &&
                    !existingBmp.isRecycled &&
                    existingBmp.width <= MAX_ICON_PX &&
                    existingBmp.height <= MAX_ICON_PX
                ) {
                    existingBmp.asShared()
                } else {
                    val bmp = Bitmap.createBitmap(MAX_ICON_PX, MAX_ICON_PX, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, MAX_ICON_PX, MAX_ICON_PX)
                    drawable.draw(canvas)
                    val shared = bmp.asShared()
                    if (shared !== bmp) {
                        bmp.recycle()
                    }
                    shared
                }
            Icon.createWithBitmap(sharedBmp).also { sanitized ->
                if (cache != null) {
                    cache.lastRaw = icon
                    cache.lastSanitized = sanitized
                }
            }
        }.getOrElse { fallback }
    }

    private fun mapTileState(state: Int): Int =
        when (state) {
            Tile.STATE_ACTIVE -> AxFeatureState.TILE_STATE_ACTIVE
            Tile.STATE_UNAVAILABLE -> AxFeatureState.TILE_STATE_UNAVAILABLE
            else -> AxFeatureState.TILE_STATE_INACTIVE
        }

    private fun queryInstalledTileServices(
        pm: PackageManager,
        userId: Int,
    ): List<ServiceInfo> =
        runCatching {
            pm.queryIntentServicesAsUser(
                Intent(TileService.ACTION_QS_TILE),
                ResolveInfoFlags.of(
                    (PackageManager.GET_SERVICES or
                            PackageManager.MATCH_DIRECT_BOOT_AWARE or
                            PackageManager.MATCH_DIRECT_BOOT_UNAWARE or
                            PackageManager.GET_META_DATA)
                        .toLong()
                ),
                userId,
            )
                .mapNotNull { it.serviceInfo }
                .filter { it.permission == BIND_QUICK_SETTINGS_TILE }
                .filter { runCatching { pm.isComponentActuallyEnabled(it) }.getOrDefault(false) }
        }.getOrDefault(emptyList())

    private inner class ShadeMirror(
        val meta: TileMeta,
        val tile: QSTile,
    ) {
        private val token = Any()
        private val iconCache = IconSanitizerCache()
        private val callback =
            QSTile.Callback { publishFromShadeTile(meta, tile, iconCache = iconCache) }

        fun start() {
            tile.addCallback(callback)
            tile.setListening(token, true)
            publishFromShadeTile(meta, tile, iconCache = iconCache)
        }

        fun destroy() {
            tile.setListening(token, false)
            tile.removeCallback(callback)
            iconCache.clear()
            publishFromShadeTile(meta, tile)
        }
    }

    private inner class RemoteSession(
        private val meta: TileMeta,
        private val userContext: Context,
    ) : IQSService.Stub(), ServiceConnection {

        private val token: IBinder = Binder()
        private val windowManager = WindowManagerGlobal.getWindowManagerService()
        private val iconCache = IconSanitizerCache()

        @Volatile private var service: IQSTileService? = null
        private var bound = false
        private var destroyed = false
        private var listening = false
        private var pendingClick = false
        private var tokenGranted = false
        private var dialogShowing = false
        private var currentTile: Tile? = null
        private var serviceUid: Int = Process.INVALID_UID

        private val resetLaunchFlagRunnable = Runnable {
            if (!destroyed) {
                publishFromTile(
                    meta = meta,
                    tile = currentTile,
                    userContext = userContext,
                    launchedActivity = false,
                    iconCache = iconCache,
                )
            }
        }

        private val transientUnbind = Runnable {
            if (!isActivelyListened(meta.spec)) {
                remoteSessions.remove(meta.spec, this)
                destroy(evictBitmap = true)
            }
        }

        private val rebindRunnable = Runnable {
            if (!destroyed && isActivelyListened(meta.spec)) {
                ensureBound()
            }
        }

        fun setListening(shouldListen: Boolean) {
            if (destroyed) return
            mainHandler.removeCallbacks(transientUnbind)
            if (shouldListen) {
                ensureBound()
                if (!listening) {
                    listening = true
                    dispatchStartListening()
                }
            } else if (listening) {
                listening = false
                dispatchStopListening()
            }
        }

        fun click() {
            if (destroyed) return
            mainHandler.removeCallbacks(transientUnbind)
            val launchIntent = currentTile?.activityLaunchForClick
            if (launchIntent != null) {
                launchTilePendingIntent(launchIntent)
                return
            }
            ensureBound()
            if (!listening) {
                listening = true
                dispatchStartListening()
            }
            val activeService = service
            if (activeService != null) {
                dispatchClick(activeService)
            } else {
                pendingClick = true
            }
            if (!isActivelyListened(meta.spec)) {
                mainHandler.postDelayed(transientUnbind, TRANSIENT_CLICK_UNBIND_MS)
            }
        }

        fun destroy(evictBitmap: Boolean) {
            if (destroyed) return
            destroyed = true
            mainHandler.removeCallbacks(transientUnbind)
            mainHandler.removeCallbacks(resetLaunchFlagRunnable)
            mainHandler.removeCallbacks(rebindRunnable)
            pendingClick = false
            if (listening) {
                listening = false
                dispatchStopListening()
            }
            dialogShowing = false
            revokeWindowToken(force = true)
            if (bound) {
                bound = false
                runCatching { userContext.unbindService(this) }
            }
            service = null
            if (evictBitmap) {
                publishFromTile(
                    meta = meta,
                    tile = currentTile,
                    userContext = userContext,
                    launchedActivity = false,
                    evictBitmapToDefault = true,
                )
            }
            iconCache.clear()
            currentTile = null
            runCatching { TileService.requestListeningState(userContext, meta.component) }
        }

        private fun ensureBound() {
            if (bound || destroyed) return
            val intent =
                Intent(TileService.ACTION_QS_TILE)
                    .setComponent(meta.component)
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, meta.component)
                    .putExtra("service", this.asBinder())
                    .putExtra("token", token)
            try {
                serviceUid =
                    userContext.packageManager
                        .getApplicationInfoAsUser(meta.component.packageName, 0, meta.userId)
                        .uid
            } catch (_: Exception) {
                serviceUid = Process.INVALID_UID
            }
            val didBind =
                runCatching {
                    userContext.bindServiceAsUser(
                        intent,
                        this,
                        Context.BIND_AUTO_CREATE or Context.BIND_FOREGROUND_SERVICE_WHILE_AWAKE,
                        UserHandle.of(meta.userId),
                    )
                }.getOrDefault(false)
            if (didBind) {
                bound = true
            } else {
                runCatching { userContext.unbindService(this) }
            }
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (destroyed) return
            val remote = IQSTileService.Stub.asInterface(binder)
            service = remote
            if (listening) {
                dispatchStartListening()
            }
            if (pendingClick && remote != null) {
                pendingClick = false
                dispatchClick(remote)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
            dialogShowing = false
            revokeWindowToken(force = true)
            if (bound) {
                bound = false
                runCatching { userContext.unbindService(this) }
            }
            if (!destroyed && isActivelyListened(meta.spec)) {
                mainHandler.removeCallbacks(rebindRunnable)
                mainHandler.postDelayed(rebindRunnable, 1000L)
            }
        }

        private fun dispatchStartListening() {
            val remote = service ?: return
            try {
                remote.onStartListening()
            } catch (e: RemoteException) {
                Log.w(TAG, "onStartListening failed for ${meta.component}", e)
            }
        }

        private fun dispatchStopListening() {
            val remote = service ?: return
            try {
                remote.onStopListening()
            } catch (e: RemoteException) {
                Log.w(TAG, "onStopListening failed for ${meta.component}", e)
            }
        }

        private fun dispatchClick(remote: IQSTileService) {
            grantClickAllowlist()
            grantWindowToken()
            try {
                remote.onClick(token)
            } catch (e: RemoteException) {
                Log.w(TAG, "onClick failed for ${meta.component}", e)
            }
        }

        private fun grantWindowToken() {
            if (tokenGranted || destroyed) return
            try {
                windowManager?.addWindowToken(
                    token,
                    TYPE_QS_DIALOG,
                    displayTracker.defaultDisplayId,
                    null,
                )
                tokenGranted = true
            } catch (_: RemoteException) {}
        }

        private fun revokeWindowToken(force: Boolean = false) {
            if (!tokenGranted || (!force && dialogShowing)) return
            try {
                windowManager?.removeWindowToken(token, displayTracker.defaultDisplayId)
            } catch (_: RemoteException) {}
            tokenGranted = false
        }

        private fun grantClickAllowlist() {
            if (serviceUid == Process.INVALID_UID) return
            try {
                IDeviceIdleController.Stub.asInterface(
                    ServiceManager.getService(Context.DEVICE_IDLE_CONTROLLER)
                )?.addPowerSaveTempWhitelistApp(
                    meta.component.packageName,
                    CLICK_FGS_ALLOWLIST_MS,
                    meta.userId,
                    PowerWhitelistManager.REASON_TILE_ONCLICK,
                    "AxCustomTile",
                )
            } catch (_: Exception) {}
        }

        private fun pulseLaunchActivity() {
            publishFromTile(
                meta = meta,
                tile = currentTile,
                userContext = userContext,
                launchedActivity = true,
                iconCache = iconCache,
            )
            mainHandler.removeCallbacks(resetLaunchFlagRunnable)
            mainHandler.postDelayed(resetLaunchFlagRunnable, 150L)
        }

        private fun launchTilePendingIntent(pendingIntent: PendingIntent) {
            if (!pendingIntent.isActivity) return
            runOnMain {
                if (destroyed) return@runOnMain
                pulseLaunchActivity()
                activityStarter.startPendingIntentMaybeDismissingKeyguard(
                    pendingIntent,
                    null,
                    null,
                )
            }
        }

        override fun getTile(tileToken: IBinder?): Tile {
            return currentTile
                ?: Tile().apply {
                    label = meta.defaultLabel
                    icon = meta.defaultIcon
                    state = Tile.STATE_INACTIVE
                }.also { currentTile = it }
        }

        override fun updateQsTile(tile: Tile?, tileToken: IBinder?) {
            if (tile == null) return
            runOnMain {
                if (destroyed) return@runOnMain
                currentTile = tile
                if (meta.isActiveTile) {
                    runCatching {
                        customTileStatePersister.persistState(
                            TileServiceKey(meta.component, meta.userId),
                            tile,
                        )
                    }
                }
                publishFromTile(
                    meta = meta,
                    tile = tile,
                    userContext = userContext,
                    launchedActivity = false,
                    iconCache = iconCache,
                )
            }
        }

        override fun updateStatusIcon(
            tileToken: IBinder?,
            icon: Icon?,
            contentDescription: String?,
        ) {}

        override fun onShowDialog(tileToken: IBinder?) {
            runOnMain {
                if (destroyed) return@runOnMain
                dialogShowing = true
                pulseLaunchActivity()
            }
        }

        override fun onStartActivity(tileToken: IBinder?) {
            runOnMain {
                if (destroyed) return@runOnMain
                pulseLaunchActivity()
            }
        }

        override fun startActivity(tileToken: IBinder?, pendingIntent: PendingIntent?) {
            if (pendingIntent != null) {
                launchTilePendingIntent(pendingIntent)
            }
        }

        override fun isLocked(): Boolean =
            keyguardStateController.isShowing && keyguardStateController.isMethodSecure

        override fun isSecure(): Boolean = keyguardStateController.isMethodSecure

        override fun startUnlockAndRun(tileToken: IBinder?) {
            runOnMain {
                if (destroyed) return@runOnMain
                pulseLaunchActivity()
                activityStarter.postQSRunnableDismissingKeyguard {
                    try {
                        if (!destroyed) service?.onUnlockComplete()
                    } catch (_: RemoteException) {}
                }
            }
        }

        override fun onDialogHidden(tileToken: IBinder?) {
            runOnMain {
                dialogShowing = false
                revokeWindowToken()
            }
        }

        override fun onStartSuccessful(tileToken: IBinder?) {}
    }

    companion object {
        private const val TAG = "AxCustomTile"
        private const val PREFS_CATALOG = "ax_custom_tiles_catalog"
        private const val SYSTEMUI_PKG = "com.android.systemui"
        private const val DEFAULT_CLIENT_KEY = "default"
        private const val MAX_ICON_PX = 64
        private const val CLICK_FGS_ALLOWLIST_MS = 10_000L
        private const val TRANSIENT_CLICK_UNBIND_MS = 8_000L
    }
}
