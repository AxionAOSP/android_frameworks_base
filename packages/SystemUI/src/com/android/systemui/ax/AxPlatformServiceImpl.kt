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

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.android.axion.platform.AxPlatformClient
import com.android.axion.platform.IAxPlatformCallback
import com.android.axion.platform.IAxPlatformService
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.qs.panels.data.repository.StockTilesRepository
import com.android.systemui.qs.panels.domain.interactor.TilesAvailabilityInteractor
import com.android.systemui.qs.pipeline.domain.interactor.CurrentTilesInteractor
import com.android.systemui.qs.pipeline.shared.TileSpec
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@SysUISingleton
class AxPlatformServiceImpl @Inject constructor(
    private val context: Context,
    @Main private val mainDispatcher: CoroutineDispatcher,
    @Background private val bgDispatcher: CoroutineDispatcher,
    @Application private val scope: CoroutineScope,
    private val stateManager: AxPlatformStateManager,
    private val featureController: AxPlatformFeatureController,
    private val customTileController: AxCustomTileController,
    private val featureMapper: AxPlatformFeatureMapper,
    private val observers: AxPlatformObservers,
    private val stockTilesRepository: StockTilesRepository,
    private val tilesAvailabilityInteractor: TilesAvailabilityInteractor,
    private val currentTilesInteractor: CurrentTilesInteractor,
) : CoreStartable {

    private var discoverJob: Job? = null

    private val binderStub = object : IAxPlatformService.Stub() {

        override fun toggle(feature: String?) {
            enforceSystemCaller()
            if (feature.isNullOrEmpty()) return
            scope.launch(mainDispatcher) { featureController.toggle(feature) }
        }

        override fun setEnabled(feature: String?, enabled: Boolean) {
            enforceSystemCaller()
            if (feature.isNullOrEmpty()) return
            scope.launch(mainDispatcher) { featureController.setEnabled(feature, enabled) }
        }

        override fun setValue(feature: String?, value: Int) {
            enforceSystemCaller()
            if (feature.isNullOrEmpty()) return
            scope.launch(mainDispatcher) { featureController.setValue(feature, value) }
        }

        override fun performAction(feature: String?, param: String?) {
            enforceSystemCaller()
            if (feature.isNullOrEmpty() || param.isNullOrEmpty()) return
            if (feature == AxPlatformClient.ACTION_CUSTOM_TILES_DISCOVER) {
                triggerCustomTileDiscovery()
                return
            }
            scope.launch(mainDispatcher) { featureController.performAction(feature, param) }
        }

        override fun getState(feature: String?): Bundle {
            enforceSystemCaller()
            return if (feature != null) stateManager.getState(feature) else Bundle.EMPTY
        }

        override fun getAllStates(): Bundle {
            enforceSystemCaller()
            return stateManager.getAllStates()
        }

        override fun getSupportedFeatures(): Array<String> {
            enforceSystemCaller()
            return stateManager.supportedFeatures.takeIf { it.isNotEmpty() }
                ?: featureController.supportedFeatures
        }

        override fun registerCallback(callback: IAxPlatformCallback?) {
            enforceSystemCaller()
            callback?.let { stateManager.registerCallback(it) }
        }

        override fun unregisterCallback(callback: IAxPlatformCallback?) {
            enforceSystemCaller()
            callback?.let { stateManager.unregisterCallback(it) }
        }
    }

    override fun start() {
        stateManager.supportedFeatures = featureController.supportedFeatures
        stateManager.labelProvider = featureMapper
        stateManager.onClientPidDisconnected = { pid ->
            customTileController.onClientPidDisconnected(pid)
        }
        stateManager.onRemoteClientsEmpty = {
            customTileController.onAllRemoteClientsDisconnected()
        }
        attachActiveService(this)
        Log.i(TAG, "AxPlatform service ready")
        observers.registerAll()
        scope.launch(mainDispatcher) {
            launch {
                currentTilesInteractor.currentTiles.collect {
                    customTileController.onShadeTilesChanged()
                }
            }
            currentTilesInteractor.userId.collectLatest {
                refreshSupportedFeatures(discoverCustom = false)
            }
        }
    }

    private fun triggerCustomTileDiscovery() {
        scope.launch(mainDispatcher) {
            if (discoverJob?.isActive == true) return@launch
            discoverJob = launch {
                refreshSupportedFeatures(discoverCustom = true)
            }
        }
    }

    private suspend fun refreshSupportedFeatures(discoverCustom: Boolean) {
        runCatching {
            val allStock = stockTilesRepository.stockTiles
            val platformSpecs = allStock.filterIsInstance<TileSpec.PlatformTileSpec>()
            val stockCustomSpecs =
                allStock.filterIsInstance<TileSpec.CustomTileSpec>().map { it.spec }.toSet()
            val currentSpecs = currentTilesInteractor.currentTilesSpecs.toSet()
            val unavailable =
                tilesAvailabilityInteractor.getUnavailableTiles(platformSpecs - currentSpecs)
            val stockNames = platformSpecs.map { it.spec }.toSet()
            val availableNames = (platformSpecs - unavailable).map { it.spec }.toSet()
            val builtIn = featureController.updateAvailableFeatures(availableNames, stockNames)
            val targetUserId = currentTilesInteractor.userId.value
            val targetUserContext = currentTilesInteractor.userContext.value
            val custom =
                withContext(bgDispatcher) {
                    if (discoverCustom) {
                        customTileController.discoverForUser(
                            targetUserId,
                            targetUserContext,
                            stockCustomSpecs,
                        )
                    } else {
                        customTileController.loadCachedForUser(
                            targetUserId,
                            targetUserContext,
                            stockCustomSpecs,
                        )
                    }
                }
            stateManager.updateSupportedFeatures(builtIn + custom.toTypedArray())
        }.onFailure { e ->
            Log.w(TAG, "Failed to resolve QS tile availability", e)
        }
    }

    private val permittedUidCache = ConcurrentHashMap<Int, Boolean>()

    private fun enforceSystemCaller() {
        val uid = Binder.getCallingUid()
        if (uid == Process.SYSTEM_UID || uid == Process.myUid()) return
        val cached = permittedUidCache[uid]
        if (cached == true) return
        val token = Binder.clearCallingIdentity()
        try {
            val packages = context.packageManager.getPackagesForUid(uid)
            val allowed = packages?.any {
                it.startsWith("com.android.axion.") ||
                    it == "com.android.systemui" ||
                    it == "com.android.axion.gamespace"
            } == true
            if (!allowed) {
                throw SecurityException("AxPlatformService: caller uid=$uid not permitted")
            }
            permittedUidCache[uid] = true
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    companion object {
        private const val TAG = "AxPlatformService"
        private val pendingLock = Any()
        private val pendingCallbacks = LinkedHashSet<IAxPlatformCallback>()

        @Volatile
        private var activeInstance: AxPlatformServiceImpl? = null

        private fun attachActiveService(service: AxPlatformServiceImpl) {
            val queued: List<IAxPlatformCallback>
            synchronized(pendingLock) {
                activeInstance = service
                queued = pendingCallbacks.toList()
                pendingCallbacks.clear()
            }
            for (cb in queued) {
                service.stateManager.registerCallback(cb)
            }
        }

        internal val sBinder: IBinder = object : IAxPlatformService.Stub() {
            override fun toggle(feature: String?) {
                activeInstance?.binderStub?.toggle(feature)
            }

            override fun setEnabled(feature: String?, enabled: Boolean) {
                activeInstance?.binderStub?.setEnabled(feature, enabled)
            }

            override fun setValue(feature: String?, value: Int) {
                activeInstance?.binderStub?.setValue(feature, value)
            }

            override fun performAction(feature: String?, param: String?) {
                activeInstance?.binderStub?.performAction(feature, param)
            }

            override fun getState(feature: String?): Bundle =
                activeInstance?.binderStub?.getState(feature) ?: Bundle.EMPTY

            override fun getAllStates(): Bundle =
                activeInstance?.binderStub?.getAllStates() ?: Bundle.EMPTY

            override fun getSupportedFeatures(): Array<String> =
                activeInstance?.binderStub?.getSupportedFeatures() ?: emptyArray()

            override fun registerCallback(callback: IAxPlatformCallback?) {
                if (callback == null) return
                val current = activeInstance
                if (current != null) {
                    current.binderStub.registerCallback(callback)
                    return
                }
                val uid = Binder.getCallingUid()
                if (uid != Process.SYSTEM_UID && uid != Process.myUid() && uid < Process.FIRST_APPLICATION_UID) {
                    throw SecurityException("AxPlatformService: caller uid=$uid not permitted")
                }
                synchronized(pendingLock) {
                    val live = activeInstance
                    if (live != null) {
                        live.binderStub.registerCallback(callback)
                    } else {
                        pendingCallbacks.add(callback)
                    }
                }
            }

            override fun unregisterCallback(callback: IAxPlatformCallback?) {
                if (callback == null) return
                synchronized(pendingLock) {
                    pendingCallbacks.remove(callback)
                }
                activeInstance?.binderStub?.unregisterCallback(callback)
            }
        }
    }
}
