package com.flycast.emulator.emu;

import android.view.Surface;

import com.flycast.emulator.Emulator;
import com.flycast.emulator.periph.SipEmulator;

public final class JNIdc
{
	static { System.loadLibrary("flycast"); }

	public static native String initEnvironment(Emulator emulator, String filesDirectory, String homeDirectory, String locale);
	public static native void setExternalStorageDirectories(Object[] pathList);
	public static native void setGameUri(String fileName);
	public static native void pause();
	public static native void resume();
	public static native void stop();
	public static native void disableOmpAffinity();

	public static native void rendinitNative(Surface surface, int w, int h);

	public static native void setupMic(SipEmulator sip);

	public static native void screenCharacteristics(float screenDpi, float refreshRate);
	public static native void guiOpenSettings();
	// XD Stage 6: opens the Settings screen from any GUI state (the
	// bottom-screen Settings button; guiOpenSettings() is a no-op from
	// the games library).
	public static native void guiShowSettings();
	public static native boolean guiIsOpen();
	public static native boolean guiIsContentBrowser();
	// XD VMU-3 Fix 15: name of the game highlighted in the library
	// browser ("" when nothing has been highlighted yet); shown on
	// the bottom screen while browsing.
	public static native String guiHighlightedGameName();
	public static native void guiSetInsets(int left, int right, int top, int bottom);
	public static native void postRestore(String filesDir);

	// XD Stage 3: VMU LCD feed for the bottom-screen Presentation.
	// vmuId = bus_id * 2 + bus_port; player 1's primary VMU is 0.
	public static native long vmuGetLastChanged(int vmuId);
	public static native boolean vmuIsActive(int vmuId);
	public static native boolean vmuCopyPixels(int vmuId, int[] pixels);
	public static native boolean vmuOverlayEnabled();
	public static native void setVmuOverlayEnabled(boolean enabled);

	// XD VMU-3: Play VMU mode (vendored libevmu core, see vmu_emu_jni.cpp).
	// vmuEmuStart tries the candidate image paths in order, preferring one
	// that contains a GAME file; returns the chosen path or null (see
	// vmuEmuLastError). A session runs only while no DC game is loaded;
	// if a game is started anyway, the native side saves and releases
	// the image first (vmuEmuIsActive then reports false).
	public static native String vmuEmuStart(String[] candidatePaths);
	public static native void vmuEmuStop();
	public static native boolean vmuEmuIsActive();
	// XD VMU-3 Fix 3: stepping runs on a native session thread;
	// vmuEmuUpdate is a no-op kept for compatibility, vmuEmuFrameSeq
	// is the thread's published-frame heartbeat.
	public static native void vmuEmuUpdate();
	public static native boolean vmuEmuCopyPixels(int[] pixels);
	public static native long vmuEmuFrameSeq();
	// XD VMU-3 Fix 3: image chooser support — the image's GAME file
	// name ("" = valid, no game), or null when the image is unusable.
	public static native String vmuEmuInspectImage(String path);
	// Button mask: 1=Up 2=Down 4=Left 8=Right 16=A 32=B 64=Sleep.
	// (No Mode bit on purpose: Mode is the app-level Exit action.)
	public static native void vmuEmuSetButtons(int mask);
	public static native String vmuEmuLastError();
	public static native String vmuEmuGameName();

	// XD VMU-3 Fix 12: VMU-to-VMU link (Wi-Fi between two XD installs,
	// or two VMUs inside this one — see vmu_link.h). The link plugs
	// into the LIVE Play VMU session, so start Play VMU first. Start
	// calls return an error string ("" = started); progress and the
	// outcome flow through vmuLinkState/vmuLinkStatus.
	public static final int LINK_IDLE = 0;
	public static final int LINK_WAITING = 1;
	public static final int LINK_CONNECTING = 2;
	public static final int LINK_CONNECTED = 3;
	public static final int LINK_DOWN = 4;
	public static final int LINK_ERROR = 5;
	public static final int LINK_PORT = 52100;
	public static native String vmuLinkHostWifi();
	public static native String vmuLinkJoinWifi(String ip);
	public static native String vmuLinkLocal(String[] candidatePaths);
	public static native void vmuLinkStop();
	public static native int vmuLinkState();
	public static native String vmuLinkStatus();
	public static native String vmuLinkSecondPath();
	// Same-device link only: which VMU is on screen / on the pad.
	public static native void vmuLinkSetActive(int which);
	public static native int vmuLinkActive();
	// Resets the VMU program without unplugging (stuck-link escape).
	public static native void vmuLinkReset();
}
