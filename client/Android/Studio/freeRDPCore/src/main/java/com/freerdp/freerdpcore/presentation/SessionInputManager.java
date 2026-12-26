/*
   Android Session Input Manager

   Copyright 2026 Ibrahim Sevinc <ibrahim.sevinc.mail@gmail.com>

   This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
   If a copy of the MPL was not distributed with this file, You can obtain one at
   http://mozilla.org/MPL/2.0/.
*/

package com.freerdp.freerdpcore.presentation;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import com.freerdp.freerdpcore.services.LibFreeRDP;
import com.freerdp.freerdpcore.utils.KeyboardMapper;
import com.freerdp.freerdpcore.utils.Mouse;

public class SessionInputManager
    implements SessionView.SessionViewListener, TouchPointerView.TouchPointerListener,
               KeyboardMapper.KeyProcessingListener, ExtendedKeyboardView.Listener
{
	private static final String TAG = "FreeRDP.SessionInputManager";

	private static final int SCROLLING_TIMEOUT = 16;
	private static final int SCROLLING_DISTANCE = 12;
	private static final int SCROLLING_EDGE_MARGIN = 16;
	private static final int MOVE_EVENT_THROTTLE_MS = 16;

	private static final int MSG_SEND_MOVE_EVENT = 1;
	private static final int MSG_SCROLLING_REQUESTED = 2;

	private final Context context;
	private final KeyboardMapper keyboardMapper;
	private final ScrollView2D scrollView;
	private final SessionView sessionView;
	private final TouchPointerView touchPointerView;
	private final ExtendedKeyboardView keyboard;
	private final PinchZoomListener pinchZoomListener = new PinchZoomListener();

	// Native FreeRDP instance handle. 0 until attachSession() is called (i.e. before connect).
	private long instance = 0;
	private Bitmap bitmap;
	private int screenWidth;
	private int screenHeight;
	private long lastMoveSentTime = 0;
	// Last pointer position in session coordinates. Wheel events must
	// carry it: Windows scrolls the window under the pointer, so a
	// wheel event at (0, 0) lands on the top-left corner and does
	// nothing in the app the user is actually pointing at.
	private long lastWheelToastTime = 0;
	// HarmonyOS unknown-pointer wheel sequence state (see below)
	private boolean unknownWheelActive = false;
	private float unknownWheelLastY = 0;
	private float unknownWheelAccumDy = 0;
	private float unknownWheelTotalDy = 0;
	private int unknownWheelEmitted = 0;
	private int lastPointerX = 0;
	private int lastPointerY = 0;
	// edge-pan state: pushing the disc past the right/bottom edge pans
	// the session view so a blank strip opens on that side and the
	// hotspot can reach the far edge; dragging back restores the view
	private boolean edgePannedX = false;
	private boolean edgePannedY = false;
	private int edgeBaseScrollX = 0;
	private int edgeBaseScrollY = 0;
	private float edgeLastOverX = 0;
	private float edgeLastOverY = 0;
	private float edgeAnchorX = Float.NaN;
	private float edgeAnchorY = Float.NaN;
	private final Runnable edgePanX = () -> runEdgePanX();
	private final Runnable edgePanY = () -> runEdgePanY();
	// we asked the IME to show; the window has not necessarily animated it in yet
	private boolean softInputRequested = false;
	// the IME reported a non-zero inset, i.e. it really is on screen
	private boolean softInputVisible = false;

	private final Handler handler;

	public SessionInputManager(Context context, ScrollView2D scrollView, SessionView sessionView,
	                           TouchPointerView touchPointerView, ExtendedKeyboardView keyboard)
	{
		this.context = context;
		this.scrollView = scrollView;
		this.sessionView = sessionView;
		this.touchPointerView = touchPointerView;
		this.keyboard = keyboard;
		this.handler = new InputHandler();

		this.keyboardMapper = new KeyboardMapper();
		this.keyboardMapper.init(context);

		keyboard.setListener(this);
	}

	// Binds this manager to a live FreeRDP session. Until called, all input events are dropped.
	public void attachSession(long instance, Bitmap surface)
	{
		this.instance = instance;
		this.bitmap = surface;
		this.lastMoveSentTime = 0;
		keyboardMapper.reset(this);
	}

	// Called when the session bitmap is created or replaced (OnSettingsChanged / OnGraphicsResize).
	public void setBitmap(Bitmap bitmap)
	{
		this.bitmap = bitmap;
	}

	// Returns a listener that can be wired into a ScaleGestureDetector for pinch-to-zoom.
	public ScaleGestureDetector.OnScaleGestureListener getPinchZoomListener()
	{
		return pinchZoomListener;
	}

	// Called once the screen dimensions are known (onGlobalLayout) and on bindSession.
	public void setScreenSize(int width, int height)
	{
		this.screenWidth = width;
		this.screenHeight = height;
	}

	// Shows or hides the key bar together with the system IME.
	public void toggleKeyboard()
	{
		if (keyboard.getVisibility() == View.VISIBLE)
		{
			hideKeyboards();
		}
		else
		{
			keyboard.setExpanded(false, false);
			keyboard.setVisibility(View.VISIBLE);
			setSoftInputState(true);
		}
	}

	// Called from onPause and back-press handling.
	public void hideKeyboards()
	{
		keyboard.setExpanded(false, false);
		keyboard.setVisibility(View.GONE);
		setSoftInputState(false);
		keyboardMapper.clearlAllModifiers();
		// the IME dismiss animation may re-show the nav bar after the refresh above
		scrollView.post(this::refreshSystemBars);
	}

	// Returns true if the back press was consumed by the keyboard.
	public boolean handleKeyboardBack()
	{
		if (keyboard.getVisibility() != View.VISIBLE)
			return false;

		if (keyboard.isExpanded())
		{
			keyboard.setExpanded(false, false);
			// deliberately no IME here, so the next back press hides the bar as well
			refreshSystemBars();
			scrollView.requestApplyInsets();
			return true;
		}

		hideKeyboards();
		return true;
	}

	// True if the system soft keyboard (IME) is up or on its way up.
	public boolean isSoftInputActive()
	{
		return keyboard.getVisibility() == View.VISIBLE && (softInputRequested || softInputVisible);
	}

	// Fed from the window insets listener. The IME only counts as gone once it has been seen on
	// screen: the insets pass right after showSoftInput() still reports a zero inset.
	public void onImeVisibilityChanged(boolean visible)
	{
		if (visible == softInputVisible)
			return;
		softInputVisible = visible;
		if (!visible)
			softInputRequested = false;
		refreshSystemBars();
	}

	private void refreshSystemBars()
	{
		if (context instanceof SessionActivity)
			((SessionActivity)context).hideSystemBars();
	}

	private void setSoftInputState(boolean state)
	{
		softInputRequested = state;
		if (!state)
			softInputVisible = false;
		InputMethodManager mgr =
		    (InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE);

		if (state)
		{
			sessionView.requestFocus();
			mgr.showSoftInput(sessionView, InputMethodManager.SHOW_IMPLICIT);
		}
		else
		{
			mgr.hideSoftInputFromWindow(sessionView.getWindowToken(), 0);
		}
		refreshSystemBars();
		scrollView.requestApplyInsets();
	}

	// Cancels any pending delayed-move events; called on connection failure / disconnect.
	public void cancelPendingEvents()
	{
		handler.removeMessages(MSG_SEND_MOVE_EVENT);
	}


	// Some HarmonyOS firmware (MatePad, HarmonyOS 4.2) never sends a
	// physical mouse wheel as ACTION_SCROLL. Each notch arrives as a
	// touchscreen-sourced down/move/up sequence with
	// toolType=UNKNOWN, buttonState=0 and zero scroll axes: two
	// vertical half-steps of about 32dp per notch, starting at the
	// cursor. Recognise that sequence and turn it back into wheel
	// notches. A downward sequence is a wheel-up notch (the firmware
	// synthesises a touch swipe, so content follows the swipe).
	// Returns true when the event belonged to such a sequence.
	public float getUnknownWheelTotalDy()
	{
		return unknownWheelTotalDy;
	}

	public int getUnknownWheelEmitted()
	{
		return unknownWheelEmitted;
	}

	public boolean onUnknownWheelTouch(MotionEvent e)
	{
		if (e.getPointerCount() != 1 ||
		    e.getToolType(0) != MotionEvent.TOOL_TYPE_UNKNOWN ||
		    (e.getSource() & InputDevice.SOURCE_TOUCHSCREEN) == 0 ||
		    (e.getSource() & InputDevice.SOURCE_MOUSE) != 0)
			return false;

		final float density = context.getResources().getDisplayMetrics().density;
		final float notchPx = 64f * density;
		switch (e.getActionMasked())
		{
			case MotionEvent.ACTION_DOWN:
				unknownWheelActive = true;
				unknownWheelLastY = e.getY();
				unknownWheelAccumDy = 0;
				unknownWheelTotalDy = 0;
				unknownWheelEmitted = 0;
				Point p = mapScreenCoordToSessionCoord((int)e.getX(), (int)e.getY());
				rememberPointer(p.x, p.y);
				return true;
			case MotionEvent.ACTION_MOVE:
				if (!unknownWheelActive)
					return false;
				float dy = e.getY() - unknownWheelLastY;
				unknownWheelLastY = e.getY();
				unknownWheelAccumDy += dy;
				unknownWheelTotalDy += dy;
				while (Math.abs(unknownWheelAccumDy) >= notchPx)
				{
					boolean down = unknownWheelAccumDy < 0;
					unknownWheelAccumDy += down ? notchPx : -notchPx;
					unknownWheelEmitted++;
					if (instance != 0)
						onSessionViewScroll(down);
				}
				return true;
			case MotionEvent.ACTION_UP:
			case MotionEvent.ACTION_CANCEL:
				if (!unknownWheelActive)
					return false;
				unknownWheelActive = false;
				// Density mismatch fallback: a clear sequence that never
				// reached the threshold still counts as one notch.
				if (unknownWheelEmitted == 0 && Math.abs(unknownWheelTotalDy) > 8f * density &&
				    instance != 0)
					onSessionViewScroll(unknownWheelTotalDy < 0);
				wheelToast("鸿蒙滚轮序列 dy=" + Math.round(unknownWheelTotalDy));
				return true;
			default:
				return false;
		}
	}

	// Forwards a physical-mouse scroll event (e.g. external mouse wheel) into the session.
	public boolean onGenericMotionEvent(MotionEvent e)
	{
		if (e.getAction() != MotionEvent.ACTION_SCROLL)
			return false;

		final float vScroll = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
		final float hScroll = e.getAxisValue(MotionEvent.AXIS_HSCROLL);
		// Temporary diagnostic: prove the wheel event arrived at all.
		wheelToast("收到滚轮事件 v=" + vScroll + " h=" + hScroll + " inst=" + instance);
		if (instance == 0)
			return false;
		if (vScroll != 0)
			onSessionViewScroll(vScroll > 0);
		if (hScroll != 0)
			onSessionViewHScroll(hScroll > 0);
		return true;
	}

	// Forwards an Android hardware-keyboard event into the session.
	public boolean onAndroidKeyEvent(KeyEvent event)
	{
		if (instance == 0)
			return false;
		// Read on every key, so a change in the settings applies without reconnecting.
		keyboardMapper.setPhysicalKeyboardDeviceLayout(
		    ApplicationSettingsActivity.getPhysicalKeyboardDeviceLayout(context));
		return keyboardMapper.processAndroidKeyEvent(event);
	}

	// Text committed by the local IME. Each UTF-16 code unit goes through
	// the Unicode channel, so characters outside the BMP are sent as a
	// surrogate pair, matching what the RDP Unicode input expects.
	@Override public void onImeCommitText(CharSequence text)
	{
		if (instance == 0 || text == null)
			return;
		for (int i = 0; i < text.length(); i++)
		{
			char c = text.charAt(i);
			// A sticky modifier from the extended keyboard (e.g. Ctrl) must
			// still combine with the letter, so route plain ASCII letters
			// and digits through the normal key-event path in that case.
			if (keyboardMapper.hasStickyModifier() && isAsciiLetterOrDigit(c))
			{
				int keyCode = asciiToKeyCode(c);
				keyboardMapper.processAndroidKeyEvent(
				    new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
				keyboardMapper.processAndroidKeyEvent(
				    new KeyEvent(KeyEvent.ACTION_UP, keyCode));
			}
			else
				processUnicodeKey(c);
		}
	}

	@Override public void onImeDeleteSurroundingText(int beforeLength, int afterLength)
	{
		if (instance == 0)
			return;
		for (int i = 0; i < beforeLength; i++)
		{
			keyboardMapper.processAndroidKeyEvent(
			    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
			keyboardMapper.processAndroidKeyEvent(
			    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL));
		}
		for (int i = 0; i < afterLength; i++)
		{
			keyboardMapper.processAndroidKeyEvent(
			    new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL));
			keyboardMapper.processAndroidKeyEvent(
			    new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_FORWARD_DEL));
		}
	}

	@Override public boolean onImeKeyEvent(KeyEvent event)
	{
		return onAndroidKeyEvent(event);
	}

	private static boolean isAsciiLetterOrDigit(char c)
	{
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
		       (c >= '0' && c <= '9');
	}

	private static int asciiToKeyCode(char c)
	{
		if (c >= 'a' && c <= 'z')
			return KeyEvent.KEYCODE_A + (c - 'a');
		if (c >= 'A' && c <= 'Z')
			return KeyEvent.KEYCODE_A + (c - 'A');
		return KeyEvent.KEYCODE_0 + (c - '0');
	}

	// Handles a long-press on the BACK key by disconnecting the active session.
	// Returns true if the event was consumed.
	public boolean onAndroidKeyLongPress(int keyCode)
	{
		if (instance == 0)
			return false;
		if (keyCode == KeyEvent.KEYCODE_BACK)
		{
			LibFreeRDP.disconnect(instance);
			return true;
		}
		return false;
	}

	// If the "use back as Alt+F4" preference is enabled, sends Alt+F4 and returns true.
	public boolean handleBackAsAltF4()
	{
		if (instance == 0)
			return false;
		if (!ApplicationSettingsActivity.getUseBackAsAltf4(context))
			return false;
		keyboardMapper.sendAltF4();
		return true;
	}

	// Toggles touch-pointer overlay visibility (driven by the menu).
	public void toggleTouchPointer()
	{
		if (touchPointerView.getVisibility() == View.VISIBLE)
		{
			touchPointerView.setVisibility(View.INVISIBLE);
			sessionView.setTouchPointerPadding(0, 0);
		}
		else
		{
			touchPointerView.setVisibility(View.VISIBLE);
			sessionView.setTouchPointerPadding(touchPointerView.getPointerWidth(),
			                                   touchPointerView.getPointerHeight());
		}
	}

	// ****************************************************************************
	// Private helpers

	private void sendDelayedMoveEvent(int x, int y)
	{
		rememberPointer(x, y);
		final long now = SystemClock.uptimeMillis();
		final long elapsed = now - lastMoveSentTime;

		cancelDelayedMoveEvent();
		if (elapsed >= MOVE_EVENT_THROTTLE_MS)
		{
			lastMoveSentTime = now;
			LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getMoveEvent());
		}
		else
		{
			final long delay = MOVE_EVENT_THROTTLE_MS - elapsed;
			handler.sendMessageDelayed(Message.obtain(null, MSG_SEND_MOVE_EVENT, x, y), delay);
		}
	}

	// Temporary diagnostic: prove on screen whether a wheel event
	// was generated and sent, and at which session position.
	public void diagnosticToast(String what)
	{
		wheelToast(what);
	}

	private void wheelToast(String what)
	{
		long now = SystemClock.uptimeMillis();
		if (now - lastWheelToastTime < 700)
			return;
		lastWheelToastTime = now;
		Toast.makeText(context, what + " @" + lastPointerX + "," + lastPointerY,
		               Toast.LENGTH_SHORT)
		    .show();
	}

	private void rememberPointer(int x, int y)
	{
		lastPointerX = x;
		lastPointerY = y;
	}

	private void cancelDelayedMoveEvent()
	{
		handler.removeMessages(MSG_SEND_MOVE_EVENT);
	}

	private Point mapScreenCoordToSessionCoord(int x, int y)
	{
		View container = scrollView.getChildCount() > 0 ? scrollView.getChildAt(0) : sessionView;
		int mappedX = (int)((float)(x - container.getLeft() + scrollView.getScrollX()) /
		                    sessionView.getZoom());
		int mappedY = (int)((float)(y - container.getTop() + scrollView.getScrollY()) /
		                    sessionView.getZoom());
		if (bitmap != null)
		{
			if (mappedX < 0)
				mappedX = 0;
			if (mappedY < 0)
				mappedY = 0;
			if (mappedX > bitmap.getWidth())
				mappedX = bitmap.getWidth();
			if (mappedY > bitmap.getHeight())
				mappedY = bitmap.getHeight();
		}
		return new Point(mappedX, mappedY);
	}

	// ****************************************************************************
	// SessionView.SessionViewListener

	@Override public void onSessionViewBeginTouch()
	{
		scrollView.setScrollEnabled(false);
	}

	@Override public void onSessionViewEndTouch()
	{
		scrollView.setScrollEnabled(true);
	}

	@Override public void onSessionViewLeftTouch(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		cancelDelayedMoveEvent();
		rememberPointer(x, y);
		LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getLeftButtonEvent(context, down));
	}

	@Override public void onSessionViewMiddleTouch(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		cancelDelayedMoveEvent();
		rememberPointer(x, y);
		LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getMiddleButtonEvent(down));
	}

	@Override public void onSessionViewRightTouch(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		cancelDelayedMoveEvent();
		rememberPointer(x, y);
		LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getRightButtonEvent(context, down));
	}

	@Override public void onSessionViewMove(int x, int y)
	{
		if (instance == 0)
			return;
		sendDelayedMoveEvent(x, y);
	}

	@Override public void onSessionViewMouseMove(int x, int y)
	{
		if (instance == 0)
			return;
		rememberPointer(x, y);
		LibFreeRDP.sendCursorEvent(instance, x, y, Mouse.getMoveEvent());
	}

	@Override public void onSessionViewScroll(boolean down)
	{
		if (instance == 0)
			return;
		wheelToast(down ? "滚轮发送 向下" : "滚轮发送 向上");
		LibFreeRDP.sendCursorEvent(instance, lastPointerX, lastPointerY,
		                           Mouse.getScrollEvent(context, down));
	}

	@Override public void onSessionViewHScroll(boolean right)
	{
		if (instance == 0)
			return;
		wheelToast(right ? "横向滚轮发送 向右" : "横向滚轮发送 向左");
		LibFreeRDP.sendCursorEvent(instance, lastPointerX, lastPointerY,
		                           Mouse.getHScrollEvent(context, right));
	}

	// ****************************************************************************
	// TouchPointerView.TouchPointerListener

	@Override public void onTouchPointerClose()
	{
		touchPointerView.setVisibility(View.INVISIBLE);
		sessionView.setTouchPointerPadding(0, 0);
	}

	@Override public void onTouchPointerLeftClick(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		Point p = mapScreenCoordToSessionCoord(x, y);
		rememberPointer(p.x, p.y);
		LibFreeRDP.sendCursorEvent(instance, p.x, p.y, Mouse.getLeftButtonEvent(context, down));
	}

	@Override public void onTouchPointerRightClick(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		Point p = mapScreenCoordToSessionCoord(x, y);
		rememberPointer(p.x, p.y);
		LibFreeRDP.sendCursorEvent(instance, p.x, p.y, Mouse.getRightButtonEvent(context, down));
	}

	@Override public void onTouchPointerMiddleClick(int x, int y, boolean down)
	{
		if (instance == 0)
			return;
		Point p = mapScreenCoordToSessionCoord(x, y);
		rememberPointer(p.x, p.y);
		LibFreeRDP.sendCursorEvent(instance, p.x, p.y, Mouse.getMiddleButtonEvent(down));
	}

	@Override public void onTouchPointerMove(int x, int y)
	{
		if (instance == 0)
			return;
		Point p = mapScreenCoordToSessionCoord(x, y);
		rememberPointer(p.x, p.y);
		LibFreeRDP.sendCursorEvent(instance, p.x, p.y, Mouse.getMoveEvent());

		if (ApplicationSettingsActivity.getAutoScrollTouchPointer(context) &&
		    !handler.hasMessages(MSG_SCROLLING_REQUESTED))
		{
			handler.sendEmptyMessageDelayed(MSG_SCROLLING_REQUESTED, SCROLLING_TIMEOUT);
		}
	}

	@Override public void onTouchPointerMoveEnd()
	{
		handler.removeMessages(MSG_SCROLLING_REQUESTED);
		handler.removeCallbacks(edgePanX);
		handler.removeCallbacks(edgePanY);
		edgeLastOverX = 0;
		edgeLastOverY = 0;
		edgeAnchorX = Float.NaN;
		edgeAnchorY = Float.NaN;
	}

	@Override public void onTouchPointerScroll(int amount)
	{
		if (instance == 0)
			return;
		wheelToast(amount < 0 ? "圆盘滚轮发送 向下" : "圆盘滚轮发送 向上");
		LibFreeRDP.sendCursorEvent(instance, lastPointerX, lastPointerY,
		                           Mouse.getScrollEvent(context, amount));
	}

	@Override public void onTouchPointerHScroll(int amount)
	{
		if (instance == 0)
			return;
		wheelToast(amount < 0 ? "圆盘横向滚轮发送 向左" : "圆盘横向滚轮发送 向右");
		LibFreeRDP.sendCursorEvent(instance, lastPointerX, lastPointerY,
		                           Mouse.getHScrollEvent(context, amount));
	}

	@Override public void onTouchPointerToggleKeyboard()
	{
		toggleKeyboard();
	}

	@Override public void onTouchPointerResetScrollZoom()
	{
		edgePannedX = false;
		edgePannedY = false;
		sessionView.setZoom(1.0f);
		scrollView.scrollTo(0, 0);
	}

	private void runEdgePanX()
	{
		float density = context.getResources().getDisplayMetrics().density;
		if (!edgePannedX && edgeLastOverX > 28 * density)
		{
			edgePannedX = true;
			edgeBaseScrollX = scrollView.getScrollX();
			scrollView.smoothScrollTo(edgeBaseScrollX + touchPointerView.getPointerWidth(),
			                          scrollView.getScrollY());
		}
	}

	private void runEdgePanY()
	{
		float density = context.getResources().getDisplayMetrics().density;
		if (!edgePannedY && edgeLastOverY > 28 * density)
		{
			edgePannedY = true;
			edgeBaseScrollY = scrollView.getScrollY();
			scrollView.smoothScrollTo(scrollView.getScrollX(),
			                          edgeBaseScrollY + touchPointerView.getPointerHeight());
		}
	}

	@Override public void onTouchPointerEdgePush(float overX, float overY, float clusterX,
	                                             float clusterY)
	{
		float density = context.getResources().getDisplayMetrics().density;
		float push = 28 * density;
		int pw = touchPointerView.getPointerWidth();
		int ph = touchPointerView.getPointerHeight();
		int maxClusterX = touchPointerView.getWidth() - pw;
		int maxClusterY = touchPointerView.getHeight() - ph;
		// Pan only when the finger pushed a little past the edge and
		// then held still: moving further restarts the wait, pulling
		// back cancels it.
		if (!edgePannedX && overX > push)
		{
			if (Float.isNaN(edgeAnchorX) || Math.abs(overX - edgeAnchorX) > 8 * density)
			{
				edgeAnchorX = overX;
				handler.removeCallbacks(edgePanX);
				handler.postDelayed(edgePanX, 450);
			}
		}
		else
		{
			handler.removeCallbacks(edgePanX);
			edgeAnchorX = Float.NaN;
		}
		if (!edgePannedY && overY > push)
		{
			if (Float.isNaN(edgeAnchorY) || Math.abs(overY - edgeAnchorY) > 8 * density)
			{
				edgeAnchorY = overY;
				handler.removeCallbacks(edgePanY);
				handler.postDelayed(edgePanY, 450);
			}
		}
		else
		{
			handler.removeCallbacks(edgePanY);
			edgeAnchorY = Float.NaN;
		}
		edgeLastOverX = overX;
		edgeLastOverY = overY;
		boolean changed = false;
		int targetX = scrollView.getScrollX();
		int targetY = scrollView.getScrollY();
		if (edgePannedX && clusterX < maxClusterX - pw - 72 * density)
		{
			edgePannedX = false;
			targetX = edgeBaseScrollX;
			changed = true;
		}
		if (edgePannedY && clusterY < maxClusterY - ph - 72 * density)
		{
			edgePannedY = false;
			targetY = edgeBaseScrollY;
			changed = true;
		}
		if (changed)
			scrollView.smoothScrollTo(targetX, targetY);
	}

	// ****************************************************************************
	// KeyboardMapper.KeyProcessingListener

	@Override public void processVirtualKey(int virtualKeyCode, boolean down)
	{
		if (instance == 0)
			return;
		LibFreeRDP.sendKeyEvent(instance, virtualKeyCode, down);
	}

	@Override public void processUnicodeKey(int unicodeKey)
	{
		if (instance == 0)
			return;
		if (LibFreeRDP.isUnicodeInputSupported(instance))
		{
			LibFreeRDP.sendUnicodeKeyEvent(instance, unicodeKey, true);
			LibFreeRDP.sendUnicodeKeyEvent(instance, unicodeKey, false);
		}
		else
			keyboardMapper.processUnicodeFallback(unicodeKey);
	}

	@Override public boolean isUnicodeInputSupported()
	{
		return instance != 0 && LibFreeRDP.isUnicodeInputSupported(instance);
	}

	@Override public void processKeyAsUnicode(int virtualKeyCode, int unicodeKey, int modmask)
	{
		if (instance == 0)
			return;
		LibFreeRDP.sendKeyAsUnicodeEvent(instance, virtualKeyCode, unicodeKey, modmask, true);
		LibFreeRDP.sendKeyAsUnicodeEvent(instance, virtualKeyCode, unicodeKey, modmask, false);
	}

	@Override public void switchKeyboard(int keyboardType)
	{
		switch (keyboardType)
		{
			case KeyboardMapper.KEYBOARD_TYPE_FUNCTIONKEYS:
				keyboard.selectPage(ExtendedKeyboardView.PAGE_SPECIAL);
				break;

			case KeyboardMapper.KEYBOARD_TYPE_NUMPAD:
				keyboard.selectPage(ExtendedKeyboardView.PAGE_NUM);
				break;

			default:
				break;
		}
	}

	@Override public void modifiersChanged()
	{
		keyboard.refreshModifiers();
	}

	// ****************************************************************************
	// ExtendedKeyboardView.Listener

	@Override public void onKey(int keycode)
	{
		keyboardMapper.processCustomKeyEvent(keycode);
	}

	@Override public void onKeyLock(int keycode)
	{
		keyboardMapper.processCustomKeyLock(keycode);
	}

	@Override public int getModifierState(int keycode)
	{
		return keyboardMapper.getModifierState(keycode);
	}

	@Override public void onExpandedChanged(boolean expanded)
	{
		// the expanded panel replaces the system IME; collapsing brings it back
		setSoftInputState(!expanded);
	}

	// ****************************************************************************
	// Internal delayed-event handler

	private class InputHandler extends Handler
	{
		InputHandler()
		{
			super(Looper.getMainLooper());
		}

		@Override public void handleMessage(Message msg)
		{
			switch (msg.what)
			{
				case MSG_SEND_MOVE_EVENT:
					if (instance == 0)
						break;
					lastMoveSentTime = SystemClock.uptimeMillis();
					LibFreeRDP.sendCursorEvent(instance, msg.arg1, msg.arg2, Mouse.getMoveEvent());
					break;

				case MSG_SCROLLING_REQUESTED:
				{
					int scrollX = 0;
					int scrollY = 0;
					float[] pointerPos = touchPointerView.getPointerPosition();
					final int ow = touchPointerView.getWidth();
					final int oh = touchPointerView.getHeight();
					final int pw = touchPointerView.getPointerWidth();
					final int ph = touchPointerView.getPointerHeight();

					if (pointerPos[0] >= ow - pw - SCROLLING_EDGE_MARGIN)
						scrollX = SCROLLING_DISTANCE;
					else if (pointerPos[0] <= SCROLLING_EDGE_MARGIN)
						scrollX = -SCROLLING_DISTANCE;

					if (pointerPos[1] >= oh - ph - SCROLLING_EDGE_MARGIN)
						scrollY = SCROLLING_DISTANCE;
					else if (pointerPos[1] <= SCROLLING_EDGE_MARGIN)
						scrollY = -SCROLLING_DISTANCE;

					scrollView.scrollBy(scrollX, scrollY);

					final int maxX = sessionView.getWidth() - scrollView.getWidth();
					final int maxY = sessionView.getHeight() - scrollView.getHeight();
					if ((scrollX < 0 && scrollView.getScrollX() <= 0) ||
					    (scrollX > 0 && scrollView.getScrollX() >= maxX))
						scrollX = 0;
					if ((scrollY < 0 && scrollView.getScrollY() <= 0) ||
					    (scrollY > 0 && scrollView.getScrollY() >= maxY))
						scrollY = 0;

					if (scrollX != 0 || scrollY != 0)
						handler.sendEmptyMessageDelayed(MSG_SCROLLING_REQUESTED, SCROLLING_TIMEOUT);
					break;
				}
			}
		}
	}

	// ****************************************************************************
	// Pinch-to-zoom listener (wired into SessionView's ScaleGestureDetector)

	private class PinchZoomListener extends ScaleGestureDetector.SimpleOnScaleGestureListener
	{
		private float scaleFactor = 1.0f;

		@Override public boolean onScaleBegin(ScaleGestureDetector detector)
		{
			scrollView.setScrollEnabled(false);
			return true;
		}

		@Override public boolean onScale(ScaleGestureDetector detector)
		{
			// calc scale factor
			scaleFactor *= detector.getScaleFactor();
			scaleFactor = Math.max(SessionView.MIN_SCALE_FACTOR,
			                       Math.min(scaleFactor, SessionView.MAX_SCALE_FACTOR));
			sessionView.setZoom(scaleFactor);

			if (!sessionView.isAtMinZoom() && !sessionView.isAtMaxZoom())
			{
				// transform scroll origin to the new zoom space
				float transOriginX = scrollView.getScrollX() * detector.getScaleFactor();
				float transOriginY = scrollView.getScrollY() * detector.getScaleFactor();

				// transform center point to the zoomed space
				float transCenterX =
				    (scrollView.getScrollX() + detector.getFocusX()) * detector.getScaleFactor();
				float transCenterY =
				    (scrollView.getScrollY() + detector.getFocusY()) * detector.getScaleFactor();

				// scroll by the difference between the distance of the
				// transformed center/origin point and their old distance
				// (focusX/Y)
				scrollView.scrollBy((int)((transCenterX - transOriginX) - detector.getFocusX()),
				                    (int)((transCenterY - transOriginY) - detector.getFocusY()));
			}

			return true;
		}

		@Override public void onScaleEnd(ScaleGestureDetector de)
		{
			scrollView.setScrollEnabled(true);
		}
	}
}
