/*
   Android Touch Pointer view

   Copyright 2013 Thincast Technologies GmbH, Author: Martin Fleisz
   Copyright 2026 Ibrahim Sevinc <ibrahim.sevinc.mail@gmail.com>

   This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
   If a copy of the MPL was not distributed with this file, You can obtain one at
   http://mozilla.org/MPL/2.0/.
*/

package com.freerdp.freerdpcore.presentation;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;

import com.freerdp.freerdpcore.R;
import com.freerdp.freerdpcore.utils.Mouse;

// Full-screen overlay hosting a draggable touch-pointer button cluster.
public class TouchPointerView extends FrameLayout
{
	private static final int SCROLL_TICK_MS = 16;
	private static final float SCROLL_DEADZONE_DP = 8f;  // no scroll within this of the press point
	private static final float SCROLL_NPS_PER_DP = 0.6f; // notches/sec added per dp past deadzone
	private static final float SCROLL_MAX_NPS = 25f;     // max scroll speed (notches/sec)
	private static final int LONG_PRESS_MS = 500;

	private View cluster;
	private ImageView cursor;

	private TouchPointerListener listener = null;

	private float density;
	private int touchSlop;
	private boolean placed = false;

	// puck drag state
	private float downRawX, downRawY, startTransX, startTransY;
	// Anchor flip: the puck never moves; near the right/bottom edge
	// the hotspot swaps to the opposite corner of the cluster and
	// the side buttons mirror, so every corner stays reachable.
	private boolean flipX = false, flipY = false;
	private float flipProgressX = 0f, flipProgressY = 0f;
	private float cursorOffsetX, cursorOffsetY;
	private final java.util.Map<View, int[]> buttonHome = new java.util.HashMap<>();
	private boolean dragging = false;
	private boolean holdDragging = false;

	private int cursorTint;

	private final Handler uiHandler = new Handler(Looper.getMainLooper());
	private final Runnable longPress = () ->
	{
		if (!dragging && !holdDragging)
		{
			holdDragging = true;
			sendLeft(true);
		}
	};

	private final RateScroller vScroller = new RateScroller(false);
	private final RateScroller hScroller = new RateScroller(true);

	// A scroll button held down: the displacement from the press point sets the scroll rate.
	private final class RateScroller implements Runnable
	{
		private final boolean horizontal;
		private View button;
		private float anchor, current, accum, baseDim;
		private boolean active;
		private ValueAnimator animator;

		RateScroller(boolean horizontal)
		{
			this.horizontal = horizontal;
		}

		void attach(View v)
		{
			button = v;
			v.setOnTouchListener((view, e) -> onTouch(e));
		}

		// negated on Y so that a positive displacement always means a positive scroll
		private float pos(MotionEvent e)
		{
			return horizontal ? e.getRawX() : -e.getRawY();
		}

		private void send(int notch)
		{
			if (listener == null)
				return;
			if (horizontal)
				listener.onTouchPointerHScroll(notch);
			else
				listener.onTouchPointerScroll(notch);
		}

		private boolean onTouch(MotionEvent e)
		{
			switch (e.getActionMasked())
			{
				case MotionEvent.ACTION_DOWN:
					anchor = current = pos(e);
					accum = 1.0f;
					active = true;
					uiHandler.post(this);
					button.setActivated(true);
					button.bringToFront();
					morph(true);
					return true;
				case MotionEvent.ACTION_MOVE:
					current = pos(e);
					return true;
				case MotionEvent.ACTION_UP:
				case MotionEvent.ACTION_CANCEL:
					stop();
					return true;
			}
			return false;
		}

		void stop()
		{
			uiHandler.removeCallbacks(this);
			// collapsing a button that never grew would animate it to its unmeasured size of zero
			if (!active)
				return;
			active = false;
			button.setActivated(false);
			morph(false);
		}

		@Override public void run()
		{
			float dispDp = (current - anchor) / density;
			float adisp = Math.abs(dispDp);
			if (adisp <= SCROLL_DEADZONE_DP)
			{
				accum = 1.0f; // primed: fire a notch immediately on leaving the deadzone
			}
			else
			{
				float nps =
				    Math.min((adisp - SCROLL_DEADZONE_DP) * SCROLL_NPS_PER_DP, SCROLL_MAX_NPS);
				accum += nps * SCROLL_TICK_MS / 1000f;
				int notch = dispDp > 0 ? Mouse.WHEEL_DELTA : -Mouse.WHEEL_DELTA;
				while (accum >= 1.0f)
				{
					accum -= 1.0f;
					send(notch);
				}
			}
			uiHandler.postDelayed(this, SCROLL_TICK_MS);
		}

