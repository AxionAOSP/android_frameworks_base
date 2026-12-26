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
package com.android.systemui.globalactions;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;

import com.android.axion.blur.AxBlurColors;
import com.android.axion.blur.BlurEngine;
import com.android.systemui.common.ui.view.LaunchableConstraintLayout;
import com.android.systemui.res.R;

public class GlobalActionsBlurConstraintLayout extends LaunchableConstraintLayout {
    private final BlurEngine mBackdropBlur;
    private final GradientDrawable mFallbackBackground = new GradientDrawable();
    private final float mCornerRadius;

    public GlobalActionsBlurConstraintLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        mBackdropBlur = new BlurEngine(this);
        mBackdropBlur.setEnabled(true);
        mCornerRadius = context.getResources().getDimension(R.dimen.global_actions_corner_radius);
        mFallbackBackground.setCornerRadius(mCornerRadius);
        // Backdrop blur or solid fallback is drawn directly in draw(); keep outline for elevation.
        setWillNotDraw(false);
        setBackground(null);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), mCornerRadius);
            }
        });
        updateColors();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateColors();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateColors();
    }

    @Override
    protected boolean verifyDrawable(Drawable who) {
        return mBackdropBlur.verifyDrawable(who) || super.verifyDrawable(who);
    }

    @Override
    public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        mBackdropBlur.onVisibilityAggregated(isVisible);
    }

    @Override
    public void draw(Canvas canvas) {
        boolean drewBlur = mBackdropBlur.draw(
                canvas, 0, 0, getWidth(), getHeight(), mCornerRadius, 255);
        if (!drewBlur && getWidth() > 0 && getHeight() > 0) {
            mFallbackBackground.setBounds(0, 0, getWidth(), getHeight());
            mFallbackBackground.draw(canvas);
        }
        super.draw(canvas);
    }

    private void updateColors() {
        Context context = getContext();
        mBackdropBlur.setOverlayColor(AxBlurColors.surfaceContainerTint(context));
        mFallbackBackground.setColor(AxBlurColors.surfaceContainer(context));
        invalidate();
    }
}
