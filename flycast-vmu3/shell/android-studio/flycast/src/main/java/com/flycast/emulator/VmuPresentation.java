package com.flycast.emulator;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.flycast.emulator.config.Config;
import com.flycast.emulator.emu.JNIdc;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * XD Stage 3: shows Player 1's VMU LCD on the secondary (bottom) display.
 *
 * The core already decodes the VMU LCD into a 48x32 ARGB framebuffer
 * (vmu_lcd_data[0], see core/rend/osd.cpp). This Presentation polls the
 * framebuffer's change timestamp through JNI and redraws only when it
 * changes, upscaling with integer nearest-neighbor scaling for the chunky
 * LCD look and recoloring to the classic VMU greenish LCD palette (the
 * core's pixels are binary on/off, so recoloring is lossless).
 *
 * A Settings button at the bottom opens Flycast's (native) settings UI on
 * the main display. XD Stage 6: it calls JNIdc.guiShowSettings() — the
 * old guiOpenSettings() call was a no-op from the games library (native
 * gui_open_settings() has no transition out of GuiState::Main), which is
 * why the button appeared dead on device. The stock UI itself is not
 * restyled.
 *
 * XD Stage 6 also: the Settings and VMU Screen buttons are the same
 * size, and all bottom-screen buttons are themed after the original
 * Dreamcast controller — light-gray body with the controller's colored
 * button accents (blue / green / red / yellow).
 *
 * XD VMU-3 additions:
 * - A "Play VMU" mode: the vendored libevmu core (see vmu_emu_jni.cpp)
 *   actually EMULATES the VMU and runs the GAME file stored in a VMU
 *   flash image (Chao Adventure), instead of only displaying the LCD
 *   framebuffer Flycast decodes while a Dreamcast game runs. The mode
 *   is modal: it can only be entered while no DC game is loaded (the
 *   native side enforces this and force-saves/releases the image if a
 *   game is started anyway). While active, the pixel source switches
 *   to the emulated VMU's LCD, rendered through the same Stage 5
 *   effects pipeline. Controls: the Thor's controller (forwarded by
 *   NativeGLActivity while the mode is active) and an on-screen touch
 *   pad. The VMU Mode button is intentionally NOT a gamepad input:
 *   exiting Play VMU (Exit button, or Start on the controller) is the
 *   Mode action, handled at the app layer — the emulated BIOS leaves
 *   EXIT_EX unimplemented and a real Mode press would blank the
 *   session (VMU-3 Milestone 2 finding).
 *
 * XD VMU-3 Fix 3 (device test of vc17 found three faults):
 * - Orientation: the play-mode LCD rendered rotated 180 degrees. The
 *   emulated source (libevmu EvmuLcd_pixel(x, y), true raster order)
 *   and Flycast's passive framebuffer differ by 180 degrees, so the
 *   Stage 5 Y-flip that is correct for the passive feed is wrong for
 *   the emulated one; play mode now maps X-flip only (see the
 *   renderFrame doc). The passive path is untouched.
 * - Speed and input latency: stepping no longer happens in this
 *   class's 100 ms poll. A native session thread steps the emulator
 *   at full speed on a ~60 Hz cadence and consumes the button mask
 *   (a lock-free atomic on the native side) right before stepping;
 *   this poll only renders the latest published LCD snapshot, at
 *   ~30 Hz while playing. See vmu_emu_jni.cpp.
 * - Freeze: the poll watches the native thread's frame heartbeat; if
 *   it stops advancing for 3 s the mode is ended gracefully (the
 *   native stop detaches a wedged thread instead of hanging this UI
 *   thread) instead of leaving a frozen screen.
 * - Physical controls: the gamepad's key/motion events are delivered
 *   to this Presentation's window once it has focus (which entering
 *   Play VMU guarantees), not to NativeGLActivity — the vc15
 *   activity-side forwarding never saw them. This class now forwards
 *   at its own dispatch level too; see dispatchKeyEvent below.
 * - VMU image chooser + import (Xue: "implement that UI into the
 *   settings so we don't have to go through all that"): a "VMU Image"
 *   panel in this Presentation — the codebase's Android-side settings
 *   panel pattern (the ImGui Settings UI has no file-picker or
 *   per-image list pattern) — lists every image the Fix 1 scan finds
 *   (plus any other 128 KB .bin, so imported files with any name
 *   appear), with filename, parsed product/slot info, and GAME-file
 *   presence/name from the native inspector. A tap chooses the image
 *   Play VMU boots (persisted; "Automatic" restores the priority
 *   pick; a deleted choice falls back to Automatic). Import goes
 *   through the system document picker (ACTION_OPEN_DOCUMENT via
 *   NativeGLActivity — ZArchiver or any file manager, no in-app
 *   browser), validates with the native pre-validation, and copies
 *   into home/data/ under the original name.
 *
 * XD Stage 5 additions:
 * - Orientation: the destination row is flipped (Y only). The original
 *   defect was a pure vertical flip; Stage 4's 180-degree rotation
 *   overcorrected it into a horizontal mirror (device-tested 2026-12-24).
 * - A "VMU Screen" panel with the screen-effect settings Xue asked for,
 *   ported from GBA DS (https://github.com/kyannon/gba-ds, GPL-3.0,
 *   (c) kyannon and contributors): its Display settings "Shader"
 *   (pattern), "Pattern strength" (lcd_strength), "Color correction"
 *   and "LCD ghosting", plus its "Scaling filter" (Sharp / Smooth).
 *   The algorithms below follow the GBA DS sources (src/ui.c, src/game.c,
 *   src/config.h) as closely as this CPU bitmap pipeline allows; the
 *   stage 5 log lists what is ported directly and what is adapted.
 *   GBA DS's color correction is itself mGBA's GBA Color shader
 *   (by Pokefan531 and hunterk).
 *
 * XD VMU-3 Fix 7 additions:
 * - Xue's verdict on the Stage 5 CPU re-implementation: the effects
 *   "are not as perfect as I want... not the same as the GBA DS",
 *   because GBA DS does them with actual shaders, and the VMU
 *   picture itself was too small with oversized blocky pixels. The
 *   CPU upscale/pattern pipeline is therefore REPLACED by a real
 *   OpenGL ES pipeline (VmuGlRenderer): GBA DS's own shader-based
 *   Scaling filters (Sharp, Smooth, Scale2x, Scale4x, hq2x, MMPX,
 *   xBR-lv2, xBR-lv3, OmniScale — the pack GLSL copied byte for byte
 *   into assets/vmu_shaders/), its pattern shaders evaluated on the
 *   GPU at the destination's resolution, and its second-screen scale
 *   modes (Pixel Perfect, Full Width — the new default, so the
 *   picture fills the bottom screen's width — Zoom, Stretch, Edge
 *   Stretch). The VMU image area now fills all the space above the
 *   button row instead of an integer-scaled bitmap. Ghosting and
 *   color correction stay on the CPU: upstream runs those at the
 *   source's resolution too (ghost_frame on the framebuffer, the
 *   cc LUT as the texture is uploaded), and the Stage 5 ports of
 *   their math were verified against the sources. LCD ghosting is
 *   now the On/Off toggle GBA DS's own setting is (On = its Light
 *   blend). See logs/vmu3-fix7.log for the per-effect audit.
 *
 * XD VMU-3 Fix 8 additions:
 * - Xue's vc22 device test: the VMU Screen settings panel opened
 *   crammed into THIS (bottom) screen, on top of the VMU strip —
 *   tiny, cramped, stretched-looking — and while it was open the GL
 *   area shrank to a short wide strip, which also made some scale
 *   modes indistinguishable (Zoom and Full Width produce the same
 *   rect in a height-limited area; see logs/vmu3-fix8.log). His fix:
 *   the settings move to the TOP display (as built in Fix 8; the
 *   hosting mechanism was corrected in Fix 9, see below), where
 *   they get room — bigger rows and a
 *   real slider for pattern strength — while the bottom screen
 *   keeps showing the VMU at its regular size; every change still
 *   applies live (onFxChanged), so he can watch the VMU below while
 *   tweaking above. The bottom panel built by buildFxPanel() remains
 *   only as a fallback if the top-display route is unavailable.
 * - LCD ghosting gains a strength setting (0-95%, step 5; 50 = the
 *   GH_LIGHT half-and-half blend Fix 7 shipped): the finer
 *   per-effect parameter other LCD-effect apps expose (e.g.
 *   arqGBA's ghosting percentage), modeled — no code taken.
 *   The VMU Image chooser stays on this screen: it works here
 *   (Fix 6), and moving it would risk the proven import/round-trip
 *   code paths for no reported problem.
 *
 * XD VMU-3 Fix 9 correction:
 * - Xue's vc23 device test: the settings STILL opened in this
 *   bottom screen, identical to vc22 — the top-display route never
 *   appeared. Root cause: it could never have appeared. Fix 8 aimed
 *   a Presentation at the DEFAULT display, and Android forbids
 *   exactly that — the Presentation class doc states that creating
 *   a presentation on the main display makes show() throw
 *   WindowManager.InvalidDisplayException. On the Thor the top
 *   screen IS the main display (display 0; the VMU's bottom screen
 *   is display 4), so every "VMU Screen" press constructed fine,
 *   threw at show(), and the catch silently fell back to the
 *   bottom panel. Fix 9 hosts the panel in a plain Dialog on
 *   NativeGLActivity instead (VmuFxDialog): the activity's window
 *   is on the top display, so the panel is on the top screen by
 *   construction — the same route the stock Settings UI takes.
 *   The fallback remains, but every step of the route now logs
 *   under XD-VMU3, so a fallback can never be silent again.
 *
 * XD VMU-3 Fix 15 (vc30) additions:
 * - The VMU Link panel moves to the top screen too (VmuLinkDialog,
 *   same Dialog-on-activity mechanism as the VMU Screen settings):
 *   Xue's vc28 test had it overflowing this short bottom screen —
 *   Host and the lower buttons unreachable — and the manual-IP
 *   field never raised the on-screen keyboard here, because an IME
 *   does not target a secondary-display Presentation window. In
 *   the dialog the IP field is an ordinary focusable EditText and
 *   the keyboard raises on tap. The bottom panel remains only as
 *   the (loudly logged) fallback; the bottom "VMU Link" button
 *   keeps the Fix 13 toggle behavior for whichever route is open.
 *   All link actions now live in shared onLink* callbacks, so the
 *   dialog and the fallback panel can never disagree.
 * - Parked vc28 item verified and fixed: the VMU Screen toggle
 *   could desync — the VMU Image / VMU Link open handlers hid the
 *   bottom fx panel with a bare setVisibility(GONE), leaving
 *   fxSettingsOpen set and the "VMU Screen" button reading "Back"
 *   with nothing open; the next tap then opened instead of
 *   closing. Those hides now go through hideFxPanel(), which
 *   resets the toggle state with the visibility, and
 *   toggleFxSettings closes the fallback panel directly when it
 *   is the route that's open.
 * - Menu mode (Xue's ask, same day): while the game library is
 *   being browsed on the top screen, the highlighted game's name
 *   shows on THIS screen in large text (menuGameLabel, driven by
 *   updateMenuGameLabel). The name is recorded natively where
 *   the browser draws its items (gui.cpp: the item that is
 *   nav-focused or hovered) and read via
 *   JNIdc.guiHighlightedGameName while guiIsContentBrowser()
 *   holds; starting a game hands the screen back to the VMU,
 *   returning to the library restores the name.
 *
 * XD vc31 (public 1.3): the Fix 15 menu-mode game-name display is
 * REMOVED at Xue's direction (his vc30 test: "that just shows the
 * name. I don't want the name. I thought you were going to display
 * the regular image from the VMU."). The label, its poll, the JNI
 * getter and the native highlight recording in gui.cpp are all
 * gone; this screen shows the regular VMU image in the library
 * again, exactly as it did before Fix 15.
 */
public final class VmuPresentation extends Presentation {

    private static final int VMU_WIDTH = 48;
    private static final int VMU_HEIGHT = 32;
    // Player 1, port A, slot 1: vmu_id = bus_id * 2 + bus_port = 0
    private static final int VMU_ID = 0;
    private static final long POLL_MS = 100;
    // XD VMU-3 Fix 3: while playing, re-render at ~30 Hz so the LCD the
    // native session thread publishes reaches the screen promptly.
    private static final long PLAY_POLL_MS = 16;

    // Classic VMU LCD palette (approximate): dark green-grey pixels on a
    // pale green-grey background.
    private static final int LCD_ON = Color.rgb(0x2b, 0x33, 0x26);
    private static final int LCD_OFF = Color.rgb(0x9e, 0xaa, 0x87);
    private static final int LCD_ABSENT = Color.rgb(0x3a, 0x40, 0x36);

    // ---- XD Stage 6: original Dreamcast controller button theme ----
    // Light-gray controller body with the original controller's colored
    // button accents (X blue, A green, B red, Y yellow). Xue asked for
    // the controller's colors, not Flycast blue and not stock Android
    // gray.
    private static final int DC_BODY_TOP = Color.rgb(0xF2, 0xF2, 0xF2);
    private static final int DC_BODY_BOTTOM = Color.rgb(0xC6, 0xC6, 0xC6);
    private static final int DC_BODY_PRESSED_TOP = Color.rgb(0xD9, 0xD9, 0xD9);
    private static final int DC_BODY_PRESSED_BOTTOM = Color.rgb(0xAC, 0xAC, 0xAC);
    private static final int DC_TEXT = Color.rgb(0x22, 0x22, 0x22);
    private static final int DC_BLUE = Color.rgb(0x00, 0x57, 0xA8);
    private static final int DC_GREEN = Color.rgb(0x00, 0xA6, 0x51);
    private static final int DC_RED = Color.rgb(0xED, 0x1C, 0x24);
    private static final int DC_YELLOW = Color.rgb(0xFF, 0xC9, 0x0E);
    private static final int DC_GRAY_ACCENT = Color.rgb(0x55, 0x55, 0x55);
    // Fix 12: the VMU Link button's solid color — the four vc21 colors
    // (blue/green/yellow/red) were taken; purple is the fifth.
    private static final int DC_PURPLE = Color.rgb(0x7D, 0x3C, 0x98);

    private int dp(float v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    private GradientDrawable dcBody(int top, int bottom, int accent) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[] { top, bottom });
        d.setCornerRadius(dp(10));
        d.setStroke(dp(3), accent);
        return d;
    }

    /** Dreamcast-controller styling (body + one colored accent) for a button. */
    private void styleDcButton(Button b, int accent) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed },
                dcBody(DC_BODY_PRESSED_TOP, DC_BODY_PRESSED_BOTTOM, accent));
        bg.addState(new int[0], dcBody(DC_BODY_TOP, DC_BODY_BOTTOM, accent));
        b.setBackground(bg);
        b.setTextColor(DC_TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private GradientDrawable dcSolid(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(10));
        d.setStroke(dp(2), Color.argb(0x66, 0, 0, 0));
        return d;
    }

    private static int dcShade(int color, float factor) {
        return Color.rgb(
                Math.round(Color.red(color) * factor),
                Math.round(Color.green(color) * factor),
                Math.round(Color.blue(color) * factor));
    }

    /**
     * XD VMU-3 Fix 6: SOLID Dreamcast-controller color for the four
     * main bottom-panel buttons (Xue: "solid colors like the
     * controller"). Yellow gets dark text; the others get white.
     */
    private void styleDcButtonSolid(Button b, int color) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed }, dcSolid(dcShade(color, 0.75f)));
        bg.addState(new int[0], dcSolid(color));
        b.setBackground(bg);
        b.setTextColor(color == DC_YELLOW ? DC_TEXT : Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
    }

    // ---- XD vc31: XVMU theme colors for the five main buttons ----
    // Xue (2026-12-26): XD's bottom-screen buttons take the same
    // colors as the XVMU theme. These are the exact shell()
    // gradient triples (light, dark, edge) and on-body label colors
    // from XVMU's BodyColors — the five colors Xue added to the
    // original VMU lineup — one per button, keeping each button's
    // established color identity (Settings was blue, VMU Screen
    // green, Play VMU yellow, VMU Image red, VMU Link purple) but
    // rendered in the XVMU shell style instead of the flat
    // Dreamcast-controller solids above.
    private static final int VMU_BLUE_LIGHT = 0xff4f83cc;
    private static final int VMU_BLUE_DARK = 0xff2b4f9e;
    private static final int VMU_BLUE_EDGE = 0xff1c3f6e;
    private static final int VMU_GREEN_LIGHT = 0xff58b368;
    private static final int VMU_GREEN_DARK = 0xff2e7d46;
    private static final int VMU_GREEN_EDGE = 0xff1e5631;
    private static final int VMU_YELLOW_LIGHT = 0xffffe066;
    private static final int VMU_YELLOW_DARK = 0xfff2b705;
    private static final int VMU_YELLOW_EDGE = 0xffb8860b;
    private static final int VMU_YELLOW_TEXT = 0xff4a3800;
    private static final int VMU_RED_LIGHT = 0xffe05252;
    private static final int VMU_RED_DARK = 0xffb02a30;
    private static final int VMU_RED_EDGE = 0xff7c1d22;
    private static final int VMU_PURPLE_LIGHT = 0xff9b6dd6;
    private static final int VMU_PURPLE_DARK = 0xff5e35a8;
    private static final int VMU_PURPLE_EDGE = 0xff45267c;

    /** One XVMU shell gradient (TL_BR, 1dp edge stroke), as in XVMU's shell(). */
    private GradientDrawable vmuShell(int light, int dark, int edge) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[] { light, dark });
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), edge);
        return g;
    }

    /** XVMU theme styling for a main bottom button; pressed swaps the gradient. */
    private void styleVmuButton(Button b, int light, int dark, int edge, int text) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed },
                vmuShell(dark, light, edge));
        bg.addState(new int[0], vmuShell(light, dark, edge));
        b.setBackground(bg);
        b.setTextColor(text);
        b.setTypeface(Typeface.DEFAULT_BOLD);
    }

    // ---- XD Stage 5: VMU screen effects (GBA DS setting ids and labels) ----
    private static final String PREFS_NAME = "xd_vmu_screen";
    private static final String KEY_PATTERN = "pattern";
    private static final String KEY_STRENGTH = "pattern_strength";
    private static final String KEY_COLOR_CORRECTION = "color_correction";
    private static final String KEY_GHOSTING = "ghosting";
    private static final String KEY_GHOST_STRENGTH = "ghost_strength";
    private static final String KEY_FILTER = "scaling_filter";
    private static final String KEY_SCALE_MODE = "scale_mode";

    // GBA DS src/config.h: enum { SH_OFF, SH_GRID, SH_SCANLINES, SH_SOFT,
    // SH_SUB_LIGHT, SH_SUB, SH_SUB_STRONG }
    static final int SH_OFF = 0;
    static final int SH_GRID = 1;
    static final int SH_SCANLINES = 2;
    static final int SH_SOFT = 3;
    static final int SH_SUB_LIGHT = 4;
    static final int SH_SUB = 5;
    static final int SH_SUB_STRONG = 6;
    static final String[] SHADER_LABELS = {
            "Off", "LCD Grid", "Scanlines", "Soft Cells",
            "Subpixels (Light)", "Subpixels", "Subpixels (Strong)" };

    // GBA DS src/game.c ghost modes: enum { GH_OFF, GH_LIGHT, GH_SMART,
    // GH_STRONG }. GBA DS's own LCD ghosting setting is a bool that
    // maps to GH_LIGHT (the levels are its per-Game-Boy choices);
    // Fix 7 follows the setting Xue read: an On/Off toggle, On =
    // GH_LIGHT. The Smart/Strong blends stay in ghostStep (unused by
    // the toggle) as upstream's GB choices.
    static final int GH_OFF = 0;
    static final int GH_LIGHT = 1;
    static final int GH_SMART = 2;
    static final int GH_STRONG = 3;

    // GBA DS src/config.h scaling filters, in its order: FILTER_SHARP,
    // FILTER_SMOOTH, then the GPU upscaler shaders (Scale2x/4x, hq2x,
    // MMPX, xBR-lv2/lv3, OmniScale). Stage 5 shipped Sharp/Smooth
    // only; Fix 7 ports the upscalers as real shaders
    // (VmuGlRenderer). Labels are GBA DS's chFilter labels — its
    // "Sharp" is the one Xue read as "Sharpen".
    static final int FILTER_SHARP = 0;
    static final int FILTER_SMOOTH = 1;
    static final int FILTER_SCALE2X = 2;
    static final int FILTER_SCALE4X = 3;
    static final int FILTER_HQ2X = 4;
    static final int FILTER_MMPX = 5;
    static final int FILTER_XBR_LV2 = 6;
    static final int FILTER_XBR_LV3 = 7;
    static final int FILTER_OMNISCALE = 8;
    static final String[] FILTER_LABELS = {
            "Sharp", "Smooth", "Scale2x", "Scale4x", "hq2x", "MMPX",
            "xBR-lv2", "xBR-lv3", "OmniScale" };

    // GBA DS's scale modes for a picture (src/config.c chScale, the
    // fit_rect_at() modes): integer = Pixel Perfect, fit = Full
    // Width, zoom, stretch, edges = Edge Stretch. Fix 7 adds them to
    // the VMU Screen panel; Full Width is the default (Xue: "make it
    // wider").
    static final int SCALE_INTEGER = 0;
    static final int SCALE_FIT = 1;
    static final int SCALE_ZOOM = 2;
    static final int SCALE_STRETCH = 3;
    static final int SCALE_EDGES = 4;
    static final String[] SCALE_LABELS = {
            "Pixel Perfect", "Full Width", "Zoom", "Stretch", "Edge Stretch" };

    // GBA DS src/ui.c subpixel presets: { other, gap, row, gain } for
    // Subpixels (Light), Subpixels, Subpixels (Strong).
    private static final float[][] SUB_PRESETS = {
            { 0.80f, 0.80f, 0.92f },
            { 0.62f, 0.65f, 0.85f },
            { 0.45f, 0.50f, 0.75f } };
    private static final int[] SUB_GAINS = { 112, 125, 140 };

    // Effect settings. Defaults follow GBA DS (pattern strength 35, color
    // correction off, ghosting off, Sharp) except the pattern itself,
    // which defaults to LCD Grid so the retro LCD look Xue asked for is
    // on out of the box; it can be turned Off in the panel.
    // Fix 8/9: package-private — VmuFxDialog (the top-screen
    // settings panel) reads/writes these and calls onFxChanged().
    int fxPattern = SH_GRID;
    int fxStrength = 35; // GBA DS lcd_strength default, 0..100 step 5
    boolean fxColorCorrection = false;
    int fxGhosting = GH_OFF;
    // Fix 8: how much of the previous frame the GH_LIGHT blend keeps,
    // 0..95 step 5; 50 is exactly the blend Fix 7 shipped.
    int fxGhostStrength = 50;
    int fxFilter = FILTER_SHARP;
    int fxScaleMode = SCALE_FIT; // Fix 7: Full Width by default

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int[] srcPixels = new int[VMU_WIDTH * VMU_HEIGHT];
    private final int[] srcColor = new int[VMU_WIDTH * VMU_HEIGHT];
    // Fix 7: the picture is drawn by VmuGlRenderer on a GLSurfaceView
    // that fills the space above the button row (the Stage 5 integer-
    // scaled CPU bitmap is gone).
    private GLSurfaceView glView;
    private VmuGlRenderer glRenderer;
    private final int[] glUpload = new int[VMU_WIDTH * VMU_HEIGHT];
    private TextView noVmuLabel;
    private long lastChanged = -1;
    private boolean lastActive = true;

    // Ghosting state (GBA DS ghost_frame, src/game.c)
    private final int[] ghostPrev = new int[VMU_WIDTH * VMU_HEIGHT];
    private final int[] ghostPrev2 = new int[VMU_WIDTH * VMU_HEIGHT];
    private final int[] ghostOut = new int[VMU_WIDTH * VMU_HEIGHT];
    private boolean ghostHave;
    private boolean ghostSettling;

    // Color correction LUT (GBA DS cc_build / cc_key, src/ui.c)
    private int[] ccLut;
    private int ccLutMode = -1;
    private int ccLutGain = -1;
    private boolean ccActive;
    private final int[] ccFrame = new int[VMU_WIDTH * VMU_HEIGHT];

    // VMU Screen settings panel widgets (the legacy bottom panel,
    // kept as the Fix 8 fallback — see toggleFxSettings)
    private LinearLayout fxPanel;
    // Fix 8: the settings panel's primary home — on the TOP screen.
    // Fix 9: a Dialog hosted by the activity (VmuFxDialog), not a
    // Presentation — a Presentation cannot be shown on the main
    // display at all (see the class doc). Null while it is closed.
    private VmuFxDialog fxTopPanel;
    // Fix 11: the "VMU Screen" button is a field now — it doubles
    // as the settings panel's close control (Xue: "Remove that
    // back button and add it to the VM screen"). While the
    // settings are open its label reads "Back"; fxSettingsOpen
    // is the single source of truth for that label, kept in sync
    // by setFxSettingsOpen on every open/close path.
    private Button fxButton;
    private boolean fxSettingsOpen;
    private Button fxScaleButton;
    private Button fxPatternButton;
    private TextView fxStrengthValue;
    private Button fxColorCorrectionButton;
    private Button fxGhostingButton;
    private Button fxFilterButton;

    // ---- XD VMU-3: Play VMU mode (libevmu session state) ----
    // Button mask bits, mirroring vmu_emu_jni.cpp / JNIdc.
    private static final int BTN_UP = 1;
    private static final int BTN_DOWN = 2;
    private static final int BTN_LEFT = 4;
    private static final int BTN_RIGHT = 8;
    private static final int BTN_A = 16;
    private static final int BTN_B = 32;
    private static final int BTN_SLEEP = 64;

    private boolean playMode;
    private int playButtons; // currently held mask (controller paths)
    private Button playButton;
    private TextView playStatus;
    // Fix 6: the on-screen touch pad row is gone — Play VMU is driven
    // by the physical pad (D-pad + A/B via the Java dispatch forward
    // and the native input-layer hook).
    // XD VMU-3 Fix 3: native session-thread heartbeat watchdog state.
    private long lastPlaySeq = -1;
    private long lastPlaySeqAt;
    // XD VMU-3 Fix 4: content of the last frame actually rendered in
    // play mode. pollPlayVmu skips the render when the published
    // snapshot is identical (see there). ghostSettleRenders counts
    // extra renders granted after a change so ghosting can converge.
    private final int[] lastRenderedPixels = new int[VMU_WIDTH * VMU_HEIGHT];
    private boolean haveRenderedFrame;
    private int ghostSettleRenders;
    // XD VMU-3 Fix 4: content root, for play-mode focus control.
    private LinearLayout rootLayout;
    // XD VMU-3 Fix 4: direct host for the import picker (the vc18
    // context-unwrap route was state-dependent; see the Import button).
    private NativeGLActivity hostActivity;

    // ---- XD VMU-3 Fix 3: VMU image chooser + import ----
    // Xue asked for a UI for this ("implement that UI into the
    // settings so we don't have to go through all that" — the folder
    // digging to swap VMU images). Route used: an Android settings
    // panel in this Presentation, the codebase's existing Android-side
    // settings pattern (same as the VMU Screen panel above) — the
    // ImGui Settings UI has no Android file-picker or per-image list
    // pattern, while this panel already owns the Fix 1 scan. The
    // import uses the standard system document picker
    // (ACTION_OPEN_DOCUMENT via NativeGLActivity, the AndroidStorage
    // pattern), so Xue picks the file with ZArchiver or any file
    // manager — no in-app browser.
    static final int VMU_IMPORT_REQUEST = 15012013; // AndroidStorage uses ...010/011/012
    private static final String VMU_PREFS_NAME = "xd_vmu_image";
    private static final String KEY_CHOSEN_IMAGE = "chosen_image";
    private static final long VMU_IMAGE_SIZE = 131072;

    private LinearLayout imagePanel;
    private LinearLayout imageList;
    private TextView imagePanelStatus;
    // Fix 13 (vc28): the "VMU Image" button is a field now — like
    // the "VMU Screen" button (Fix 11) it doubles as its panel's
    // close control. Xue asked for every in-panel Back button to
    // be removed ("they're taking up too much space"), so going
    // back is done ONLY by the bottom button flipping to "Back"
    // while its panel is open. imagePanelOpen is the single
    // source of truth for that label, kept in sync by
    // setImagePanelOpen on every open/close path.
    private Button imageButton;
    private boolean imagePanelOpen;
    private String linkLocalMessage; // Fix 12: transient panel message (action errors)
    private String chosenImagePath; // null = Automatic
    private String playImagePath;   // image the live session booted
    private int imageScanGen;       // invalidates stale async scans

    // ---- XD VMU-3 Fix 12: VMU link panel + NSD pairing ----
    // The link itself (engine, transport, pairing state machine) is
    // native (vmu_link.cpp); this panel is its control surface:
    // Host / Join (NSD discovery or typed IP) / link-on-this-device,
    // the VMU 1 <-> VMU 2 view switch for the local mode, Unplug,
    // and Reset VMU for a game stuck on a dead link. NSD service:
    // type _xdvmulink._tcp, name "XD VMU Link", port JNIdc.LINK_PORT.
    private static final String NSD_SERVICE_TYPE = "_xdvmulink._tcp";
    private static final String NSD_SERVICE_NAME = "XD VMU Link";
    private LinearLayout linkPanel;
    // Fix 15: the link menu's primary home is now a Dialog on the
    // activity (VmuLinkDialog, top screen — the Fix 9 mechanism);
    // linkPanel is only the fallback. linkTopPanel is non-null
    // exactly while the dialog route is the open one.
    private VmuLinkDialog linkTopPanel;
    // Fix 13 (vc28): same toggle treatment as the image panel —
    // the "VMU Link" button flips to "Back" while the link menu
    // is open (no in-panel Back button anywhere), and
    // linkPanelOpen / setLinkPanelOpen keep the label in sync on
    // every open/close path.
    private Button linkButton;
    private boolean linkPanelOpen;
    private TextView linkStatus;
    private LinearLayout linkHostsList;
    private EditText linkIpField;
    private Button linkViewButton;
    private String linkShownText;   // last status text rendered (churn guard)
    private boolean weHost;         // this XD is the Wi-Fi host
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener nsdDiscovery;
    private NsdManager.RegistrationListener nsdRegistration;
    private String nsdRegisteredName;
    private WifiManager.MulticastLock multicastLock;
    private final Map<String, String> nsdHosts = new HashMap<>(); // service name -> ip
    private final List<NsdServiceInfo> nsdResolveQueue = new ArrayList<>();
    private boolean nsdResolving;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            pollVmu();
            handler.postDelayed(this, playMode ? PLAY_POLL_MS : POLL_MS);
        }
    };

    public VmuPresentation(Context outerContext, Display display) {
        super(outerContext, display);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        loadFxSettings();
        loadChosenImage();

        // Fix 7: the VMU picture is drawn by an OpenGL ES pipeline
        // (VmuGlRenderer, GBA DS's shader-based scaling filters,
        // patterns and scale modes) on a surface that fills all the
        // space above the button row; the scale mode decides how the
        // picture fits that space (Full Width by default).
        glRenderer = new VmuGlRenderer(getContext());
        glRenderer.loadPackSources();
        glView = new GLSurfaceView(getContext());
        glView.setEGLContextClientVersion(3);
        glView.setRenderer(glRenderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        renderFrame(true);

        LinearLayout root = new LinearLayout(getContext());
        rootLayout = root; // Fix 4: play-mode focus control
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout glArea = new FrameLayout(getContext());
        glArea.addView(glView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(glArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        noVmuLabel = new TextView(getContext());
        noVmuLabel.setText("No VMU in controller 1");
        noVmuLabel.setTextColor(Color.rgb(0x77, 0x77, 0x77));
        noVmuLabel.setGravity(Gravity.CENTER);
        noVmuLabel.setVisibility(View.GONE);
        glArea.addView(noVmuLabel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // XD VMU-3: Play VMU status line (play mode only).
        playStatus = new TextView(getContext());
        playStatus.setTextColor(Color.rgb(0xcc, 0xcc, 0xcc));
        playStatus.setGravity(Gravity.CENTER);
        playStatus.setVisibility(View.GONE);
        root.addView(playStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        fxPanel = buildFxPanel();
        fxPanel.setVisibility(View.GONE);
        root.addView(fxPanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // XD VMU-3 Fix 3: the VMU image chooser/import panel.
        // Fix 6: height 0 + weight 1 — the panel gets only the space
        // the root has left, so its Import button can never be pushed
        // off the bottom of the short second screen.
        imagePanel = buildImagePanel();
        imagePanel.setVisibility(View.GONE);
        root.addView(imagePanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // XD VMU-3 Fix 12: the VMU link panel (same weighted slot
        // pattern as the image panel, so it always fits the screen).
        linkPanel = buildLinkPanel();
        linkPanel.setVisibility(View.GONE);
        root.addView(linkPanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout buttonRow = new LinearLayout(getContext());
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER);
        buttonRow.setPadding(dp(8), dp(4), dp(8), dp(4));

        // XD Stage 6: both buttons get identical layout params (same
        // width via equal weights, same fixed height) and the
        // Dreamcast-controller theme.
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                0, dp(56), 1f);
        buttonParams.setMargins(dp(6), 0, dp(6), 0);

        Button settingsButton = new Button(getContext());
        settingsButton.setText("Settings");
        styleVmuButton(settingsButton, VMU_BLUE_LIGHT, VMU_BLUE_DARK,
                VMU_BLUE_EDGE, Color.WHITE);
        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // Opens the stock Flycast settings UI on the main display.
                // XD Stage 6: guiShowSettings(), not guiOpenSettings() —
                // the latter is a no-op from the games library, which is
                // why this button did nothing on device.
                JNIdc.guiShowSettings();
            }
        });
        buttonRow.addView(settingsButton, buttonParams);

        // XD Stage 5: toggles the VMU Screen effects panel.
        // XD VMU-3 Fix 8/9: the panel now opens on the TOP screen
        // (toggleFxSettings); the bottom panel is only the fallback.
        fxButton = new Button(getContext());
        fxButton.setText("VMU Screen");
        styleVmuButton(fxButton, VMU_GREEN_LIGHT, VMU_GREEN_DARK,
                VMU_GREEN_EDGE, Color.WHITE);
        fxButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleFxSettings();
            }
        });
        buttonRow.addView(fxButton, new LinearLayout.LayoutParams(buttonParams));

        // XD VMU-3: enters/exits Play VMU mode (same size + theme as
        // the other two, per the Stage 6 equal-buttons rule).
        playButton = new Button(getContext());
        playButton.setText("Play VMU");
        styleVmuButton(playButton, VMU_YELLOW_LIGHT, VMU_YELLOW_DARK,
                VMU_YELLOW_EDGE, VMU_YELLOW_TEXT);
        playButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (playMode)
                    exitPlayVmu();
                else
                    enterPlayVmu();
            }
        });
        buttonRow.addView(playButton, new LinearLayout.LayoutParams(buttonParams));

        // XD VMU-3 Fix 3: opens the VMU image chooser/import panel
        // (same size + theme as the other three, per the Stage 6
        // equal-buttons rule).
        // Fix 13 (vc28): a true toggle like the VMU Screen button —
        // while the panel is open this button reads "Back" and
        // tapping it closes the panel (the panel no longer carries
        // its own Back button; see setImagePanelOpen).
        imageButton = new Button(getContext());
        imageButton.setText("VMU Image");
        styleVmuButton(imageButton, VMU_RED_LIGHT, VMU_RED_DARK,
                VMU_RED_EDGE, Color.WHITE);
        imageButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean show = !imagePanelOpen;
                setImagePanelOpen(show, "toggle button");
                if (show) {
                    // Fix 15: hideFxPanel, not a bare setVisibility —
                    // the bare hide left the VMU Screen toggle's
                    // state (and its "Back" label) stale.
                    hideFxPanel();
                    closeLinkUi("image panel opened");
                    stopLinkDiscovery();
                    dismissFxSettings(); // Fix 8: one panel at a time
                    refreshImageList();
                }
            }
        });
        buttonRow.addView(imageButton, new LinearLayout.LayoutParams(buttonParams));

        // XD VMU-3 Fix 12: opens the VMU link panel (fifth button,
        // same equal-weight slot as the other four).
        // Fix 13 (vc28): same toggle treatment — while the menu is
        // open this button reads "Back" and tapping it closes the
        // menu (see setLinkPanelOpen).
        // Fix 15: the menu itself now opens on the TOP screen
        // (toggleLinkPanel / VmuLinkDialog); this bottom panel is
        // only the fallback route.
        linkButton = new Button(getContext());
        linkButton.setText("VMU Link");
        styleVmuButton(linkButton, VMU_PURPLE_LIGHT, VMU_PURPLE_DARK,
                VMU_PURPLE_EDGE, Color.WHITE);
        linkButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleLinkPanel();
            }
        });
        buttonRow.addView(linkButton, new LinearLayout.LayoutParams(buttonParams));

        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.gravity = Gravity.CENTER;
        root.addView(buttonRow, rowParams);

        // Fix 7: when a panel opens or closes the GL area resizes;
        // with RENDERMODE_WHEN_DIRTY that alone draws nothing, so ask
        // for a frame on any root layout change.
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                if (glView != null)
                    glView.requestRender();
            }
        });

        setContentView(root);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (glView != null)
            glView.onResume();
        lastChanged = -1; // force a redraw
        ghostHave = false;
        handler.post(pollTask);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(pollTask);
        if (glView != null)
            glView.onPause();
        // XD VMU-3: never leave a Play VMU session unsaved behind a
        // dismissed Presentation (display removed, game started, ...).
        if (playMode)
            exitPlayVmu();
        // Fix 8: never leave the top-screen settings orphaned either.
        dismissFxSettings();
        // Fix 15: same for the top-screen link menu and its
        // fallback panel (the dismiss listener also resets the
        // toggle state; the explicit calls keep onStop correct
        // even if the dialog was already gone).
        dismissLinkUi();
        if (linkPanel != null)
            linkPanel.setVisibility(View.GONE);
        setLinkPanelOpen(false, "presentation stopped");
        // Fix 12: NSD discovery/registration belong to the visible
        // presentation (exitPlayVmu above already stopped the native
        // link with the session).
        stopLinkDiscovery();
        if (weHost) {
            weHost = false;
            unregisterLinkService();
        }
        super.onStop();
    }

    private void pollVmu() {
        // Fix 12: keep the link panel's status live while it is open;
        // either way, keep the NSD host advertisement reconciled with
        // the native link state (session exit kills the link).
        // Fix 15: "open" now means either the top-screen dialog or
        // the bottom fallback panel.
        if (linkUiOpen())
            refreshLinkPanel();
        else
            reconcileLinkNsd();
        if (playMode) {
            pollPlayVmu();
            return;
        }
        boolean active = JNIdc.vmuIsActive(VMU_ID);
        if (active != lastActive) {
            lastActive = active;
            if (noVmuLabel != null)
                noVmuLabel.setVisibility(active ? View.GONE : View.VISIBLE);
            ghostHave = false;
            lastChanged = -1; // force a redraw
        }
        long changed = JNIdc.vmuGetLastChanged(VMU_ID);
        boolean newFrame = false;
        if (changed != lastChanged && JNIdc.vmuCopyPixels(VMU_ID, srcPixels)) {
            lastChanged = changed;
            newFrame = true;
        }
        // Ghosting keeps evolving for a few polls after the source frame
        // stops changing, until the blended output settles on it.
        if (newFrame || ghostSettling)
            renderFrame(false);
    }

    // ------------------------------------------------------------------
    // XD VMU-3: Play VMU mode (libevmu session, modal)
    // ------------------------------------------------------------------

    /**
     * Candidate VMU images for Play VMU, best first. Location outranks
     * everything: images under home/data/ come first (per-game A1
     * newest first, then plain A1, then the rest), and only then the
     * same buckets from anywhere else under home.
     *
     * XD VMU-3 fix 1: Flycast core writes VMU images into the data
     * directory UNDER home (hostfs::getVmuPath() ->
     * get_writable_data_path() = user_data_dir + name), not home's top
     * level, so scanning only home found nothing on device ("No VMU
     * image found"). Scan home recursively to depth 2, which covers
     * home/ itself and home/data/. (A custom Dreamcast.VMUPath in
     * emu.cfg is native-only state the Java side cannot read; the
     * recursive scan under home covers the default layout.)
     *
     * XD VMU-3 fix 6 (round trip): ranking used to be mtime-only
     * across locations, so a stale TOP-LEVEL copy of the per-game A1
     * (e.g. left by a file-manager copy) with a newer mtime outranked
     * the live home/data/ image — Play VMU then ran on a file the
     * Dreamcast side never writes, so changes made in Play VMU never
     * appeared in the game and vice versa (vc20 device test). Maple's
     * writable root is always home/data/, so a copy anywhere else can
     * never be the game's image: location now outranks mtime. The
     * native side applies the same rule again in vmuEmuStart, so the
     * session and the game provably open the same file (both sides
     * log the absolute path under tag XD-VMU3).
     */
    private String[] vmuImageCandidates() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(getContext());
        String home = prefs.getString(Config.pref_home, "");
        List<File> dataPerGameA1 = new ArrayList<>();
        List<File> dataPlainA1 = new ArrayList<>();
        List<File> dataOthers = new ArrayList<>();
        List<File> otherPerGameA1 = new ArrayList<>();
        List<File> otherPlainA1 = new ArrayList<>();
        List<File> otherOthers = new ArrayList<>();
        if (home != null && !home.isEmpty()) {
            String dataPrefix;
            try {
                dataPrefix = new File(home, "data").getCanonicalPath() + File.separator;
            } catch (IOException e) {
                dataPrefix = null;
            }
            List<File> found = new ArrayList<>();
            collectVmuImages(new File(home), 0, found);
            Set<String> seen = new HashSet<>();
            for (File f : found) {
                // Dedupe by canonical path (the same image can be
                // reached through more than one route, e.g. a symlinked
                // directory) and keep the canonical File itself, so the
                // candidate list is identical regardless of scan order.
                File canonical;
                try {
                    canonical = f.getCanonicalFile();
                } catch (IOException e) {
                    canonical = f.getAbsoluteFile();
                }
                if (!seen.add(canonical.getPath()))
                    continue;
                f = canonical;
                boolean inData = dataPrefix != null && f.getPath().startsWith(dataPrefix);
                String name = f.getName();
                if (name.equals("vmu_save_A1.bin"))
                    (inData ? dataPlainA1 : otherPlainA1).add(f);
                else if (name.contains("vmu_save_A1"))
                    (inData ? dataPerGameA1 : otherPerGameA1).add(f);
                else
                    (inData ? dataOthers : otherOthers).add(f);
            }
        }
        Comparator<File> byNewest = new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        };
        Collections.sort(dataPerGameA1, byNewest);
        Collections.sort(dataPlainA1, byNewest);
        Collections.sort(dataOthers, byNewest);
        Collections.sort(otherPerGameA1, byNewest);
        Collections.sort(otherPlainA1, byNewest);
        Collections.sort(otherOthers, byNewest);
        List<String> out = new ArrayList<>();
        for (File f : dataPerGameA1)
            out.add(f.getAbsolutePath());
        for (File f : dataPlainA1)
            out.add(f.getAbsolutePath());
        for (File f : dataOthers)
            out.add(f.getAbsolutePath());
        for (File f : otherPerGameA1)
            out.add(f.getAbsolutePath());
        for (File f : otherPlainA1)
            out.add(f.getAbsolutePath());
        for (File f : otherOthers)
            out.add(f.getAbsolutePath());
        return out.toArray(new String[0]);
    }

    /**
     * Collects VMU image files (names ending in .bin and containing
     * "vmu_save_") starting at dir (depth 0), recursing into
     * subdirectories down to depth 2.
     */
    private void collectVmuImages(File dir, int depth, List<File> out) {
        File[] files = dir.listFiles();
        if (files == null)
            return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (depth < 2)
                    collectVmuImages(f, depth + 1, out);
            } else {
                String name = f.getName();
                if (name.endsWith(".bin") && name.contains("vmu_save_"))
                    out.add(f);
            }
        }
    }

    // ------------------------------------------------------------------
    // XD VMU-3 Fix 3: VMU image chooser + import (see the field comment)
    // ------------------------------------------------------------------

    private void loadChosenImage() {
        SharedPreferences prefs = getContext().getSharedPreferences(VMU_PREFS_NAME, Context.MODE_PRIVATE);
        String path = prefs.getString(KEY_CHOSEN_IMAGE, null);
        chosenImagePath = (path == null || path.isEmpty()) ? null : path;
    }

    private void saveChosenImage() {
        SharedPreferences prefs = getContext().getSharedPreferences(VMU_PREFS_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor e = prefs.edit();
        if (chosenImagePath == null)
            e.remove(KEY_CHOSEN_IMAGE);
        else
            e.putString(KEY_CHOSEN_IMAGE, chosenImagePath);
        e.apply();
    }

    /**
     * Images the chooser lists: the Fix 1 boot scan results (in their
     * priority order) plus any other 128 KB .bin under home — an
     * imported image can carry any filename, and it must still show
     * up here even though the boot scan's name filter skips it.
     */
    private List<File> vmuChooserImages() {
        List<File> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String path : vmuImageCandidates()) {
            File f = new File(path);
            try {
                if (seen.add(f.getCanonicalPath()))
                    out.add(f);
            } catch (IOException e) {
                if (seen.add(f.getAbsolutePath()))
                    out.add(f);
            }
        }
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(getContext());
        String home = prefs.getString(Config.pref_home, "");
        if (home != null && !home.isEmpty()) {
            List<File> extra = new ArrayList<>();
            collectBinImages(new File(home), 0, extra);
            Collections.sort(extra, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return Long.compare(b.lastModified(), a.lastModified());
                }
            });
            for (File f : extra) {
                try {
                    if (seen.add(f.getCanonicalPath()))
                        out.add(f);
                } catch (IOException e) {
                    if (seen.add(f.getAbsolutePath()))
                        out.add(f);
                }
            }
        }
        return out;
    }

    /** Any .bin of exactly VMU size under dir, recursing to depth 2. */
    private void collectBinImages(File dir, int depth, List<File> out) {
        File[] files = dir.listFiles();
        if (files == null)
            return;
        for (File f : files) {
            if (f.isDirectory()) {
                if (depth < 2)
                    collectBinImages(f, depth + 1, out);
            } else if (f.getName().toLowerCase().endsWith(".bin") && f.length() == VMU_IMAGE_SIZE) {
                out.add(f);
            }
        }
    }

    /**
     * "MK-51000_vmu_save_A1.bin" -> "MK-51000 · Slot A1";
     * "vmu_save_B2.bin" -> "Slot B2"; anything else -> null.
     */
    private static String describeFileName(String name) {
        String base = name.toLowerCase().endsWith(".bin")
                ? name.substring(0, name.length() - 4) : name;
        int idx = base.indexOf("vmu_save_");
        if (idx < 0)
            return null;
        String slot = base.substring(idx + "vmu_save_".length());
        int us = slot.indexOf('_');
        if (us >= 0)
            slot = slot.substring(0, us);
        if (slot.isEmpty())
            return null;
        String product = idx > 0 ? base.substring(0, idx).replaceAll("_+$", "") : "";
        return product.isEmpty() ? "Slot " + slot.toUpperCase()
                : product.toUpperCase() + " · Slot " + slot.toUpperCase();
    }

    private void setImagePanelStatus(String text) {
        if (imagePanelStatus != null)
            imagePanelStatus.setText(text);
    }

    /**
     * Fix 13 (vc28): Xue asked for every in-panel Back button to be
     * removed — "Remove all the back buttons in that menu, because
     * it's taking up too much space" — so the panels no longer
     * carry their own Back button (the old addPanelBack helper is
     * gone). Going back works exactly one way, the Fix 11 pattern:
     * while a panel is open, its bottom button reads "Back" and
     * tapping it closes the panel. These two helpers are the single
     * route for opening/closing the image and link panels (the
     * VMU Screen settings already have theirs, setFxSettingsOpen):
     * they always apply the panel's visibility AND the button's
     * label together, so no open/close path — the toggle button,
     * another panel opening, hardware Back — can leave a label
     * stale or a panel without a way out.
     */
    private void setImagePanelOpen(boolean open, String how) {
        boolean changed = imagePanelOpen != open;
        imagePanelOpen = open;
        if (imagePanel != null)
            imagePanel.setVisibility(open ? View.VISIBLE : View.GONE);
        if (imageButton != null)
            imageButton.setText(open ? "Back" : "VMU Image");
        if (changed)
            Log.i("XD-VMU3", "VMU Image toggle: panel "
                    + (open ? "OPEN" : "CLOSED") + " via " + how
                    + " — button now reads \"" + (open ? "Back" : "VMU Image") + "\"");
    }

    /**
     * Fix 15: setLinkPanelOpen now manages ONLY the toggle state
     * and the button label — exactly like setFxSettingsOpen —
     * because the link menu can live on either of two screens: the
     * top-screen dialog (primary) or the bottom fallback panel.
     * Visibility of each surface is managed by the route that owns
     * it (toggleLinkPanel, handlePanelBack, closeLinkUi). It is
     * idempotent: a path that repeats the current state changes
     * nothing and logs nothing.
     */
    private void setLinkPanelOpen(boolean open, String how) {
        if (linkPanelOpen == open)
            return;
        linkPanelOpen = open;
        if (linkButton != null)
            linkButton.setText(open ? "Back" : "VMU Link");
        Log.i("XD-VMU3", "VMU Link toggle: menu "
                + (open ? "OPEN" : "CLOSED") + " via " + how
                + " — button now reads \"" + (open ? "Back" : "VMU Link") + "\"");
    }

    /** True while the link menu is up on either screen. */
    private boolean linkUiOpen() {
        return linkTopPanel != null
                || (linkPanel != null && linkPanel.getVisibility() == View.VISIBLE);
    }

    /** Fix 15: close the top-screen link menu if it is open. */
    void dismissLinkUi() {
        if (linkTopPanel != null) {
            try {
                linkTopPanel.dismiss();
            } catch (Exception ignored) {
            }
            linkTopPanel = null;
        }
    }

    /** Closes the link menu on whichever screen it is on, and
     * resets the toggle — the single "another surface opened"
     * route, so no caller can leave a stale "Back" label behind. */
    private void closeLinkUi(String how) {
        dismissLinkUi();
        if (linkPanel != null)
            linkPanel.setVisibility(View.GONE);
        setLinkPanelOpen(false, how);
    }

    /**
     * Fix 15 (the parked vc28 item): hides the bottom VMU Screen
     * fallback panel AND resets its toggle state together. The
     * image/link open handlers used to hide the panel with a bare
     * setVisibility(GONE): fxSettingsOpen stayed set, the
     * "VMU Screen" button kept reading "Back" with nothing open,
     * and the next tap opened the panel instead of closing it.
     * (The dialog route never had this bug — its dismiss listener
     * resets the state; this helper gives the fallback route the
     * same guarantee.)
     */
    private void hideFxPanel() {
        if (fxPanel != null && fxPanel.getVisibility() == View.VISIBLE) {
            fxPanel.setVisibility(View.GONE);
            setFxSettingsOpen(false, "another panel opened");
        }
    }

    /**
     * XD VMU-3 Fix 15: open/close the VMU Link menu. Primary route:
     * VmuLinkDialog on the TOP screen (a Dialog hosted by the
     * activity — the Fix 9 mechanism), so the bottom screen keeps
     * showing the VMU at its normal size while the menu is up, and
     * the menu's IP field can raise the on-screen keyboard (an IME
     * never targets this Presentation's secondary-display window,
     * which is why typing an IP into the old bottom panel failed).
     * Fallback: the legacy bottom panel, used only if the
     * top-screen route is unavailable — and never silently: every
     * step of this route logs under XD-VMU3.
     *
     * The toggle contract is the Fix 11/13 one: opening sets the
     * bottom button's label to "Back" (via setLinkPanelOpen);
     * tapping it again closes the menu; a close inside the dialog
     * (controller B / Back) reaches the dismiss listener below,
     * which resets the same state — so the label cannot be left
     * stale by any route.
     */
    void toggleLinkPanel() {
        if (linkTopPanel != null) {
            // The button (reading "Back" by now) closes the menu
            // it opened. Null the field first so the state is
            // already consistent when the dismiss listener runs;
            // the listener re-asserts the same closed state.
            VmuLinkDialog dialog = linkTopPanel;
            linkTopPanel = null;
            dialog.dismiss();
            setLinkPanelOpen(false, "toggle button (Back)");
            stopLinkDiscovery();
            return;
        }
        if (linkPanel != null && linkPanel.getVisibility() == View.VISIBLE) {
            // The bottom fallback is the open route: the toggle
            // closes it directly.
            linkPanel.setVisibility(View.GONE);
            setLinkPanelOpen(false, "toggle button (Back)");
            stopLinkDiscovery();
            return;
        }
        if (hostActivity == null) {
            Log.w("XD-VMU3", "VMU Link: no host activity, using the bottom panel");
        } else {
            VmuLinkDialog dialog = hostActivity.createVmuLinkDialog(this);
            if (dialog == null) {
                Log.w("XD-VMU3", "VMU Link: top-screen dialog unavailable"
                        + " (creation failed, see above), using the bottom panel");
            } else {
                linkTopPanel = dialog;
                dialog.setOnDismissListener(d -> {
                    // Catch-all close path: controller B / Back
                    // inside the dialog, dismissLinkUi(), or any
                    // other dismissal lands here, so the toggle
                    // button's label always resets.
                    linkTopPanel = null;
                    setLinkPanelOpen(false, "link dialog dismissed");
                    stopLinkDiscovery();
                });
                try {
                    dialog.show();
                    Log.i("XD-VMU3", "VMU Link menu open on the top screen");
                    setLinkPanelOpen(true, "toggle button (VMU Link)");
                    setImagePanelOpen(false, "VMU Link menu opened");
                    hideFxPanel();
                    dismissFxSettings(); // one panel at a time
                    startLinkDiscovery();
                    rebuildLinkHosts();
                    linkShownText = null; // force the dialog's first refresh
                    refreshLinkPanel();
                    return;
                } catch (Exception e) {
                    Log.e("XD-VMU3", "top-screen VMU Link menu failed to show,"
                            + " using the bottom panel", e);
                    linkTopPanel = null;
                }
            }
        }
        linkPanel.setVisibility(View.VISIBLE);
        setImagePanelOpen(false, "VMU Link panel opened");
        hideFxPanel();
        dismissFxSettings(); // one panel at a time
        startLinkDiscovery();
        refreshLinkPanel();
        setLinkPanelOpen(true, "toggle button (bottom panel fallback)");
    }

    boolean handlePanelBack(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;
        // Fix 8/9: the top-screen settings close first. (When the
        // top-screen dialog itself has focus it handles Back/B in
        // its own dispatchKeyEvent; this covers the activity/bottom
        // windows.)
        if (fxTopPanel != null) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled())
                fxTopPanel.dismiss();
            return true;
        }
        // Fix 15: same for the top-screen link menu.
        if (linkTopPanel != null) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled())
                linkTopPanel.dismiss();
            return true;
        }
        View panel = imagePanel != null && imagePanel.getVisibility() == View.VISIBLE
                ? imagePanel : linkPanel != null && linkPanel.getVisibility() == View.VISIBLE
                ? linkPanel : fxPanel;
        if (panel == null || panel.getVisibility() != View.VISIBLE) return false;
        if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
            // Fix 13: route through the toggle helpers so the
            // bottom button's label resets on this close path too.
            if (panel == imagePanel)
                setImagePanelOpen(false, "hardware Back");
            else if (panel == linkPanel) {
                // Fix 15: setLinkPanelOpen no longer touches
                // visibility (the menu has two possible homes) —
                // hide the fallback panel explicitly here.
                linkPanel.setVisibility(View.GONE);
                setLinkPanelOpen(false, "hardware Back");
                stopLinkDiscovery();
            } else {
                panel.setVisibility(View.GONE);
                setFxSettingsOpen(false, "hardware Back");
            }
        }
        return true;
    }

    private LinearLayout buildImagePanel() {
        LinearLayout panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.rgb(0x18, 0x18, 0x18));
        // Fix 13 (vc28): no in-panel Back button — the bottom
        // "VMU Image" button flips to "Back" while this is open.
        panel.setPadding(dp(8), dp(6), dp(8), dp(6));

        imagePanelStatus = new TextView(getContext());
        imagePanelStatus.setTextColor(Color.rgb(0xcc, 0xcc, 0xcc));
        imagePanelStatus.setGravity(Gravity.CENTER);
        panel.addView(imagePanelStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        imageList = new LinearLayout(getContext());
        imageList.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(getContext());
        scroll.addView(imageList);
        // Fix 6: the list takes whatever height is left (weight 1)
        // instead of a fixed 300dp. The old fixed height made the
        // whole panel taller than the Thor's short bottom screen, so
        // the Import button below the list was pushed off the bottom
        // edge (vc20 device test). The panel itself is also weighted
        // in the root layout now, so status + list + Import always
        // fit on screen (the in-panel Back row is gone since Fix 13).
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        panel.addView(scroll, scrollParams);

        Button importButton = new Button(getContext());
        importButton.setText("Import VMU image (.bin)…");
        styleDcButton(importButton, DC_YELLOW);
        importButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // The system document picker (ZArchiver, Files, …),
                // launched by the activity — see NativeGLActivity.
                //
                // Fix 4: use the direct host reference the activity
                // hands us at creation (setHostActivity). vc18 instead
                // unwrapped this Presentation's context looking for the
                // activity, which is state-dependent: a Presentation's
                // context is a theme wrapper around a display/window
                // context, and whether walking its base chain reaches
                // the Activity depends on how the window context was
                // created (panel/activity re-creation changed it), so
                // Import intermittently reported "Import unavailable
                // here" in both idle and in-session states, then worked
                // again after other restarts. The unwrap remains only
                // as a fallback; if even that fails, the message names
                // the exact step to take.
                NativeGLActivity activity = hostActivity;
                if (activity == null) {
                    Context ctx = getContext();
                    while (ctx instanceof android.content.ContextWrapper
                            && !(ctx instanceof Activity))
                        ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
                    if (ctx instanceof NativeGLActivity)
                        activity = (NativeGLActivity) ctx;
                }
                if (activity != null)
                    activity.pickVmuImage();
                else
                    setImagePanelStatus("Import unavailable — restart XD, reopen this panel, then tap Import");
            }
        });
        panel.addView(importButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        return panel;
    }

    // ------------------------------------------------------------------
    // XD VMU-3 Fix 12: VMU link panel + NSD pairing (see the fields)
    // ------------------------------------------------------------------

    private LinearLayout buildLinkPanel() {
        LinearLayout panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.rgb(0x18, 0x18, 0x18));
        // Fix 13 (vc28): no in-panel Back button — the bottom
        // "VMU Link" button flips to "Back" while this is open.
        panel.setPadding(dp(8), dp(6), dp(8), dp(6));

        linkStatus = new TextView(getContext());
        linkStatus.setTextColor(Color.rgb(0xcc, 0xcc, 0xcc));
        linkStatus.setGravity(Gravity.CENTER);
        panel.addView(linkStatus, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout content = new LinearLayout(getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        android.widget.ScrollView scroll = new android.widget.ScrollView(getContext());
        scroll.addView(content);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        Button hostButton = new Button(getContext());
        hostButton.setText("Host a link — wait for the other XD");
        styleDcButton(hostButton, DC_PURPLE);
        hostButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onLinkHostPressed();
            }
        });
        content.addView(hostButton, panelButtonParams());

        TextView joinLabel = new TextView(getContext());
        joinLabel.setText("Join a host on your Wi-Fi:");
        joinLabel.setTextColor(Color.rgb(0x99, 0x99, 0x99));
        joinLabel.setGravity(Gravity.CENTER);
        content.addView(joinLabel, wrapParams());

        linkHostsList = new LinearLayout(getContext());
        linkHostsList.setOrientation(LinearLayout.VERTICAL);
        content.addView(linkHostsList, wrapParams());
        rebuildLinkHosts();

        LinearLayout ipRow = new LinearLayout(getContext());
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        linkIpField = new EditText(getContext());
        linkIpField.setHint("or type the host's IP, e.g. 192.168.1.50");
        linkIpField.setTextColor(Color.rgb(0xee, 0xee, 0xee));
        linkIpField.setHintTextColor(Color.rgb(0x88, 0x88, 0x88));
        linkIpField.setSingleLine(true);
        // XD vc31: same dot fix as the top-screen dialog (the
        // XVMU recipe) — a digits-only key listener over a
        // TEXT/URI raw input type, so periods survive typing and
        // pasting here too.
        linkIpField.setKeyListener(android.text.method.DigitsKeyListener
                .getInstance("0123456789."));
        linkIpField.setRawInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_URI
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ipRow.addView(linkIpField, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button joinButton = new Button(getContext());
        joinButton.setText("Join");
        styleDcButton(joinButton, DC_PURPLE);
        joinButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String ip = linkIpField.getText() == null
                        ? "" : linkIpField.getText().toString();
                onLinkJoinIp(ip);
            }
        });
        ipRow.addView(joinButton, new LinearLayout.LayoutParams(dp(96), dp(48)));
        content.addView(ipRow, wrapParams());

        Button localButton = new Button(getContext());
        localButton.setText("Link a second VMU on this device");
        styleDcButton(localButton, DC_PURPLE);
        localButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onLinkLocalPressed();
            }
        });
        content.addView(localButton, panelButtonParams());

        linkViewButton = new Button(getContext());
        linkViewButton.setText("Viewing VMU 1");
        styleDcButton(linkViewButton, DC_BLUE);
        linkViewButton.setVisibility(View.GONE);
        linkViewButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onLinkViewPressed();
            }
        });
        content.addView(linkViewButton, panelButtonParams());

        LinearLayout bottomRow = new LinearLayout(getContext());
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        Button unplugButton = new Button(getContext());
        unplugButton.setText("Unplug link");
        styleDcButton(unplugButton, DC_RED);
        unplugButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onLinkUnplugPressed();
            }
        });
        bottomRow.addView(unplugButton, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button resetButton = new Button(getContext());
        resetButton.setText("Reset VMU");
        styleDcButton(resetButton, DC_YELLOW);
        resetButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onLinkResetPressed();
            }
        });
        LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(0, dp(48), 1f);
        resetParams.setMargins(dp(6), 0, 0, 0);
        bottomRow.addView(resetButton, resetParams);
        panel.addView(bottomRow, wrapParams());
        return panel;
    }

    private LinearLayout.LayoutParams panelButtonParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        p.setMargins(0, dp(2), 0, dp(2));
        return p;
    }

    private LinearLayout.LayoutParams wrapParams() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private void doJoinLink(String ip) {
        String err = JNIdc.vmuLinkJoinWifi(ip);
        linkLocalMessage = (err == null || err.isEmpty()) ? null : err;
        refreshLinkPanel();
    }

    // ------------------------------------------------------------------
    // Fix 15: the link actions, shared by the bottom fallback panel
    // and the top-screen VmuLinkDialog — one implementation, so the
    // two surfaces can never disagree about what a button does.
    // ------------------------------------------------------------------

    void onLinkHostPressed() {
        String err = JNIdc.vmuLinkHostWifi();
        if (err == null || err.isEmpty()) {
            weHost = true;
            linkLocalMessage = null;
            registerLinkService();
        } else {
            linkLocalMessage = err;
        }
        refreshLinkPanel();
    }

    void onLinkJoinIp(String ip) {
        String trimmed = ip == null ? "" : ip.trim();
        if (trimmed.isEmpty()) {
            linkLocalMessage = "Type the host XD's IP address first";
            refreshLinkPanel();
            return;
        }
        doJoinLink(trimmed);
    }

    void onLinkLocalPressed() {
        String err = JNIdc.vmuLinkLocal(vmuImageCandidates());
        linkLocalMessage = (err == null || err.isEmpty()) ? null : err;
        refreshLinkPanel();
    }

    void onLinkViewPressed() {
        JNIdc.vmuLinkSetActive(JNIdc.vmuLinkActive() == 1 ? 0 : 1);
        linkShownText = null; // force a label refresh
        refreshLinkPanel();
    }

    void onLinkUnplugPressed() {
        JNIdc.vmuLinkStop();
        weHost = false;
        unregisterLinkService();
        linkLocalMessage = null;
        refreshLinkPanel();
    }

    void onLinkResetPressed() {
        JNIdc.vmuLinkReset();
        linkLocalMessage = "VMU reset — the cable stayed plugged in";
        refreshLinkPanel();
    }

    /** The VMU 1<->2 switch label, or null when there is no second
     * VMU (the switch stays hidden on both surfaces). */
    private String linkViewLabel() {
        String second = JNIdc.vmuLinkSecondPath();
        if (second == null || second.isEmpty())
            return null;
        return JNIdc.vmuLinkActive() == 1
                ? "Viewing VMU 2 (" + new File(second).getName() + ") — tap for VMU 1"
                : "Viewing VMU 1 — tap for VMU 2 (" + new File(second).getName() + ")";
    }

    /** Keeps the link menu's status line + VMU switch label current,
     * on whichever surface is showing it (Fix 15: both are updated;
     * only the visible one is seen). */
    private void refreshLinkPanel() {
        if (linkStatus == null)
            return;
        reconcileLinkNsd();
        int state = JNIdc.vmuLinkState();
        String text;
        if (!playMode && state == JNIdc.LINK_IDLE)
            text = "Start Play VMU first — the link plugs into the VMU you are playing";
        else if (linkLocalMessage != null)
            text = linkLocalMessage;
        else
            text = JNIdc.vmuLinkStatus();
        String second = JNIdc.vmuLinkSecondPath();
        String sig = state + "|" + text + "|" + JNIdc.vmuLinkActive() + "|" + second;
        if (sig.equals(linkShownText))
            return;
        linkShownText = sig;
        linkStatus.setText(text);
        String viewLabel = linkViewLabel();
        if (linkViewButton != null) {
            if (viewLabel != null) {
                linkViewButton.setVisibility(View.VISIBLE);
                linkViewButton.setText(viewLabel);
            } else {
                linkViewButton.setVisibility(View.GONE);
            }
        }
        if (linkTopPanel != null)
            linkTopPanel.refresh(text, viewLabel);
    }

    /** If the native link died (or the session ended) while we were
     * the NSD host, drop the advertisement with it. */
    private void reconcileLinkNsd() {
        if (!weHost)
            return;
        int state = JNIdc.vmuLinkState();
        if (state == JNIdc.LINK_IDLE || state == JNIdc.LINK_DOWN
                || state == JNIdc.LINK_ERROR) {
            weHost = false;
            unregisterLinkService();
        }
    }

    private void rebuildLinkHosts() {
        // Fix 15: the top-screen menu shows the same discovered
        // hosts; keep both lists in step.
        if (linkTopPanel != null)
            linkTopPanel.rebuildHosts(new HashMap<>(nsdHosts));
        if (linkHostsList == null)
            return;
        linkHostsList.removeAllViews();
        if (nsdHosts.isEmpty()) {
            TextView none = new TextView(getContext());
            none.setText("No other XD found yet — on the other device, open VMU Link and tap Host");
            none.setTextColor(Color.rgb(0x99, 0x99, 0x99));
            none.setGravity(Gravity.CENTER);
            linkHostsList.addView(none);
            return;
        }
        for (final Map.Entry<String, String> e : nsdHosts.entrySet()) {
            Button b = new Button(getContext());
            b.setText("Join " + e.getKey() + " — " + e.getValue());
            styleDcButton(b, DC_PURPLE);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    doJoinLink(e.getValue());
                }
            });
            linkHostsList.addView(b, panelButtonParams());
        }
    }

    private NsdManager nsd() {
        if (nsdManager == null)
            nsdManager = (NsdManager) getContext().getApplicationContext()
                    .getSystemService(Context.NSD_SERVICE);
        return nsdManager;
    }

    private void acquireMulticastLock() {
        if (multicastLock == null) {
            WifiManager wm = (WifiManager) getContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null)
                return;
            multicastLock = wm.createMulticastLock("xd-vmu-link");
            multicastLock.setReferenceCounted(false);
        }
        if (!multicastLock.isHeld())
            multicastLock.acquire();
    }

    private void releaseMulticastLockIfIdle() {
        if (multicastLock != null && multicastLock.isHeld()
                && nsdDiscovery == null && nsdRegistration == null)
            multicastLock.release();
    }

    private void startLinkDiscovery() {
        NsdManager nsd = nsd();
        if (nsd == null || nsdDiscovery != null)
            return;
        acquireMulticastLock();
        nsdDiscovery = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                String name = info.getServiceName();
                if (name == null || !name.startsWith(NSD_SERVICE_NAME))
                    return;
                if (name.equals(nsdRegisteredName))
                    return; // our own advertisement
                queueResolve(info);
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                final String name = info.getServiceName();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (nsdHosts.remove(name) != null)
                            rebuildLinkHosts();
                    }
                });
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.i("XD-VMU3", "NSD discovery start failed: " + errorCode);
                nsdDiscovery = null;
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                Log.i("XD-VMU3", "NSD discovery stop failed: " + errorCode);
                nsdDiscovery = null;
            }
        };
        try {
            nsd.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdDiscovery);
        } catch (Exception e) {
            Log.i("XD-VMU3", "NSD discovery unavailable: " + e.getMessage());
            nsdDiscovery = null;
            releaseMulticastLockIfIdle();
        }
    }

    private void stopLinkDiscovery() {
        if (nsdDiscovery != null) {
            try {
                nsd().stopServiceDiscovery(nsdDiscovery);
            } catch (Exception ignored) {
            }
            nsdDiscovery = null;
        }
        releaseMulticastLockIfIdle();
    }

    // NSD allows only one outstanding resolveService on older Android
    // versions, so resolves are serialized through a tiny queue.
    private void queueResolve(NsdServiceInfo info) {
        synchronized (nsdResolveQueue) {
            nsdResolveQueue.add(info);
        }
        pumpResolve();
    }

    private void pumpResolve() {
        final NsdServiceInfo next;
        synchronized (nsdResolveQueue) {
            if (nsdResolving || nsdResolveQueue.isEmpty())
                return;
            nsdResolving = true;
            next = nsdResolveQueue.remove(0);
        }
        try {
            nsd().resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    resolveDone();
                }

                @Override
                public void onServiceResolved(NsdServiceInfo info) {
                    java.net.InetAddress host = info.getHost();
                    if (host != null) {
                        final String name = info.getServiceName();
                        final String ip = host.getHostAddress();
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!ip.equals(nsdHosts.put(name, ip)))
                                    rebuildLinkHosts();
                            }
                        });
                    }
                    resolveDone();
                }

                private void resolveDone() {
                    synchronized (nsdResolveQueue) {
                        nsdResolving = false;
                    }
                    pumpResolve();
                }
            });
        } catch (Exception e) {
            synchronized (nsdResolveQueue) {
                nsdResolving = false;
            }
        }
    }

    private void registerLinkService() {
        NsdManager nsd = nsd();
        if (nsd == null || nsdRegistration != null)
            return;
        acquireMulticastLock();
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(NSD_SERVICE_NAME);
        info.setServiceType(NSD_SERVICE_TYPE);
        info.setPort(JNIdc.LINK_PORT);
        nsdRegistration = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo info) {
                nsdRegisteredName = info.getServiceName();
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                Log.i("XD-VMU3", "NSD registration failed: " + errorCode);
                nsdRegistration = null;
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo info) {
                nsdRegisteredName = null;
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {
                Log.i("XD-VMU3", "NSD unregistration failed: " + errorCode);
            }
        };
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdRegistration);
        } catch (Exception e) {
            Log.i("XD-VMU3", "NSD registration unavailable: " + e.getMessage());
            nsdRegistration = null;
            releaseMulticastLockIfIdle();
        }
    }

    private void unregisterLinkService() {
        if (nsdRegistration != null) {
            try {
                nsd().unregisterService(nsdRegistration);
            } catch (Exception ignored) {
            }
            nsdRegistration = null;
            nsdRegisteredName = null;
        }
        releaseMulticastLockIfIdle();
    }

    private Button imageRow(String line1, String line2, boolean selected, int accent,
            View.OnClickListener onClick) {
        Button b = new Button(getContext());
        b.setText(line2 == null || line2.isEmpty() ? line1 : line1 + "\n" + line2);
        b.setTextSize(12);
        b.setGravity(Gravity.CENTER_VERTICAL);
        styleDcButton(b, accent);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        p.setMargins(0, dp(2), 0, dp(2));
        b.setLayoutParams(p);
        return b;
    }

    /**
     * Rebuilds the chooser rows. GAME-file info comes from the native
     * inspector (same pre-validation as session start), gathered on a
     * worker thread so the panel never blocks the UI.
     */
    private void refreshImageList() {
        if (imageList == null)
            return;
        final int gen = ++imageScanGen;
        setImagePanelStatus(chosenImagePath == null
                ? "Play VMU image: Automatic"
                : "Play VMU image: " + new File(chosenImagePath).getName());
        imageList.removeAllViews();
        imageList.addView(imageRow(
                (chosenImagePath == null ? "● " : "○ ") + "Automatic",
                "Play VMU picks the game's own image (data/ folder, per-game A1 first)",
                chosenImagePath == null, DC_BLUE,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        chosenImagePath = null;
                        saveChosenImage();
                        refreshImageList();
                    }
                }));
        final List<File> images = vmuChooserImages();
        if (images.isEmpty()) {
            TextView none = new TextView(getContext());
            none.setText("No VMU images found — import one below");
            none.setTextColor(Color.rgb(0x99, 0x99, 0x99));
            none.setGravity(Gravity.CENTER);
            imageList.addView(none);
            return;
        }
        TextView scanning = new TextView(getContext());
        scanning.setText("Scanning…");
        scanning.setTextColor(Color.rgb(0x99, 0x99, 0x99));
        scanning.setGravity(Gravity.CENTER);
        imageList.addView(scanning);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String> games = new ArrayList<>();
                for (File f : images)
                    games.add(JNIdc.vmuEmuInspectImage(f.getAbsolutePath()));
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != imageScanGen || imageList == null)
                            return; // a newer scan superseded this one
                        // Drop the "Scanning…" row (last child).
                        int n = imageList.getChildCount();
                        if (n > 1)
                            imageList.removeViewAt(n - 1);
                        for (int i = 0; i < images.size(); i++) {
                            final File f = images.get(i);
                            String game = games.get(i);
                            String path = f.getAbsolutePath();
                            boolean selected = path.equals(chosenImagePath);
                            StringBuilder line2 = new StringBuilder();
                            String desc = describeFileName(f.getName());
                            if (desc != null)
                                line2.append(desc);
                            // Fix 6: say WHERE the image lives, so the
                            // game's own file (data/ folder — the one
                            // Sonic Adventure actually reads and writes)
                            // is visibly distinct from a stray copy
                            // elsewhere under home/.
                            File parent = f.getParentFile();
                            if (parent != null) {
                                if (line2.length() > 0)
                                    line2.append(" · ");
                                if ("data".equals(parent.getName()))
                                    line2.append("data/ folder — the game's own VMU");
                                else
                                    line2.append("in ").append(parent.getName())
                                            .append("/ — not the game's folder");
                            }
                            if (game == null) {
                                if (line2.length() > 0)
                                    line2.append(" · ");
                                line2.append("Not a valid VMU image");
                            } else if (!game.trim().isEmpty()) {
                                if (line2.length() > 0)
                                    line2.append(" · ");
                                line2.append("Game: ").append(game.trim());
                            } else {
                                if (line2.length() > 0)
                                    line2.append(" · ");
                                line2.append("No VMU game");
                            }
                            if (playMode && path.equals(playImagePath))
                                line2.append(" · in use");
                            imageList.addView(imageRow(
                                    (selected ? "● " : "○ ") + f.getName(),
                                    line2.toString(), selected, DC_GRAY_ACCENT,
                                    new View.OnClickListener() {
                                        @Override
                                        public void onClick(View v) {
                                            chosenImagePath = path;
                                            saveChosenImage();
                                            refreshImageList();
                                        }
                                    }));
                        }
                    }
                });
            }
        }).start();
    }

    /** Called by NativeGLActivity when the document picker returns. */
    void onVmuImportResult(int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            setImagePanelStatus("Import cancelled");
            return;
        }
        final Uri uri = data.getData();
        setImagePanelStatus("Importing…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                importVmuImage(uri);
            }
        }).start();
    }

    void onVmuImportFailed(String message) {
        setImagePanelStatus("Import failed: " + message);
        setPlayStatus("Import failed: " + message);
    }

    /**
     * Copies the picked file into home/data/ under its original name
     * (suffixing on collision), after validating it exactly like a
     * boot image (128 KB + FAT sanity + load check, via the native
     * inspector). Invalid files are rejected, never copied into place.
     * Runs on a worker thread.
     */
    private void importVmuImage(Uri uri) {
        String name = queryDisplayName(uri);
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (name.isEmpty())
            name = "vmu_image.bin";
        if (!name.toLowerCase().endsWith(".bin"))
            name += ".bin";
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(getContext());
        String home = prefs.getString(Config.pref_home, "");
        if (home == null || home.isEmpty()) {
            postImportResult("Import failed: XD home folder is not set yet", false);
            return;
        }
        File dataDir = new File(home, "data");
        if (!dataDir.isDirectory() && !dataDir.mkdirs()) {
            postImportResult("Import failed: cannot create " + dataDir.getPath(), false);
            return;
        }
        File tmp = new File(dataDir, name + ".importing");
        try {
            InputStream in = getContext().getContentResolver().openInputStream(uri);
            if (in == null)
                throw new IOException("cannot open picked file");
            OutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0)
                out.write(buf, 0, r);
            out.close();
            in.close();
        } catch (Exception e) {
            tmp.delete();
            postImportResult("Import failed: could not read the picked file", false);
            return;
        }
        String game = tmp.length() == VMU_IMAGE_SIZE
                ? JNIdc.vmuEmuInspectImage(tmp.getAbsolutePath()) : null;
        if (game == null) {
            tmp.delete();
            postImportResult("Import failed: not a valid VMU image (needs a 128 KB VMU .bin)", false);
            return;
        }
        File dest = new File(dataDir, name);
        if (dest.exists()) {
            String base = name.substring(0, name.length() - 4);
            int i = 1;
            do {
                dest = new File(dataDir, base + " (" + i + ").bin");
                i++;
            } while (dest.exists());
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            postImportResult("Import failed: could not save into " + dataDir.getPath(), false);
            return;
        }
        String msg = "Imported " + dest.getName()
                + (game.trim().isEmpty() ? " (no VMU game in it)" : " — Game: " + game.trim());
        postImportResult(msg, true);
    }

    private void postImportResult(final String message, final boolean refresh) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                setImagePanelStatus(message);
                setPlayStatus(message);
                if (refresh)
                    refreshImageList();
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContext().getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null)
                    return c.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null)
                c.close();
        }
        String seg = uri.getLastPathSegment();
        return seg != null ? seg : "vmu_image.bin";
    }

    private void setPlayStatus(String text) {
        if (playStatus == null)
            return;
        if (text == null) {
            playStatus.setVisibility(View.GONE);
        } else {
            playStatus.setText(text);
            playStatus.setVisibility(View.VISIBLE);
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean stopping =
            new java.util.concurrent.atomic.AtomicBoolean();

    private void enterPlayVmu() {
        if (stopping.get()) {
            setPlayStatus("Finishing previous VMU session…");
            return;
        }
        // XD VMU-3 Fix 3: a chosen image (VMU Image panel) overrides
        // the automatic priority pick. If the chosen file was deleted,
        // fall back to Automatic.
        String[] candidates;
        if (chosenImagePath != null && !new File(chosenImagePath).isFile()) {
            setPlayStatus("Chosen VMU image is gone — using Automatic");
            chosenImagePath = null;
            saveChosenImage();
        }
        if (chosenImagePath != null) {
            candidates = new String[] { chosenImagePath };
        } else {
            candidates = vmuImageCandidates();
            if (candidates.length == 0) {
                setPlayStatus("No VMU image found in XD's data folder");
                return;
            }
        }
        String chosen = JNIdc.vmuEmuStart(candidates);
        if (chosen == null) {
            String err = JNIdc.vmuEmuLastError();
            setPlayStatus(err == null || err.isEmpty() ? "Play VMU failed to start" : err);
            return;
        }
        playImagePath = chosen;
        playMode = true;
        playButtons = 0;
        lastPlaySeq = -1; // Fix 3: heartbeat watchdog starts fresh
        lastPlaySeqAt = SystemClock.uptimeMillis();
        haveRenderedFrame = false; // Fix 4: first poll always renders
        // Fix 4: while playing, no panel view may hold keyboard focus
        // (a focused button reroutes D-pad navigation and can swallow
        // keys before the dispatch-level forwarding sees them). The
        // buttons stay fully touchable; the content root takes focus
        // instead. Restored in exitPlayVmu.
        setViewsFocusable(rootLayout, false);
        if (rootLayout != null) {
            rootLayout.setFocusable(true);
            rootLayout.setFocusableInTouchMode(true);
            rootLayout.requestFocus();
        }
        lastActive = true; // render the emulated LCD, not the absent tint
        if (noVmuLabel != null)
            noVmuLabel.setVisibility(View.GONE);
        ghostHave = false;
        playButton.setText("Exit VMU");
        String game = JNIdc.vmuEmuGameName();
        // Fix 6: name the folder too, so the session's file is visibly
        // the game's own data/ image (the round-trip identity check).
        File chosenFile = new File(chosen);
        String file = chosenFile.getName();
        File chosenParent = chosenFile.getParentFile();
        if (chosenParent != null)
            file += " (" + chosenParent.getName() + "/)";
        setPlayStatus(game == null || game.isEmpty()
                ? "Play VMU: " + file + " (no game in this VMU)"
                : "Play VMU: " + game.trim() + " — " + file);
    }

    /**
     * Saves the session's flash image back and leaves Play VMU mode.
     * Safe to call from any thread and when not in play mode; the UI
     * part is posted to the UI thread. (NativeGLActivity's game-start
     * path relies on the native side having already saved in that case;
     * the extra vmuEmuStop() here is then a no-op.)
     */
    void exitPlayVmu() {
        if (!playMode)
            return;
        playMode = false;
        playButtons = 0;
        playImagePath = null;
        haveRenderedFrame = false;
        // Never wait for native shutdown or flash writes on Android's UI thread.
        if (stopping.compareAndSet(false, true)) {
            new Thread(() -> {
                try { JNIdc.vmuEmuStop(); }
                finally { stopping.set(false); }
            }, "XD-VMU-stop").start();
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (playButton != null)
                    playButton.setText("Play VMU");
                setPlayStatus("Play VMU closed");
                lastChanged = -1; // passive feed redraws from scratch
                ghostHave = false;
                setViewsFocusable(rootLayout, true); // Fix 4: undo play-mode focus lockout
            }
        });
    }

    /** Fix 4: recursively set focusable on a view tree (null-safe). */
    private static void setViewsFocusable(View v, boolean focusable) {
        if (v == null)
            return;
        v.setFocusable(focusable);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                setViewsFocusable(g.getChildAt(i), focusable);
        }
    }

    /** Fix 4: direct host for the import picker (see the Import button). */
    void setHostActivity(NativeGLActivity activity) {
        hostActivity = activity;
    }

    boolean isPlayMode() {
        return playMode;
    }

    private void pollPlayVmu() {
        if (!JNIdc.vmuEmuIsActive()) {
            // The native side force-stopped the session because a
            // Dreamcast game was started (it saved the image first).
            exitPlayVmu();
            return;
        }
        // XD VMU-3 Fix 3: no vmuEmuUpdate() here anymore — the native
        // session thread steps the emulator at full speed and applies
        // input at its 60 Hz cadence. This poll only renders the
        // latest published LCD snapshot, and watches the thread's
        // heartbeat: if published frames stop advancing for 3 s the
        // thread is wedged in native code, so end the mode (the
        // native stop then detaches rather than hanging this UI
        // thread) instead of freezing the screen like vc17 did.
        long seq = JNIdc.vmuEmuFrameSeq();
        long now = SystemClock.uptimeMillis();
        if (seq != lastPlaySeq) {
            lastPlaySeq = seq;
            lastPlaySeqAt = now;
        } else if (now - lastPlaySeqAt > 3000) {
            exitPlayVmu();
            handler.post(new Runnable() {
                @Override
                public void run() {
                    setPlayStatus("Play VMU stopped responding — session ended");
                }
            });
            return;
        }
        if (JNIdc.vmuEmuCopyPixels(srcPixels)) {
            // XD VMU-3 Fix 4: only render when the frame actually
            // changed. CopyPixels returns true whenever a snapshot
            // exists, and the native side republishes after every step
            // iteration, so vc18 re-rendered the full screen on every
            // poll even for a static title screen. That wasted the UI
            // thread (the same thread that dispatches controller keys),
            // stepped the ghosting decay at poll cadence rather than
            // frame cadence (uneven steps read as brightness pulsing /
            // flashing), and swapped identical bitmaps dozens of times
            // per second. With the gate, a static frame costs one
            // 1536-int compare per 16 ms poll; ghosting still gets a
            // few extra renders after each change so its trail can
            // converge on the new frame.
            boolean changed = !haveRenderedFrame
                    || !Arrays.equals(srcPixels, lastRenderedPixels);
            if (!changed && (fxGhosting == GH_OFF || ghostSettleRenders <= 0))
                return;
            if (changed) {
                System.arraycopy(srcPixels, 0, lastRenderedPixels, 0,
                        srcPixels.length);
                haveRenderedFrame = true;
                ghostSettleRenders = ghostSettleCount();
            } else {
                ghostSettleRenders--;
            }
            renderFrame(false);
        }
    }

    // ---- Play VMU input: touch pad + forwarded controller keys ----

    private void setPlayButton(int bit, boolean pressed) {
        int mask = pressed ? (playButtons | bit) : (playButtons & ~bit);
        if (mask != playButtons) {
            playButtons = mask;
            if (playMode)
                JNIdc.vmuEmuSetButtons(playButtons);
        }
    }

    // XD VMU-3 Fix 6: the touch pad row (padButton/buildPadPanel) is
    // removed — Xue asked for it gone once physical controls cover the
    // VMU. Input now arrives via handlePlayKey (Java dispatch forward)
    // and the native input-layer hook (xdVmuPadButton).

    /**
     * Controller input forwarded by NativeGLActivity while Play VMU is
     * active. Returns true when the event was consumed for the VMU.
     * Start exits Play VMU: it is the Mode-equivalent action, handled at
     * the app layer (the emulated BIOS leaves EXIT_EX unimplemented, so
     * a real Mode press would blank the session — VMU-3 Milestone 2).
     */
    boolean handlePlayKey(KeyEvent event) {
        if (!playMode)
            return false;
        int bit;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:    bit = BTN_UP; break;
            case KeyEvent.KEYCODE_DPAD_DOWN:  bit = BTN_DOWN; break;
            case KeyEvent.KEYCODE_DPAD_LEFT:  bit = BTN_LEFT; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: bit = BTN_RIGHT; break;
            case KeyEvent.KEYCODE_BUTTON_A:   bit = BTN_A; break;
            case KeyEvent.KEYCODE_BUTTON_B:   bit = BTN_B; break;
            case KeyEvent.KEYCODE_BUTTON_SELECT: bit = BTN_SLEEP; break;
            case KeyEvent.KEYCODE_BUTTON_START:
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                    exitPlayVmu();
                return true;
            default:
                return false;
        }
        // Fix 6: log the physical keycodes this path actually sees, so
        // a device logcat shows which route (Java dispatch vs the
        // native input-layer hook) delivered each button.
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
            Log.i("XD-VMU3", "java key: code=" + event.getKeyCode()
                    + " device=" + (event.getDevice() != null ? event.getDevice().getName() : "?"));
        if (event.getAction() == KeyEvent.ACTION_DOWN)
            setPlayButton(bit, true);
        else if (event.getAction() == KeyEvent.ACTION_UP)
            setPlayButton(bit, false);
        return true;
    }

    // XD VMU-3 Fix 3 (item 4): the physical controller did not drive
    // the VMU on device — only the touch pad worked. Cause: entering
    // Play VMU requires tapping this Presentation's Play VMU button,
    // which gives THIS window input focus on the secondary display;
    // Android then delivers the gamepad's key/motion events to the
    // focused window — this Presentation — not to NativeGLActivity,
    // whose dispatchKeyEvent forwarding (vc15) therefore never saw
    // them. Here they fell through to the dialog's view hierarchy,
    // where the D-pad merely moved focus between the panel buttons
    // and A/B did nothing. Fix: forward at this window too, at
    // dispatch level (before focus navigation); the activity-side
    // forwarding stays for events routed to the main window.
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (handlePanelBack(event)) return true;
        if (playMode && handlePlayKey(event))
            return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (playMode && handlePlayMotion(event))
            return true;
        return super.dispatchGenericMotionEvent(event);
    }

    /** Analog HAT (the stick-click D-pad on many pads) forwarded as VMU D-pad. */
    boolean handlePlayMotion(MotionEvent event) {
        if (!playMode)
            return false;
        if (event.getActionMasked() != MotionEvent.ACTION_MOVE)
            return false;
        // Fix 4: only let an event from a device that actually HAS
        // HAT axes touch the D-pad bits. vc18 ran the updates below on
        // every generic motion event, so any unrelated stick or mouse
        // move (whose HAT axes read 0) cleared D-pad directions the
        // player was holding via key events — the two input paths
        // fought over the shared mask.
        android.view.InputDevice device = event.getDevice();
        if (device == null
                || (device.getMotionRange(MotionEvent.AXIS_HAT_X, event.getSource()) == null
                    && device.getMotionRange(MotionEvent.AXIS_HAT_Y, event.getSource()) == null))
            return false;
        float hx = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        boolean wasHat = (playButtons & (BTN_UP | BTN_DOWN | BTN_LEFT | BTN_RIGHT)) != 0;
        setPlayButton(BTN_LEFT, hx < -0.5f);
        setPlayButton(BTN_RIGHT, hx > 0.5f);
        setPlayButton(BTN_UP, hy < -0.5f);
        setPlayButton(BTN_DOWN, hy > 0.5f);
        return hx != 0 || hy != 0 || wasHat;
    }

    // ------------------------------------------------------------------
    // XD Stage 5: VMU screen effect settings (persisted per app)
    // ------------------------------------------------------------------

    private void loadFxSettings() {
        SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        fxPattern = clamp(prefs.getInt(KEY_PATTERN, SH_GRID), SH_OFF, SH_SUB_STRONG);
        fxStrength = clamp(prefs.getInt(KEY_STRENGTH, 35), 0, 100);
        fxColorCorrection = prefs.getBoolean(KEY_COLOR_CORRECTION, false);
        // Fix 7: ghosting is GBA DS's On/Off toggle; a vc21-era stored
        // Smart/Strong reads as On (its Light blend).
        fxGhosting = prefs.getInt(KEY_GHOSTING, GH_OFF) != GH_OFF ? GH_LIGHT : GH_OFF;
        // Fix 8: ghosting strength; capped at 95 so the trail always
        // converges (at 100 the output would be the previous frame
        // forever).
        fxGhostStrength = clamp(prefs.getInt(KEY_GHOST_STRENGTH, 50), 0, 95);
        fxFilter = clamp(prefs.getInt(KEY_FILTER, FILTER_SHARP), FILTER_SHARP, FILTER_OMNISCALE);
        fxScaleMode = clamp(prefs.getInt(KEY_SCALE_MODE, SCALE_FIT), SCALE_INTEGER, SCALE_EDGES);
    }

    private void saveFxSettings() {
        SharedPreferences prefs = getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putInt(KEY_PATTERN, fxPattern)
                .putInt(KEY_STRENGTH, fxStrength)
                .putBoolean(KEY_COLOR_CORRECTION, fxColorCorrection)
                .putInt(KEY_GHOSTING, fxGhosting)
                .putInt(KEY_GHOST_STRENGTH, fxGhostStrength)
                .putInt(KEY_FILTER, fxFilter)
                .putInt(KEY_SCALE_MODE, fxScaleMode)
                .apply();
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** A settings change takes effect on the VMU image right away. */
    void onFxChanged() {
        saveFxSettings();
        ghostHave = false; // restart ghosting from the current frame
        refreshFxLabels();
        renderFrame(true);
        // Fix 4: in play mode the render above already applied the new
        // settings to the current frame; mark it rendered so the play
        // poller's change gate doesn't immediately redraw it.
        if (playMode) {
            System.arraycopy(srcPixels, 0, lastRenderedPixels, 0,
                    srcPixels.length);
            haveRenderedFrame = true;
            ghostSettleRenders = ghostSettleCount();
        }
    }

    /**
     * Fix 8: extra renders granted after a play-mode frame change so
     * the ghosting trail can converge on the new frame: enough steps
     * for the kept fraction (fxGhostStrength percent per step) to
     * decay under ~10% — 4 at the old fixed 50% blend, more for a
     * heavier trail, capped so a static screen still goes idle.
     */
    private int ghostSettleCount() {
        if (fxGhosting == GH_OFF || fxGhostStrength <= 0)
            return 0;
        double keep = fxGhostStrength / 100.0;
        int n = (int) Math.ceil(Math.log(0.1) / Math.log(keep));
        return Math.max(4, Math.min(60, n));
    }

    private void refreshFxLabels() {
        if (fxScaleButton != null)
            fxScaleButton.setText("Scale: " + SCALE_LABELS[fxScaleMode]);
        if (fxPatternButton != null)
            fxPatternButton.setText("Pattern: " + SHADER_LABELS[fxPattern]);
        if (fxStrengthValue != null)
            fxStrengthValue.setText(fxStrength + "%");
        if (fxColorCorrectionButton != null)
            fxColorCorrectionButton.setText("Color correction: " + (fxColorCorrection ? "On" : "Off"));
        if (fxGhostingButton != null)
            fxGhostingButton.setText("LCD ghosting: " + (fxGhosting != GH_OFF ? "On" : "Off"));
        if (fxFilterButton != null)
            fxFilterButton.setText("Scaling filter: " + FILTER_LABELS[fxFilter]);
    }

    /**
     * XD VMU-3 Fix 8/9: open/close the VMU Screen settings. Primary
     * route: VmuFxDialog on the TOP screen (a Dialog hosted by the
     * activity — Fix 8's Presentation aimed at the default display
     * could never show there; see the class doc), so the bottom
     * screen keeps the VMU at its full size while settings change —
     * and the scale modes stay distinguishable, which they are not
     * in the squeezed area the old panel left. Every change applies
     * live via onFxChanged. Fallback: the legacy bottom panel, used
     * only if the top-screen route is unavailable — and never
     * silently: every step of this route logs under XD-VMU3, so if
     * the bottom panel ever appears again the log says why.
     *
     * Fix 11: this method is a true toggle for the button that
     * calls it. Opening sets the button's label to "Back" (via
     * setFxSettingsOpen); calling again while the dialog is open
     * dismisses it. A close that happens inside the dialog
     * (controller B / Back) reaches the dismiss listener below,
     * which resets the same state — so the label cannot be left
     * stale by any route.
     */
    void toggleFxSettings() {
        if (fxTopPanel != null) {
            // Fix 11: the button (reading "Back" by now) closes
            // the panel it opened. Null the field first so the
            // state is already consistent when the dismiss
            // listener runs; the listener re-asserts the same
            // closed state and no-ops.
            VmuFxDialog dialog = fxTopPanel;
            fxTopPanel = null;
            dialog.dismiss();
            setFxSettingsOpen(false, "toggle button (Back)");
            return;
        }
        if (fxPanel != null && fxPanel.getVisibility() == View.VISIBLE) {
            // Fix 15: the bottom fallback panel is the open route
            // (the dialog route failed when it was opened) — the
            // toggle closes it directly instead of opening the
            // dialog over it while the button reads "Back".
            fxPanel.setVisibility(View.GONE);
            setFxSettingsOpen(false, "toggle button (Back)");
            return;
        }
        if (hostActivity == null) {
            Log.w("XD-VMU3", "VMU Screen: no host activity, using the bottom panel");
        } else {
            VmuFxDialog dialog = hostActivity.createVmuFxDialog(this);
            if (dialog == null) {
                Log.w("XD-VMU3", "VMU Screen: top-screen dialog unavailable"
                        + " (creation failed, see above), using the bottom panel");
            } else {
                fxTopPanel = dialog;
                dialog.setOnDismissListener(d -> {
                    // Catch-all close path: controller B / Back
                    // inside the dialog, dismissFxSettings(), or
                    // any other dismissal lands here, so the
                    // toggle button's label always resets.
                    fxTopPanel = null;
                    setFxSettingsOpen(false, "dialog dismissed");
                });
                try {
                    dialog.show();
                    Log.i("XD-VMU3", "VMU Screen settings open on the top screen");
                    setFxSettingsOpen(true, "toggle button (VMU Screen)");
                    fxPanel.setVisibility(View.GONE);
                    setImagePanelOpen(false, "VMU Screen settings opened");
                    // Fix 15: one top-screen menu at a time — the
                    // link dialog (if open) closes; its dismiss
                    // listener resets the VMU Link toggle. (The
                    // bottom link panel is untouched, as in vc28.)
                    dismissLinkUi();
                    return;
                } catch (Exception e) {
                    Log.e("XD-VMU3", "top-screen VMU settings failed to show,"
                            + " using the bottom panel", e);
                    fxTopPanel = null;
                }
            }
        }
        boolean show = fxPanel.getVisibility() != View.VISIBLE;
        fxPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show)
            setImagePanelOpen(false, "VMU Screen settings opened");
        setFxSettingsOpen(show, "toggle button (bottom panel fallback)");
    }

    /**
     * Fix 11: keep the "VMU Screen" toggle button's label in sync
     * with the settings panel's real state, whichever screen the
     * panel is on. Open → the button reads "Back" and tapping it
     * closes the panel, showing the VMU screen again; closed →
     * it reads "VMU Screen". Called on every open/close path —
     * open via the button, close via the button, close via the
     * controller (the dialog's dismiss listener) — and logs each
     * transition under XD-VMU3. Idempotent: a path that repeats
     * the current state changes nothing and logs nothing.
     */
    private void setFxSettingsOpen(boolean open, String how) {
        if (fxSettingsOpen == open)
            return;
        fxSettingsOpen = open;
        if (fxButton != null)
            fxButton.setText(open ? "Back" : "VMU Screen");
        Log.i("XD-VMU3", "VMU Screen toggle: settings "
                + (open ? "OPEN" : "CLOSED") + " via " + how
                + " — button now reads \"" + (open ? "Back" : "VMU Screen") + "\"");
    }

    /** Fix 8: close the top-screen settings if they are open. */
    void dismissFxSettings() {
        if (fxTopPanel != null) {
            try {
                fxTopPanel.dismiss();
            } catch (Exception ignored) {
            }
            fxTopPanel = null;
        }
    }

    private LinearLayout fxRow() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView fxLabel(String text) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextColor(Color.rgb(0xcc, 0xcc, 0xcc));
        label.setTextSize(13);
        label.setMinWidth(150);
        return label;
    }

    private LinearLayout buildFxPanel() {
        LinearLayout panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.rgb(0x18, 0x18, 0x18));
        // Fix 13 (vc28): no in-panel Back button — the bottom
        // "VMU Screen" button flips to "Back" while this is open.

        // Scale (GBA DS's scale modes): tap cycles Pixel Perfect /
        // Full Width / Zoom / Stretch / Edge Stretch.
        LinearLayout scaleRow = fxRow();
        scaleRow.addView(fxLabel("Scale"));
        fxScaleButton = new Button(getContext());
        fxScaleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fxScaleMode = (fxScaleMode + 1) % SCALE_LABELS.length;
                onFxChanged();
            }
        });
        styleDcButton(fxScaleButton, DC_BLUE);
        scaleRow.addView(fxScaleButton);
        panel.addView(scaleRow);

        // Pattern (GBA DS "Shader"): tap cycles through the choices.
        LinearLayout patternRow = fxRow();
        patternRow.addView(fxLabel("Pattern"));
        fxPatternButton = new Button(getContext());
        fxPatternButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fxPattern = (fxPattern + 1) % SHADER_LABELS.length;
                onFxChanged();
            }
        });
        styleDcButton(fxPatternButton, DC_BLUE);
        patternRow.addView(fxPatternButton);
        panel.addView(patternRow);

        // Pattern strength (GBA DS lcd_strength): 0..100 in steps of 5.
        LinearLayout strengthRow = fxRow();
        strengthRow.addView(fxLabel("Pattern strength"));
        Button minus = new Button(getContext());
        minus.setText("-");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (fxStrength > 0) {
                    fxStrength = Math.max(0, fxStrength - 5);
                    onFxChanged();
                }
            }
        });
        styleDcButton(minus, DC_RED);
        strengthRow.addView(minus);
        fxStrengthValue = new TextView(getContext());
        fxStrengthValue.setTextColor(Color.WHITE);
        fxStrengthValue.setGravity(Gravity.CENTER);
        fxStrengthValue.setMinWidth(64);
        strengthRow.addView(fxStrengthValue);
        Button plus = new Button(getContext());
        plus.setText("+");
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (fxStrength < 100) {
                    fxStrength = Math.min(100, fxStrength + 5);
                    onFxChanged();
                }
            }
        });
        styleDcButton(plus, DC_GREEN);
        strengthRow.addView(plus);
        panel.addView(strengthRow);

        // Color correction (GBA DS color_correction): tap toggles.
        LinearLayout ccRow = fxRow();
        ccRow.addView(fxLabel("Colors"));
        fxColorCorrectionButton = new Button(getContext());
        fxColorCorrectionButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fxColorCorrection = !fxColorCorrection;
                onFxChanged();
            }
        });
        styleDcButton(fxColorCorrectionButton, DC_YELLOW);
        ccRow.addView(fxColorCorrectionButton);
        panel.addView(ccRow);

        // LCD ghosting: GBA DS's setting is an On/Off toggle (On is
        // its Light blend); tap toggles.
        LinearLayout ghostRow = fxRow();
        ghostRow.addView(fxLabel("Ghosting"));
        fxGhostingButton = new Button(getContext());
        fxGhostingButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fxGhosting = fxGhosting == GH_OFF ? GH_LIGHT : GH_OFF;
                onFxChanged();
            }
        });
        styleDcButton(fxGhostingButton, DC_RED);
        ghostRow.addView(fxGhostingButton);
        panel.addView(ghostRow);

        // Scaling filter: tap cycles Sharp / Smooth / Scale2x /
        // Scale4x / hq2x / MMPX / xBR-lv2 / xBR-lv3 / OmniScale.
        LinearLayout filterRow = fxRow();
        filterRow.addView(fxLabel("Scaling filter"));
        fxFilterButton = new Button(getContext());
        fxFilterButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fxFilter = (fxFilter + 1) % FILTER_LABELS.length;
                onFxChanged();
            }
        });
        styleDcButton(fxFilterButton, DC_GRAY_ACCENT);
        filterRow.addView(fxFilterButton);
        panel.addView(filterRow);

        refreshFxLabels();
        return panel;
    }

    // ------------------------------------------------------------------
    // XD Stage 5: effects pipeline (ported from GBA DS; see class doc)
    // ------------------------------------------------------------------

    /**
     * LCD ghosting, ported from GBA DS src/game.c ghost_frame(): blends
     * the new frame with the ones before it, per mode. Returns the array
     * to display (ghostOut when ghosting is on, fb itself when off) and
     * updates ghostSettling: true while the blended output still differs
     * from the source frame, so pollVmu keeps redrawing until it settles.
     * Adaptation: GBA DS steps this once per presented frame (~60 Hz);
     * here it steps once per 100 ms poll/redraw, so Strong's trail takes
     * longer in wall-clock time to converge.
     */
    private int[] ghostStep(int[] fb) {
        if (fxGhosting == GH_OFF) {
            ghostHave = false;
            ghostSettling = false;
            return fb;
        }
        if (!ghostHave) {
            System.arraycopy(fb, 0, ghostPrev, 0, fb.length);
            System.arraycopy(fb, 0, ghostPrev2, 0, fb.length);
            System.arraycopy(fb, 0, ghostOut, 0, fb.length);
            ghostHave = true;
            ghostSettling = false;
            return ghostOut;
        }
        boolean settling = false;
        for (int i = 0; i < fb.length; i++) {
            int a = fb[i], b = ghostPrev[i];
            if (fxGhosting == GH_STRONG) {
                // Each colour a third of the way from what was shown to
                // the new one (rounded away from what was shown, so it
                // arrives): about three frames to follow a change.
                int o = ghostOut[i], r = a & 0xFF000000;
                for (int s = 0; s < 24; s += 8) {
                    int cur = (a >>> s) & 255, was = (o >>> s) & 255, d = cur - was;
                    was += (d + (d > 0 ? 2 : d < 0 ? -2 : 0)) / 3;
                    r |= was << s;
                }
                ghostOut[i] = r;
            } else if (fxGhosting == GH_SMART) {
                // Only a pixel that is back to what it was two frames ago,
                // after a frame of something else, is blended: a flicker.
                boolean flicker = a == ghostPrev2[i] && a != b;
                ghostOut[i] = flicker ? (a | b) - (((a ^ b) & 0xFEFEFEFE) >>> 1) : a;
            } else { // GH_LIGHT
                // Fix 8: weighted trail — fxGhostStrength percent of
                // the previous frame lingers. At 50 this is GBA DS's
                // Light blend exactly (the rounded-up average of each
                // byte, via the bit trick); other weights use the
                // general per-channel form, which reduces to the same
                // values at 50.
                int t = fxGhostStrength;
                if (t == 50) {
                    ghostOut[i] = (a | b) - (((a ^ b) & 0xFEFEFEFE) >>> 1);
                } else if (t <= 0) {
                    ghostOut[i] = a;
                } else if (t >= 100) {
                    ghostOut[i] = b;
                } else {
                    int r = a & 0xFF000000;
                    for (int s = 0; s < 24; s += 8) {
                        int cur = (a >>> s) & 255, was = (b >>> s) & 255;
                        r |= ((cur * (100 - t) + was * t + 50) / 100) << s;
                    }
                    ghostOut[i] = r;
                }
            }
            if (ghostOut[i] != a)
                settling = true;
            ghostPrev2[i] = b;
            ghostPrev[i] = a;
        }
        ghostSettling = settling;
        return ghostOut;
    }

    /**
     * Color correction table, ported from GBA DS src/ui.c cc_build()
     * (GBA mode only): mGBA's GBA Color shader as mGBA runs it by
     * default — each channel to the power 2.5 (target gamma 2.0 + the
     * 0.5 darken), times luminance 0.93, through the colour matrix, back
     * to the power 1/2.0 — plus the subpixel presets' hue-preserving
     * brightening (gain). The table is indexed by the 5-bit colour each
     * 8-bit channel came from (cc_key), 32768 entries. Channel order in
     * the packed ints matches upstream: blue in the low byte.
     */
    private void buildCcLut(int mode, int gain) {
        boolean cc = mode != 0;
        final double[][] gbaM = {
                { 0.80, 0.275, -0.075 },
                { 0.135, 0.64, 0.225 },
                { 0.195, 0.155, 0.65 } };
        final double gam = 2.0, lum = 0.93, dark = 0.5;
        if (ccLut == null)
            ccLut = new int[32768];
        for (int c = 0; c < 32768; c++) {
            double[] in = new double[3];
            for (int k = 0; k < 3; k++) {
                int v5 = (c >> (k * 5)) & 31;
                double v = ((v5 << 3) | (v5 >> 2)) / 255.0;
                if (cc)
                    v = Math.pow(v, gam + dark) * lum;
                in[k] = v < 0 ? 0 : v > 1 ? 1 : v;
            }
            double[] o = new double[3];
            double top = 0;
            for (int k = 0; k < 3; k++) {
                double v = cc ? gbaM[k][0] * in[0] + gbaM[k][1] * in[1] + gbaM[k][2] * in[2] : in[k];
                v = v < 0 ? 0 : v > 1 ? 1 : v;
                o[k] = cc ? Math.pow(v, 1.0 / gam) : v;
                if (o[k] > top)
                    top = o[k];
            }
            // Brightened (a pattern's stripes darken it again), all three
            // channels alike so the colour keeps its hue.
            double f = gain / 100.0;
            if (top > 0 && f * top > 1)
                f = Math.max(1.0, 1.0 / top);
            int out = 0;
            for (int k = 0; k < 3; k++) {
                int b = (int) (o[k] * f * 255.0 + 0.5);
                out |= (b > 255 ? 255 : b) << (k * 8);
            }
            ccLut[c] = out;
        }
        ccLutMode = mode;
        ccLutGain = gain;
    }

    /** GBA DS src/ui.c cc_refresh() + ui_color_correct(). */
    private void refreshCc() {
        int gain = fxPattern >= SH_SUB_LIGHT ? SUB_GAINS[fxPattern - SH_SUB_LIGHT] : 100;
        int mode = fxColorCorrection ? 1 : 0;
        ccActive = mode != 0 || gain != 100;
        if (ccActive && (ccLut == null || ccLutMode != mode || ccLutGain != gain))
            buildCcLut(mode, gain);
    }

    private int colorCorrect(int p) {
        int key = (p >> 3 & 31) | (p >> 11 & 31) << 5 | (p >> 19 & 31) << 10;
        return ccLut[key] | (p & 0xFF000000);
    }

    /**
     * Recolors the 48x32 source framebuffer, runs the Stage 5 effects
     * (ghosting, then color correction, as in GBA DS's order), and
     * publishes the frame to the GL pipeline (publishFrame), which
     * applies the scaling filter, pattern and scale mode.
     *
     * Orientation (Stage 5, correcting Stage 4): the passive source
     * is row-flipped on Y only (publishFrame writes displayed row y
     * from source row VMU_HEIGHT - 1 - y). On the AYN Thor the raw framebuffer renders as
     * a pure vertical flip on the bottom screen; Stage 4's 180-degree
     * rotation (both axes) overcorrected that into a horizontal mirror
     * (device-tested 2026-12-24). Only the VMU pixels are flipped here;
     * the rest of the Presentation (Settings button etc.) renders
     * upright already and is untouched.
     *
     * XD VMU-3 Fix 3: Play VMU uses a different source with the
     * opposite quirk. The passive mapping above is device-proven
     * correct for Flycast's framebuffer, but vc15–vc17 fed the
     * emulated VMU's LCD through the same Y-flip and Xue's photo
     * showed the Chao Adventure title screen rotated 180 degrees
     * (upside down AND mirrored). The two sources therefore differ by
     * 180 degrees: libevmu's EvmuLcd_pixel(x, y) buffer (true raster
     * order — row 0 is the top; the Milestone 2 (x, y)/(row, col)
     * trap) needs the Y-flip composed with a 180-degree rotation,
     * which is an X-flip only. So in play mode the renderers map
     * baseX = (VMU_WIDTH - 1 - x) * scale, baseY = y * scale. The
     * passive path above is byte-for-byte unchanged.
     *
     * XD VMU-3 Fix 4: the Fix 3 deduction above was WRONG, and vc18
     * rendered the play-mode title as a pure horizontal mirror on
     * device. A native harness (vmu-research/spike/harness4.c) booting
     * a copy of Xue's Chao image through the app's vendored libevmu
     * proves the snapshot publishLcdLocked() produces — EvmuLcd_pixel
     * (x, y) into grid[y][x] — IS the true image already: its ASCII
     * dump reads CHAO / ADVENTURE / PUSH A correctly, and libevmu's
     * own composed display buffer (pixelBuffer, STAD window applied)
     * is byte-identical to it at every sample (STAD stays 0 for this
     * title). So play mode needs NO flip at all (identity). A JVM
     * harness driving these very renderer methods confirms every
     * play path (sharp, smooth, and the ghosting/CC/pattern
     * pre-stages, which have no geometry of their own) now
     * reproduces the true frame exactly, while the passive path
     * still applies its proven Y-flip. See logs/vmu3-fix4.log.
     *
     * XD VMU-3 Fix 7: the geometry conclusions above are unchanged —
     * publishFrame still applies the passive Y-flip / play identity
     * row mapping — but the integer-scaled bitmap renderers
     * (renderSharp/renderSmooth and the CPU pattern mask) are gone:
     * scaling, the scaling filters and the pattern now run in
     * VmuGlRenderer's shaders, copied from GBA DS (see the class
     * doc). The ghosting/CC pre-stages below are untouched.
     */
    private void renderFrame(boolean force) {
        for (int i = 0; i < srcColor.length; i++) {
            if (!lastActive)
                srcColor[i] = LCD_ABSENT;
            else
                srcColor[i] = (srcPixels[i] & 0x00FFFFFF) != 0 ? LCD_ON : LCD_OFF;
        }

        int[] frame = ghostStep(srcColor);

        refreshCc();
        if (ccActive) {
            for (int i = 0; i < frame.length; i++)
                ccFrame[i] = colorCorrect(frame[i]);
            frame = ccFrame;
        }

        publishFrame(frame);
    }

    /** The current settings as VmuGlRenderer's snapshot. */
    private VmuGlRenderer.Fx fxSnapshot() {
        VmuGlRenderer.Fx f = new VmuGlRenderer.Fx();
        f.pattern = fxPattern;
        f.strength = fxStrength;
        f.filter = fxFilter;
        f.scaleMode = fxScaleMode;
        if (fxPattern >= SH_SUB_LIGHT && fxPattern <= SH_SUB_STRONG) {
            float[] preset = SUB_PRESETS[fxPattern - SH_SUB_LIGHT];
            f.subOther = preset[0];
            f.subGap = preset[1];
            f.subRow = preset[2];
        }
        return f;
    }

    /**
     * Fix 7: hand the finished 48x32 frame (recolored, ghosted,
     * color-corrected — the CPU stages upstream also runs at source
     * resolution) to the GL pipeline, in displayed orientation: the
     * passive feed's Y-flip (Stage 5) applied to the rows, play mode
     * identity (Fix 4). Row 0 of the upload is the picture's top row.
     */
    private void publishFrame(int[] frame) {
        for (int y = 0; y < VMU_HEIGHT; y++) {
            int srcRow = playMode ? y : (VMU_HEIGHT - 1 - y);
            System.arraycopy(frame, srcRow * VMU_WIDTH,
                    glUpload, y * VMU_WIDTH, VMU_WIDTH);
        }
        if (glRenderer != null) {
            glRenderer.setFx(fxSnapshot());
            glRenderer.setFrame(glUpload);
        }
        if (glView != null)
            glView.requestRender();
    }
}