		// grow the button into a pill along the scroll axis (covering its neighbours) and back
		private void morph(boolean expand)
		{
			float from = horizontal ? button.getWidth() : button.getHeight();
			if (baseDim == 0)
				baseDim = from;
			float target =
			    expand ? getResources().getDimensionPixelSize(R.dimen.tp_cluster_size) : baseDim;
			if (animator != null)
				animator.cancel();
			animator = ValueAnimator.ofFloat(from, target);
			animator.setDuration(140);
			animator.addUpdateListener(a -> {
				float val = (float)a.getAnimatedValue();
				ViewGroup.LayoutParams lp = button.getLayoutParams();
				if (horizontal)
				{
					lp.width = Math.round(val);
					button.setTranslationX(-(val - baseDim) / 2.0f);
				}
				else
				{
					lp.height = Math.round(val);
					button.setTranslationY(-(val - baseDim) / 2.0f);
				}
				button.setLayoutParams(lp);
			});
			animator.start();
		}
	}

	public TouchPointerView(Context context)
	{
		this(context, null);
	}

	public TouchPointerView(Context context, AttributeSet attrs)
	{
		this(context, attrs, 0);
	}

	public TouchPointerView(Context context, AttributeSet attrs, int defStyle)
	{
		super(context, attrs, defStyle);
		initTouchPointer(context);
	}

