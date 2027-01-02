/*
 * Copyright (C) 2026 The AviumUI Project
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
package org.avium.launcher.anim;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;

import com.android.launcher3.Launcher;
import com.android.launcher3.Workspace;
import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.launcher3.statehandlers.DepthController;

import org.avium.launcher.blur.LauncherBlurArbiter;

public class WorkspaceAnimator {

    private static final float BLUR_RADIUS = 60f;
    private static final float WALLPAPER_DEPTH = 0.7f;
    private static final float WORKSPACE_SCALE = 0.92f;
    private static final int ANIM_DURATION = 200;

    private final Launcher mLauncher;
    private ValueAnimator mAnimator;
    private boolean mReplacingAnimator;

    public WorkspaceAnimator(Launcher launcher) {
        mLauncher = launcher;
    }

    public void animate(boolean show, Runnable onEnd) {
        animate(show, onEnd, true);
    }

    private void animate(boolean show, Runnable onEnd, boolean scaleWorkspace) {
        Workspace<?> workspace = mLauncher.getWorkspace();
        if (workspace == null) return;

        if (mAnimator != null && mAnimator.isRunning()) {
            mReplacingAnimator = true;
            mAnimator.cancel();
            mReplacingAnimator = false;
        }

        float targetScale = show ? WORKSPACE_SCALE : 1f;
        float startScale = workspace.getScaleX();
        // Both channels must start from their current value. The overlay owns its own sources in
        // the arbiter, so starting a new transition never resets an unrelated blur that is still
        // active (state, folder, ...) to zero.
        float startDepth = getCurrentDepth();
        float targetDepth = show ? WALLPAPER_DEPTH : 0f;
        float startBlur = getCurrentBlur();
        float targetBlur = show ? BLUR_RADIUS : 0f;

        mAnimator = ValueAnimator.ofFloat(0f, 1f);
        ValueAnimator animator = mAnimator;
        final boolean[] cancelled = {false};
        mAnimator.setDuration(ANIM_DURATION);
        mAnimator.setInterpolator(new android.view.animation.DecelerateInterpolator());
        mAnimator.addUpdateListener(anim -> {
            float fraction = anim.getAnimatedFraction();
            if (scaleWorkspace) {
                float scale = startScale + (targetScale - startScale) * fraction;
                workspace.setScaleX(scale);
                workspace.setScaleY(scale);
            }

            setWallpaperDepth(startDepth + (targetDepth - startDepth) * fraction);
            applyBlur(startBlur + (targetBlur - startBlur) * fraction);
        });

        mAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled[0] = true;
                if (!mReplacingAnimator) {
                    resetWorkspaceEffects(workspace, scaleWorkspace);
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimator == animator) {
                    mAnimator = null;
                }
                if (cancelled[0]) {
                    return;
                }
                if (!show) {
                    resetWorkspaceEffects(workspace, scaleWorkspace);
                }
                if (onEnd != null) {
                    onEnd.run();
                }
            }
        });

        mAnimator.start();
    }

    public void cancel() {
        if (mAnimator != null && mAnimator.isRunning()) {
            mAnimator.cancel();
        }
    }

    private void resetWorkspaceEffects(Workspace<?> workspace, boolean resetScale) {
        if (resetScale) {
            workspace.setScaleX(1f);
            workspace.setScaleY(1f);
        }
        applyBlur(0f);
        setWallpaperDepth(0f);
    }

    private DepthController getDepthController() {
        if (mLauncher instanceof QuickstepLauncher) {
            return ((QuickstepLauncher) mLauncher).getDepthController();
        }
        return null;
    }

    private void setWallpaperDepth(float depth) {
        DepthController depthController = getDepthController();
        if (depthController != null) {
            // Dedicated source: the overlay must never overwrite the state/folder depth.
            depthController.overlayDepth.setValue(depth);
        }
    }

    private float getCurrentDepth() {
        DepthController depthController = getDepthController();
        return depthController != null ? depthController.overlayDepth.getValue() : 0f;
    }

    private void applyBlur(float blurRadius) {
        if (mLauncher instanceof QuickstepLauncher) {
            ((QuickstepLauncher) mLauncher).getBlurArbiter()
                    .setSourceContentBlur(LauncherBlurArbiter.CONTENT_OVERLAY, blurRadius);
        }
    }

    private float getCurrentBlur() {
        if (mLauncher instanceof QuickstepLauncher) {
            return ((QuickstepLauncher) mLauncher).getBlurArbiter()
                    .getContentBlurProperty(LauncherBlurArbiter.CONTENT_OVERLAY).getValue();
        }
        return 0f;
    }
}
