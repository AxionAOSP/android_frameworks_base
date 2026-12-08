/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.android.systemui.statusbar.pipeline.ims.ui.binder

import android.animation.ValueAnimator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.common.ui.binder.IconViewBinder
import com.android.systemui.statusbar.pipeline.ims.ui.viewmodel.ImsStatusBarIconViewModel
import com.android.systemui.statusbar.pipeline.shared.ui.binder.ModernStatusBarViewBinding
import com.android.systemui.statusbar.pipeline.shared.ui.view.SingleBindableStatusBarIconView
import com.android.app.tracing.coroutines.launchTraced as launch

object ImsStatusBarIconBinder {
    fun bind(
        view: SingleBindableStatusBarIconView,
        viewModel: ImsStatusBarIconViewModel,
    ): ModernStatusBarViewBinding {
        return SingleBindableStatusBarIconView.withDefaultBinding(
            view = view,
            shouldBeVisible = { viewModel.icon.value != null },
        ) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    val image = view.iconView
                    var previous: Icon? = null
                    try {
                        viewModel.icon.collect { icon ->
                            image.animate().cancel()
                            image.alpha = 1f
                            if (icon == null) {
                                image.setImageDrawable(null)
                                image.contentDescription = null
                            } else {
                                IconViewBinder.bind(icon, image)
                                if (previous != null && previous != icon && image.isShown &&
                                    ValueAnimator.areAnimatorsEnabled()
                                ) {
                                    image.alpha = 0f
                                    image.animate().alpha(1f).setDuration(150L).start()
                                }
                            }
                            previous = icon
                        }
                    } finally {
                        image.animate().cancel()
                        image.alpha = 1f
                    }
                }
            }
        }
    }
}
