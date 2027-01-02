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
package org.avium.launcher.blur;

import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.util.FloatProperty;
import android.view.View;

import androidx.annotation.Nullable;

import com.android.launcher3.Launcher;
import com.android.launcher3.util.MultiPropertyFactory;
import com.android.launcher3.util.MultiPropertyFactory.MultiProperty;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Single owner and single writer of the launcher's blur state.
 *
 * <p>Blur is made of two channels that always travel together:
 * <ul>
 *     <li>the <b>wallpaper depth</b>, which drives the SurfaceControl background blur and the
 *     wallpaper zoom of the launcher window; and</li>
 *     <li>the <b>content blur</b>, a {@link RenderEffect} applied to
 *     {@link Launcher#getDepthBlurTargets()} (workspace and hotseat icons).</li>
 * </ul>
 *
 * <p>Every mechanism that wants blur owns one source per channel and writes only to that source.
 * The arbiter reduces all sources with {@code max} and is the only place that pushes the result
 * out: the depth is handed to {@code BaseDepthController} through {@link Listener}, and the
 * content effect is applied here. Mechanisms therefore never need to know about each other; a
 * source that is still active can no longer be cleared by an unrelated transition.
 *
 * <p>Pausing (temporarily suppressing the window blur while another surface performs its own
 * blur) is tracked per owner as well, so a mechanism that forgets to pause or paused while another
 * owner still needs blur cannot leave the launcher permanently blurred or unblurred.
 *
 * <p>Every source's animator must start from the source's current value (see
 * {@link #getDepthProperty(int)} / {@link #getContentBlurProperty(int)}), so that starting a
 * transition can never make an already active blur jump.
 */
public final class LauncherBlurArbiter {

    // ---------------------------------------------------------------------------------------
    // Wallpaper depth sources. Values are in the same 0..1 "depth" unit used by
    // BaseDepthController (see LauncherState#getDepth).
    // ---------------------------------------------------------------------------------------

    /** Launcher state machine and the transitions that drive the launcher state. */
    public static final int DEPTH_STATE = 0;
    /** Widgets bottom sheet. */
    public static final int DEPTH_WIDGET = 1;
    /** Open folder (and folder drag hover). */
    public static final int DEPTH_FOLDER = 2;
    /** Edge-swipe quick launch overlay. */
    public static final int DEPTH_OVERLAY = 3;
    private static final int DEPTH_SOURCE_COUNT = 4;

    // ---------------------------------------------------------------------------------------
    // Content blur sources. Values are blur radii in pixels.
    // ---------------------------------------------------------------------------------------

    /** Content blur derived from the launcher state (All Apps, etc.). */
    public static final int CONTENT_STATE = 0;
    /** Content blur owned by the open folder. */
    public static final int CONTENT_FOLDER = 1;
    /** Content blur owned by the edge-swipe quick launch overlay. */
    public static final int CONTENT_OVERLAY = 2;
    private static final int CONTENT_SOURCE_COUNT = 3;

    /** Receives a callback whenever the effective depth or the paused state changed. */
    public interface Listener {
        void onBlurSourcesChanged();
    }

    private static final FloatProperty<LauncherBlurArbiter> DEPTH_AGGREGATED =
            new FloatProperty<LauncherBlurArbiter>("arbitratedDepth") {
                @Override
                public Float get(LauncherBlurArbiter arbiter) {
                    return arbiter.mDepth;
                }

                @Override
                public void setValue(LauncherBlurArbiter arbiter, float value) {
                    arbiter.applyAggregatedDepth(value);
                }
            };

    private static final FloatProperty<LauncherBlurArbiter> CONTENT_AGGREGATED =
            new FloatProperty<LauncherBlurArbiter>("arbitratedContentBlur") {
                @Override
                public Float get(LauncherBlurArbiter arbiter) {
                    return arbiter.mAppliedContentBlur;
                }

                @Override
                public void setValue(LauncherBlurArbiter arbiter, float value) {
                    arbiter.applyAggregatedContentBlur(value);
                }
            };

    private final Launcher mLauncher;
    private final MultiPropertyFactory<LauncherBlurArbiter> mDepthFactory;
    private final MultiPropertyFactory<LauncherBlurArbiter> mContentFactory;
    private final MultiProperty[] mDepthProperties = new MultiProperty[DEPTH_SOURCE_COUNT];
    private final MultiProperty[] mContentProperties = new MultiProperty[CONTENT_SOURCE_COUNT];
    private final Set<Object> mPauseOwners = new HashSet<>();

    @Nullable
    private Listener mListener;

    /** Effective depth of all sources (used for wallpaper zoom). */
    private float mDepth = 0f;
    /**
     * Effective depth used for the background blur radius. When the window blur is paused (some
     * transition is rendering its own blur layer) only the transition's own state contribution is
     * suppressed; unrelated independent sources (open folder, quick launch overlay, widget sheet)
     * still own their blur.
     */
    private float mBlurDepth = 0f;
    /** Effective content blur last applied to the content targets, -1 = unknown. */
    private float mAppliedContentBlur = -1f;

    public LauncherBlurArbiter(Launcher launcher) {
        mLauncher = launcher;
        mDepthFactory = new MultiPropertyFactory<>(this, DEPTH_AGGREGATED,
                DEPTH_SOURCE_COUNT, Float::max);
        mContentFactory = new MultiPropertyFactory<>(this, CONTENT_AGGREGATED,
                CONTENT_SOURCE_COUNT, Float::max);
        for (int i = 0; i < DEPTH_SOURCE_COUNT; i++) {
            mDepthProperties[i] = mDepthFactory.get(i);
        }
        for (int i = 0; i < CONTENT_SOURCE_COUNT; i++) {
            mContentProperties[i] = mContentFactory.get(i);
        }
    }

    /** Registers the only consumer of the effective depth (the launcher depth controller). */
    public void setListener(@Nullable Listener listener) {
        mListener = listener;
    }

    /** Returns the property representing {@code source}'s depth request. */
    public MultiProperty getDepthProperty(int source) {
        return mDepthProperties[source];
    }

    /** Convenience setter for depth sources that are not animated. */
    public void setSourceDepth(int source, float depth) {
        getDepthProperty(source).setValue(Math.max(0f, depth));
    }

    /** Returns the property representing {@code source}'s content blur request (pixels). */
    public MultiProperty getContentBlurProperty(int source) {
        return mContentProperties[source];
    }

    /** Convenience setter for content blur sources. */
    public void setSourceContentBlur(int source, float radius) {
        getContentBlurProperty(source).setValue(Math.max(0f, radius));
    }

    /** @return the effective (already quantized) wallpaper depth, used for wallpaper zoom. */
    public float getDepth() {
        return mDepth;
    }

    /** @return the effective depth for the background blur radius (pause aware). */
    public float getBlurDepth() {
        return mBlurDepth;
    }

    /** @return the effective content blur in pixels, as last applied. */
    public float getAppliedContentBlur() {
        return Math.max(0f, mAppliedContentBlur);
    }

    // ---------------------------------------------------------------------------------------
    // Pause handling
    // ---------------------------------------------------------------------------------------

    /**
     * Adds or removes {@code owner}'s request to pause the window blur.
     *
     * <p>A pause suppresses the blur contribution of the transition's own (state) depth, because
     * that transition renders the blur with its own surface layer. It does not hide blur owned by
     * independent mechanisms: an open folder, the quick launch overlay or the widget sheet keep
     * their blur even while an app-to-home transition is still running, so their blur does not
     * "pop in" when the transition finishes. The paused state depth is still used for the
     * wallpaper zoom.
     *
     * <p>Owners are tracked independently. A forgotten release from one owner therefore cannot
     * cancel a pause that another owner still holds, and releasing an owner that never paused is
     * harmless.
     */
    public void setBlursPaused(Object owner, boolean paused) {
        if (paused) {
            mPauseOwners.add(owner);
        } else {
            mPauseOwners.remove(owner);
        }
        recomputeDepths();
    }

    public boolean isBlursPaused() {
        return !mPauseOwners.isEmpty();
    }

    // ---------------------------------------------------------------------------------------
    // Application
    // ---------------------------------------------------------------------------------------

    private void applyAggregatedDepth(float depth) {
        recomputeDepths();
    }

    private void recomputeDepths() {
        float maxDepth = 0f;
        float maxNonStateDepth = 0f;
        for (int i = 0; i < DEPTH_SOURCE_COUNT; i++) {
            float value = mDepthProperties[i].getValue();
            maxDepth = Math.max(maxDepth, value);
            if (i != DEPTH_STATE) {
                maxNonStateDepth = Math.max(maxNonStateDepth, value);
            }
        }
        float depthF = quantizeDepth(maxDepth);
        // While the window blur is paused for a transition, the transition's own (state) depth is
        // still used for the wallpaper zoom, but its blur is handled by the transition's own
        // layer. Independent sources must keep their blur: an open folder opened while the
        // transition is still running would otherwise lose its wallpaper blur until the
        // transition ends.
        float blurDepthF = quantizeDepth(isBlursPaused() ? maxNonStateDepth : maxDepth);
        if (Float.compare(mDepth, depthF) == 0 && Float.compare(mBlurDepth, blurDepthF) == 0) {
            return;
        }
        mDepth = depthF;
        mBlurDepth = blurDepthF;
        if (mListener != null) {
            mListener.onBlurSourcesChanged();
        }
    }

    private float quantizeDepth(float depth) {
        // Round out the depth to dedupe frequent, non-perceptable updates, but always apply the
        // exact target state depth.
        float targetStateDepth = mLauncher.getStateManager().getState().getDepth(mLauncher);
        if (depth == targetStateDepth) {
            return depth;
        }
        return ((int) (depth * 256)) / 256f;
    }

    private void applyAggregatedContentBlur(float blur) {
        if (Float.compare(mAppliedContentBlur, blur) == 0) {
            return;
        }
        mAppliedContentBlur = blur;
        writeContentBlur(blur);
    }

    private void writeContentBlur(float blur) {
        RenderEffect effect = blur > 0f
                ? RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)
                : null;
        List<View> targets = mLauncher.getDepthBlurTargets();
        for (View target : targets) {
            if (target != null) {
                target.setRenderEffect(effect);
            }
        }
    }

    /**
     * Clears the applied content effect without changing any source.
     *
     * <p>This is the arbiter's equivalent of writing {@code setRenderEffect(null)} directly. The
     * cached "last applied" value is invalidated, so the next request (even with an unchanged
     * value) writes the effect again.
     */
    public void clear() {
        mAppliedContentBlur = -1f;
        List<View> targets = mLauncher.getDepthBlurTargets();
        for (View target : targets) {
            if (target != null) {
                target.setRenderEffect(null);
            }
        }
    }

    /** Drops every source and pause request. Used when the launcher is being torn down. */
    public void reset() {
        for (MultiProperty property : mDepthProperties) {
            property.setValue(0f);
        }
        for (MultiProperty property : mContentProperties) {
            property.setValue(0f);
        }
        mPauseOwners.clear();
        clear();
    }

    /** @return all depth source values, for dumps. */
    public List<String> dumpSources() {
        List<String> out = new ArrayList<>();
        out.add("depth: state=" + mDepthProperties[DEPTH_STATE].getValue()
                + " widget=" + mDepthProperties[DEPTH_WIDGET].getValue()
                + " folder=" + mDepthProperties[DEPTH_FOLDER].getValue()
                + " overlay=" + mDepthProperties[DEPTH_OVERLAY].getValue()
                + " effective=" + mDepth
                + " blurEffective=" + mBlurDepth);
        out.add("content: state=" + mContentProperties[CONTENT_STATE].getValue()
                + " folder=" + mContentProperties[CONTENT_FOLDER].getValue()
                + " overlay=" + mContentProperties[CONTENT_OVERLAY].getValue()
                + " effective=" + mAppliedContentBlur);
        out.add("paused=" + isBlursPaused());
        return out;
    }
}
