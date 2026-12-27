/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 Saikrishna1504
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

package com.android.wm.shell.freeform

import android.app.TaskInfo
import android.os.Handler
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.ShellTaskOrganizer
import com.android.wm.shell.common.DisplayController
import com.android.wm.shell.common.DisplayImeController
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.splitscreen.SplitScreenController
import com.android.wm.shell.sysui.ShellController
import com.android.wm.shell.sysui.ShellInit
import com.android.wm.shell.transition.Transitions
import java.util.Optional

class AxFlexibleShellBridge(
    shellInit: ShellInit,
    val shellController: ShellController,
    val taskOrganizer: ShellTaskOrganizer,
    val rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
    val displayController: DisplayController,
    val displayImeController: DisplayImeController,
    val transitions: Transitions,
    val splitScreenController: Optional<SplitScreenController>,
    val shellMainHandler: Handler,
    val shellMainExecutor: ShellExecutor,
    val shellAnimHandler: Handler,
) {
    init {
        shellInit.addInitCallback({
            synchronized(LOCK) {
                activeBridge = this
                pendingRegistrar?.invoke(this)
            }
        }, this)
    }

    companion object {
        private val LOCK = Any()
        private var activeBridge: AxFlexibleShellBridge? = null
        private var pendingRegistrar: ((AxFlexibleShellBridge) -> Unit)? = null

        @Volatile
        private var managedTaskPredicate: ((TaskInfo) -> Boolean)? = null

        @Volatile
        private var beforeBackNavHook: ((Float, Float, Int) -> Unit)? = null

        fun register(onReady: (AxFlexibleShellBridge) -> Unit) {
            val existing: AxFlexibleShellBridge?
            synchronized(LOCK) {
                pendingRegistrar = onReady
                existing = activeBridge
            }
            if (existing != null) {
                existing.shellMainExecutor.execute { onReady(existing) }
            }
        }

        fun setManagedTaskPredicate(predicate: ((TaskInfo) -> Boolean)?) {
            managedTaskPredicate = predicate
        }

        fun setBeforeBackNavHook(hook: ((Float, Float, Int) -> Unit)?) {
            beforeBackNavHook = hook
        }

        @JvmStatic
        fun isManagedTask(taskInfo: TaskInfo?): Boolean {
            val info = taskInfo ?: return false
            return managedTaskPredicate?.invoke(info) == true
        }

        @JvmStatic
        fun onBeforeStartBackNavigation(touchX: Float, touchY: Float, swipeEdge: Int) {
            beforeBackNavHook?.invoke(touchX, touchY, swipeEdge)
        }
    }
}
