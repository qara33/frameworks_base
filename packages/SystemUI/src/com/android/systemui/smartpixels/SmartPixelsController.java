/*
 * SPDX-FileCopyrightText: 2018 CarbonROM
 * SPDX-FileCopyrightText: 2026 LOS+ Community Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.smartpixels;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Lightweight system-overlay controller for OLED Smart Pixels.
 * Turns off a configurable grid of pixels and shifts the grid periodically
 * to reduce burn-in risk.
 */
public final class SmartPixelsController {

    // 4x4 bitmasks representing 12.5%, 25%, 37.5%, 50%, 62.5%, 75%, 87.5% pixels off.
    private static final int[] PATTERNS = {
        0b1000_0000_0010_0000, // 0: 12.5%
        0b1010_0000_0101_0000, // 1: 25%
        0b1010_0100_0101_0010, // 2: 37.5%
        0b1010_0101_1010_0101, // 3: 50%
        0b1110_0101_1011_0101, // 4: 62.5%
        0b1110_1101_1011_0111, // 5: 75%
        0b1111_1101_1111_0111, // 6: 87.5%
    };

    private static SmartPixelsController sInstance;

    private final Context mContext;
    private final WindowManager mWindowManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private PixelGridView mOverlayView;
    private boolean mStarted;
    private boolean mEnabled;
    private int mPattern = 3;
    private int mShiftMinutes = 15;
    private int mShiftOffset;

    private final Runnable mShiftRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mEnabled || mOverlayView == null || mShiftMinutes <= 0) {
                return;
            }
            mShiftOffset = (mShiftOffset + 1) & 3;
            mOverlayView.invalidate();
            mHandler.postDelayed(this, mShiftMinutes * 60_000L);
        }
    };

    private final ContentObserver mObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            updateState();
        }
    };

    private SmartPixelsController(Context context) {
        mContext = context.getApplicationContext();
        mWindowManager = mContext.getSystemService(WindowManager.class);
    }

    public static synchronized SmartPixelsController getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new SmartPixelsController(context);
        }
        return sInstance;
    }

    public void start() {
        if (mStarted) {
            return;
        }
        mStarted = true;
        final ContentResolver cr = mContext.getContentResolver();
        cr.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SMART_PIXELS_ENABLE),
                false, mObserver, UserHandle.USER_ALL);
        cr.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SMART_PIXELS_PATTERN),
                false, mObserver, UserHandle.USER_ALL);
        cr.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SMART_PIXELS_SHIFT_TIMEOUT),
                false, mObserver, UserHandle.USER_ALL);
        updateState();
    }

    private void updateState() {
        final ContentResolver cr = mContext.getContentResolver();
        final boolean enable = Settings.System.getIntForUser(
                cr, Settings.System.SMART_PIXELS_ENABLE, 0, UserHandle.USER_CURRENT) == 1;
        final int pattern = Math.max(0, Math.min(PATTERNS.length - 1,
                Settings.System.getIntForUser(
                        cr, Settings.System.SMART_PIXELS_PATTERN, 3, UserHandle.USER_CURRENT)));
        final int shiftMinutes = Math.max(0, Math.min(60,
                Settings.System.getIntForUser(
                        cr, Settings.System.SMART_PIXELS_SHIFT_TIMEOUT, 15,
                        UserHandle.USER_CURRENT)));

        mEnabled = enable;
        mPattern = pattern;
        mShiftMinutes = shiftMinutes;

        mHandler.removeCallbacks(mShiftRunnable);

        if (!mEnabled) {
            removeOverlay();
            return;
        }
        ensureOverlay();
        if (mOverlayView == null) {
            return;
        }
        mOverlayView.setPattern(PATTERNS[mPattern]);
        if (mShiftMinutes > 0) {
            mHandler.postDelayed(mShiftRunnable, mShiftMinutes * 60_000L);
        }
    }

    private void ensureOverlay() {
        if (mOverlayView != null || mWindowManager == null) {
            return;
        }
        final PixelGridView view = new PixelGridView(mContext);
        final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("SmartPixelsOverlay");
        try {
            mWindowManager.addView(view, lp);
            mOverlayView = view;
        } catch (RuntimeException ignored) {
            mOverlayView = null;
        }
    }

    private void removeOverlay() {
        final PixelGridView view = mOverlayView;
        mOverlayView = null;
        if (view == null || mWindowManager == null) {
            return;
        }
        view.clearPattern();
        try {
            mWindowManager.removeViewImmediate(view);
        } catch (RuntimeException ignored) {
        }
    }

    private final class PixelGridView extends View {
        private final Paint mPaint = new Paint();
        private Bitmap mTile;

        PixelGridView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setPattern(int mask) {
            final Bitmap bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    final int bit = (y * 4) + x;
                    final boolean off = ((mask >> (15 - bit)) & 1) == 1;
                    bmp.setPixel(x, y, off ? Color.BLACK : Color.TRANSPARENT);
                }
            }
            if (mTile != null && !mTile.isRecycled()) {
                mTile.recycle();
            }
            mTile = bmp;
            mPaint.setShader(new BitmapShader(mTile, Shader.TileMode.REPEAT,
                    Shader.TileMode.REPEAT));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (mTile == null || mTile.isRecycled()) {
                return;
            }
            canvas.save();
            canvas.translate(mShiftOffset, mShiftOffset);
            canvas.drawRect(-4, -4, getWidth() + 4, getHeight() + 4, mPaint);
            canvas.restore();
        }

        void clearPattern() {
            mPaint.setShader(null);
            if (mTile != null && !mTile.isRecycled()) {
                mTile.recycle();
            }
            mTile = null;
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            clearPattern();
        }
    }
}