	private void initTouchPointer(Context context)
	{
		density = getResources().getDisplayMetrics().density;
		touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
		cursorTint = ContextCompat.getColor(context, R.color.tp_icon);
		setClipChildren(false);

		LayoutInflater.from(context).inflate(R.layout.touch_pointer, this, true);
		cluster = findViewById(R.id.tp_cluster);
		cursor = findViewById(R.id.tp_cursor);
		vScroller.attach(findViewById(R.id.tp_scroll));
		hScroller.attach(findViewById(R.id.tp_hscroll));

		findViewById(R.id.tp_puck).setOnTouchListener((v, e) -> onPuckTouch(e));

		findViewById(R.id.tp_close).setOnClickListener(v -> {
			if (listener != null)
				listener.onTouchPointerClose();
		});
		findViewById(R.id.tp_rclick).setOnClickListener(v -> {
			sendRight(true);
			sendRight(false);
		});
		findViewById(R.id.tp_mclick).setOnClickListener(v -> {
			sendMiddle(true);
			sendMiddle(false);
		});
		findViewById(R.id.tp_reset).setOnClickListener(v -> {
			if (listener != null)
				listener.onTouchPointerResetScrollZoom();
		});
		findViewById(R.id.tp_keyboard).setOnClickListener(v -> {
			if (listener != null)
				listener.onTouchPointerToggleKeyboard();
		});

		// remember each side button's home position for mirroring;
		// the puck (centre) and cursor never mirror
		int[] sideIds = { R.id.tp_rclick, R.id.tp_mclick, R.id.tp_close, R.id.tp_scroll,
		                  R.id.tp_reset, R.id.tp_hscroll, R.id.tp_keyboard };
		for (int id : sideIds)
		{
			View v = findViewById(id);
			FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)v.getLayoutParams();
			buttonHome.put(v, new int[] { lp.leftMargin, lp.topMargin, lp.width, lp.height });
		}
	}

	public void setTouchPointerListener(TouchPointerListener listener)
	{
		this.listener = listener;
	}

	public int getPointerWidth()
	{
		return cluster.getWidth() > 0
		    ? cluster.getWidth()
		    : getResources().getDimensionPixelSize(R.dimen.tp_cluster_size);
	}

	public int getPointerHeight()
	{
		return cluster.getHeight() > 0
		    ? cluster.getHeight()
		    : getResources().getDimensionPixelSize(R.dimen.tp_cluster_size);
	}

	public float[] getPointerPosition()
	{
		int[] h = hotspot();
		return new float[] { h[0], h[1] };
	}

	// click hotspot == cursor tip == the anchored cluster corner
	private int[] hotspot()
	{
		int x = (int)(cluster.getX() + flipProgressX * (cluster.getWidth() - 1));
		int y = (int)(cluster.getY() + flipProgressY * (cluster.getHeight() - 1));
		return new int[] { x, y };
	}

	private void applyFlip()
	{
		int cw = cluster.getWidth();
		int ch = cluster.getHeight();
		for (java.util.Map.Entry<View, int[]> e : buttonHome.entrySet())
		{
			int[] home = e.getValue();
			FrameLayout.LayoutParams lp =
			    (FrameLayout.LayoutParams)e.getKey().getLayoutParams();
			lp.leftMargin = flipX ? cw - home[0] - home[2] : home[0];
			lp.topMargin = flipY ? ch - home[1] - home[3] : home[1];
			e.getKey().setLayoutParams(lp);
		}
		updateCursorTranslation();
	}

	private void updateCursorTranslation()
	{
		if (cursor == null || cluster == null)
			return;
		cursor.setTranslationX(cursorOffsetX + flipProgressX * (cluster.getWidth() - 1));
		cursor.setTranslationY(cursorOffsetY + flipProgressY * (cluster.getHeight() - 1));
	}

	private void sendLeft(boolean down)
	{
		int[] h = hotspot();
		if (listener != null)
			listener.onTouchPointerLeftClick(h[0], h[1], down);
	}

	private void sendRight(boolean down)
	{
		int[] h = hotspot();
		if (listener != null)
			listener.onTouchPointerRightClick(h[0], h[1], down);
	}

	private void sendMiddle(boolean down)
	{
		int[] h = hotspot();
		if (listener != null)
			listener.onTouchPointerMiddleClick(h[0], h[1], down);
	}

	private void sendMove()
	{
		int[] h = hotspot();
		if (listener != null)
			listener.onTouchPointerMove(h[0], h[1]);
	}

	private void setClusterTranslation(float tx, float ty)
	{
		float maxX = getWidth() - cluster.getWidth();
		float maxY = getHeight() - cluster.getHeight();
		if (tx < 0)
			tx = 0;
		if (ty < 0)
			ty = 0;
		if (maxX > 0 && tx > maxX)
			tx = maxX;
		if (maxY > 0 && ty > maxY)
			ty = maxY;
		cluster.setTranslationX(tx);
		cluster.setTranslationY(ty);
		// In the last cluster-width before the edge, slide the
		// hotspot along the cluster edge to the opposite corner,
		// so no screen area is skipped by a jump. Buttons mirror
		// once the hotspot passes the halfway point.
		float zoneX = cluster.getWidth();
		float zoneY = cluster.getHeight();
		flipProgressX = maxX > 0 ? (tx - (maxX - zoneX)) / zoneX : 0f;
		flipProgressY = maxY > 0 ? (ty - (maxY - zoneY)) / zoneY : 0f;
		flipProgressX = Math.max(0f, Math.min(1f, flipProgressX));
		flipProgressY = Math.max(0f, Math.min(1f, flipProgressY));
		boolean newFlipX = flipProgressX > 0.5f;
		boolean newFlipY = flipProgressY > 0.5f;
		if (newFlipX != flipX || newFlipY != flipY)
		{
			flipX = newFlipX;
			flipY = newFlipY;
			applyFlip();
		}
		else
		{
			updateCursorTranslation();
		}
	}

	@Override protected void onLayout(boolean changed, int l, int t, int r, int b)
	{
		super.onLayout(changed, l, t, r, b);
		if (!placed && getWidth() > 0 && cluster.getWidth() > 0)
		{
			placed = true;
			setClusterTranslation((getWidth() - cluster.getWidth()) / 2.0f,
			                      (getHeight() - cluster.getHeight()) / 2.0f);
		}
		else
		{
			setClusterTranslation(cluster.getTranslationX(), cluster.getTranslationY());
		}
	}

	private boolean onPuckTouch(MotionEvent e)
	{
		switch (e.getActionMasked())
		{
			case MotionEvent.ACTION_DOWN:
				downRawX = e.getRawX();
				downRawY = e.getRawY();
				startTransX = cluster.getTranslationX();
				startTransY = cluster.getTranslationY();
				dragging = false;
				holdDragging = false;
				uiHandler.postDelayed(longPress, LONG_PRESS_MS);
				return true;
			case MotionEvent.ACTION_MOVE:
			{
				float dx = e.getRawX() - downRawX;
				float dy = e.getRawY() - downRawY;
				if (!dragging && Math.hypot(dx, dy) > touchSlop)
				{
					dragging = true;
					if (!holdDragging)
						uiHandler.removeCallbacks(longPress);
				}
				if (dragging || holdDragging)
				{
					setClusterTranslation(startTransX + dx, startTransY + dy);
					sendMove();
				}
				return true;
			}
			case MotionEvent.ACTION_UP:
				uiHandler.removeCallbacks(longPress);
				if (holdDragging)
				{
					sendLeft(false);
					holdDragging = false;
				}
				else if (!dragging)
				{
					// tap -> left click (two quick taps register as a double-click)
					sendLeft(true);
					sendLeft(false);
				}
				if (listener != null)
					listener.onTouchPointerMoveEnd();
				return true;
			case MotionEvent.ACTION_CANCEL:
				uiHandler.removeCallbacks(longPress);
				if (holdDragging)
				{
					sendLeft(false);
					holdDragging = false;
				}
				if (listener != null)
					listener.onTouchPointerMoveEnd();
				return true;
		}
		return false;
	}

	// Nothing delivers an UP once the overlay is gone, so the held-button timers have to be
	// killed explicitly or they keep re-posting forever.
	private void cancelHeldGestures()
	{
		// reachable from onVisibilityChanged before our field initializers have run
		if (uiHandler == null)
			return;
		uiHandler.removeCallbacks(longPress);
		vScroller.stop();
		hScroller.stop();
	}

	@Override protected void onDetachedFromWindow()
	{
		cancelHeldGestures();
		super.onDetachedFromWindow();
	}

	@Override protected void onVisibilityChanged(View changedView, int visibility)
	{
		super.onVisibilityChanged(changedView, visibility);
		if (visibility != VISIBLE)
			cancelHeldGestures();
	}

	// Set the real remote cursor bitmap (null clears to the fallback); never recycled.
	public void setRemoteCursor(int[] pixels, int width, int height, int hotX, int hotY)
	{
		ViewGroup.LayoutParams lp = cursor.getLayoutParams();
		if (pixels == null || width <= 0 || height <= 0)
		{
			cursor.setImageResource(R.drawable.ic_cursor);
			ImageViewCompat.setImageTintList(cursor, ColorStateList.valueOf(cursorTint));
			int s = getResources().getDimensionPixelSize(R.dimen.tp_cursor_size);
			lp.width = s;
			lp.height = s;
			cursor.setLayoutParams(lp);
			cursorOffsetX = 0;
			cursorOffsetY = 0;
			updateCursorTranslation();
			return;
		}
		Bitmap bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
		float scale = 40 * density / height;
		if (scale < 1.2f)
			scale = 1.2f;
		if (scale > 3.0f)
			scale = 3.0f;
		ImageViewCompat.setImageTintList(cursor, null);
		// filterBitmap=false -> nearest-neighbour scaling keeps the small cursor crisp
		BitmapDrawable bd = new BitmapDrawable(getResources(), bmp);
		bd.setFilterBitmap(false);
		cursor.setImageDrawable(bd);
		lp.width = Math.round(width * scale);
		lp.height = Math.round(height * scale);
		cursor.setLayoutParams(lp);
		// place the bitmap hotspot pixel on the anchored corner
		cursorOffsetX = -hotX * scale;
		cursorOffsetY = -hotY * scale;
		updateCursorTranslation();
	}

	// touch pointer listener - triggered when an action field is hit
	public interface TouchPointerListener
	{
		void onTouchPointerClose();

		void onTouchPointerLeftClick(int x, int y, boolean down);

		void onTouchPointerRightClick(int x, int y, boolean down);

		void onTouchPointerMiddleClick(int x, int y, boolean down);

		void onTouchPointerMove(int x, int y);

		void onTouchPointerMoveEnd();

		void onTouchPointerScroll(int amount);

		void onTouchPointerHScroll(int amount);

		void onTouchPointerToggleKeyboard();

		void onTouchPointerResetScrollZoom();
	}
}
