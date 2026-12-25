package com.flycast.emulator;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * XD VMU-3 Fix 7: the VMU picture's GPU pipeline, ported from GBA DS
 * (https://github.com/kyannon/gba-ds, GPL-3.0) instead of the Stage 5
 * CPU approximation Xue rejected ("you need to copy all of its
 * settings there. Shaders.").
 *
 * What is copied, and from where:
 * - The Scaling filter's upscaler programs: GBA DS src/upscale.c's
 *   harness (fullscreen quad, one FBO, per-pass textures at the pass's
 *   size, uniforms tex / texSize / outputSize plus the manifest's at
 *   their defaults, a program built the first time its filter is
 *   asked for, a filter whose program didn't build drawn as Sharp)
 *   and src/upscale_shaders.c's embedded packs — mGBA's hq2x, MMPX,
 *   xBR-lv2, xBR-lv3 and OmniScale GLSL, extracted byte for byte into
 *   assets/vmu_shaders/ (see gen-vmu-glshaders.py; verified against
 *   third_party/mgba-shaders plus embed_shaders.py's ES fixes), plus
 *   upscale.c's own Scale2x fragment shader (Scale4x = two passes).
 *   Programs are built the way upscale.c builds them: GBA DS's
 *   headers, GLSL ES 1.00 first, GLSL ES 3.00 (with mGBA's GL 3
 *   compatibility defines) when 1.00 refuses.
 * - The heavy filters' GPU gating: upscale.c's tooWeak / triedFine
 *   lists and gpu_class(); a heavy filter on a too-weak GPU is drawn
 *   as Sharp, as upstream.
 * - The final draw: src/ui.c draw_pixels()' rules — with an upscaler
 *   filter the picture is drawn alone (no pattern: "An upscaling
 *   filter turns every shader off"), sampled Linear unless it is
 *   already the destination's size (then Nearest); without one,
 *   Sharp samples Nearest and Smooth Linear, and the chosen pattern
 *   (src/ui.c pattern_at / pipe_grid / pipe_grid_fine, chosen as
 *   shader_mask() chooses) is multiplied in. Here the mask is
 *   evaluated per fragment at the destination's own resolution,
 *   which is exactly the values pipe_grid_fine / pipe_pattern
 *   precompute for non-whole-multiple sizes and pipe_grid's for
 *   whole ones; the one difference is under Stretch / Edge Stretch,
 *   where upstream builds the grid at an intermediate whole-multiple
 *   target and linear-scales it (a slight blur this port does not
 *   reproduce — the mask here stays crisp, glued to the picture).
 * - The scale modes: src/ui.c fit_rect_at() (integer = Pixel
 *   Perfect, fit = Full Width, zoom, stretch) and the Edge Stretch
 *   curve (curve_setup() + put_pic()'s 64-strip geometry: g(v) =
 *   A v - (A - 1) v^3, CURVE_MID_SHARE 0.54, A capped at 1.4).
 *
 * The stages upstream runs on the CPU stay on the CPU, in
 * VmuPresentation, with their Stage 5 ports (verified line by line
 * against ghost_frame() and cc_build()): LCD ghosting at the source's
 * 48x32, then color correction by its 5-bit LUT — the same table
 * upstream applies as it uploads the texture. The frame this class
 * receives is already ghosted, corrected and in displayed
 * orientation (row 0 = top); it is uploaded with row 0 at t = 0, the
 * layout SDL's textures and the packs' shaders are written for.
 */
public final class VmuGlRenderer implements GLSurfaceView.Renderer {

    private static final String TAG = "XD-VMU3";

    // Scaling filters, GBA DS src/config.h order (FILTER_*).
    static final int FILTER_SHARP = 0;
    static final int FILTER_SMOOTH = 1;
    static final int FILTER_SCALE2X = 2;
    static final int FILTER_SCALE4X = 3;
    static final int FILTER_HQ2X = 4;
    static final int FILTER_MMPX = 5;
    static final int FILTER_XBR_LV2 = 6;
    static final int FILTER_XBR_LV3 = 7;
    static final int FILTER_OMNISCALE = 8;

    // Patterns, GBA DS src/config.h order (SH_*).
    static final int SH_OFF = 0;
    static final int SH_GRID = 1;
    static final int SH_SCANLINES = 2;
    static final int SH_SOFT = 3;
    static final int SH_SUB_LIGHT = 4;
    static final int SH_SUB = 5;
    static final int SH_SUB_STRONG = 6;

    // Scale modes (fit_rect_at's mode strings).
    static final int SCALE_INTEGER = 0; // "integer"  Pixel Perfect
    static final int SCALE_FIT = 1;     // "fit"      Full Width
    static final int SCALE_ZOOM = 2;    // "zoom"
    static final int SCALE_STRETCH = 3; // "stretch"
    static final int SCALE_EDGES = 4;   // "edges"    Edge Stretch

    static final int SRC_W = 48;
    static final int SRC_H = 32;

    /** Settings snapshot, replaced atomically by VmuPresentation. */
    static final class Fx {
        int pattern = SH_GRID;
        int strength = 35;
        int filter = FILTER_SHARP;
        int scaleMode = SCALE_FIT;
        float subOther, subGap, subRow; // subpixel preset for `pattern`
    }

    // ---- GBA DS src/upscale.c, verbatim ----
    private static final String[] VS_HEADER = {
            "#version 100\n",
            "#version 300 es\n"
                    + "#define attribute in\n"
                    + "#define varying out\n",
    };
    private static final String[] FS_HEADER = {
            "#version 100\n"
                    + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
                    + "precision highp float;\n"
                    + "#else\n"
                    + "precision mediump float;\n"
                    + "#endif\n",
            "#version 300 es\n"
                    + "precision highp float;\n"
                    + "#define varying in\n"
                    + "#define texture2D texture\n"
                    + "out vec4 compat_FragColor;\n"
                    + "#define gl_FragColor compat_FragColor\n",
    };
    private static final String PLAIN_VS =
            "attribute vec4 position;\n"
                    + "varying vec2 texCoord;\n"
                    + "void main() {\n"
                    + "\tgl_Position = position;\n"
                    + "\ttexCoord = (position.st + vec2(1.0, 1.0)) * vec2(0.5, 0.5);\n"
                    + "}\n";
    private static final String SCALE2X_FS =
            "uniform sampler2D tex;\n"
                    + "uniform vec2 texSize;\n"
                    + "void main() {\n"
                    + "\tvec2 o = floor(gl_FragCoord.xy);\n"
                    + "\tvec2 s = floor(o * 0.5);\n"
                    + "\tvec2 q = o - 2.0 * s;\n"
                    + "\tvec2 d = 1.0 / texSize;\n"
                    + "\tvec2 c = (s + 0.5) * d;\n"
                    + "\tvec4 E = texture2D(tex, c);\n"
                    + "\tvec4 B = texture2D(tex, c - vec2(0.0, d.y));\n"
                    + "\tvec4 H = texture2D(tex, c + vec2(0.0, d.y));\n"
                    + "\tvec4 D = texture2D(tex, c - vec2(d.x, 0.0));\n"
                    + "\tvec4 F = texture2D(tex, c + vec2(d.x, 0.0));\n"
                    + "\tvec4 r = E;\n"
                    + "\tif (B != H && D != F) {\n"
                    + "\t\tif (q.y < 0.5) r = q.x < 0.5 ? (D == B ? D : E) : (B == F ? F : E);\n"
                    + "\t\telse r = q.x < 0.5 ? (D == H ? D : E) : (H == F ? F : E);\n"
                    + "\t}\n"
                    + "\tgl_FragColor = r;\n"
                    + "}\n";

    // Per filter (upscale.c's filters[] table): program kind, pass
    // scale, passes, heavy. Program kinds: -1 none, 0 Scale2x, 1..5
    // the packs in upscale_shaders.h's UP_PACK_* order.
    private static final int PROG_SCALE2X = 0;
    private static final int[] FILTER_PROG = {
            -1, -1, PROG_SCALE2X, PROG_SCALE2X, 1, 2, 3, 4, 5 };
    private static final int[] FILTER_PASS_SCALE = { 0, 0, 2, 2, 2, 2, 4, 4, 4 };
    private static final int[] FILTER_PASSES = { 0, 0, 1, 2, 1, 1, 1, 1, 1 };
    private static final boolean[] FILTER_HEAVY = {
            false, false, false, false, false, true, true, true, true };
    private static final String[] PACK_ASSET = {
            null, "hq2x", "mmpx", "xbr-lv2", "xbr-lv3", "omniscale" };
    private static final String[] PACK_NAME = {
            "Scale2x", "hq2x", "MMPX", "xBR-lv2", "xBR-lv3", "OmniScale" };
    // Manifest uniform defaults, from assets/vmu_shaders/packs.txt
    // (GBA DS src/upscale_shaders.c's *_uniforms arrays).
    // Indexed by program (0 = Scale2x, 1..5 = the packs).
    private static final String[][] PACK_UNIFORM_NAMES = {
            {}, {}, {},
            { "XBR_Y_WEIGHT", "XBR_EQ_THRESHOLD", "XBR_SCALE", "XBR_LV2_COEFFICIENT" },
            { "XBR_Y_WEIGHT", "XBR_EQ_THRESHOLD", "XBR_EQ_THRESHOLD2", "XBR_LV2_COEFFICIENT" },
            {} };
    private static final float[][] PACK_UNIFORM_VALUES = {
            {}, {}, {},
            { 48f, 25f, 4f, 2f },
            { 48f, 10f, 2f, 2f },
            {} };
    // upscale.c's GPU lists.
    private static final String[] TOO_WEAK = { "Mali-G52" };
    private static final String[] TRIED_FINE = { "Adreno (TM) 840", "Adreno 840" };

    // The final draw's shaders (this port's own; see the class doc).
    private static final String FINAL_VS =
            "attribute vec4 position;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "\tgl_Position = vec4(position.xy, 0.0, 1.0);\n"
                    + "\tvTex = position.zw;\n"
                    + "}\n";
    private static final String FINAL_FS =
            "uniform sampler2D tex;\n"
                    + "uniform vec2 srcSize;\n"
                    + "uniform vec2 dstSize;\n"
                    + "uniform int pattern;\n"
                    + "uniform float strength;\n"
                    + "uniform vec3 subPreset;\n" // other, gap, row
                    + "uniform float gridLine;\n"
                    + "uniform float gridSoft;\n"
                    + "varying vec2 vTex;\n"
                    + "\n"
                    + "float gapUpto(float t, float p, float g) {\n"
                    + "\tfloat n = floor(t / p);\n"
                    + "\tfloat r = t - n * p;\n"
                    + "\tfloat e = (1.0 - g) * p;\n"
                    + "\treturn n * g * p + (r > e ? r - e : 0.0);\n"
                    + "}\n"
                    + "\n"
                    + "vec3 patternAt(int sh, float u, float v, float k) {\n"
                    + "\tvec3 o = vec3(1.0);\n"
                    + "\tif (sh == 2) {\n" // SH_SCANLINES
                    + "\t\tif (v >= 0.75) o = vec3(1.0 - min(1.0, k * 1.4));\n"
                    + "\t} else if (sh == 3) {\n" // SH_SOFT
                    + "\t\tfloat d = 2.0 * max(abs(u - 0.5), abs(v - 0.5));\n"
                    + "\t\tfloat d2 = d * d;\n"
                    + "\t\to = vec3(1.0 - min(1.0, k * 1.3) * d2 * d2);\n"
                    + "\t} else if (sh >= 4) {\n" // SH_SUB_*
                    + "\t\tint col = int(u * 4.0);\n"
                    + "\t\tif (col >= 3) {\n"
                    + "\t\t\to = vec3(subPreset.y);\n"
                    + "\t\t} else {\n"
                    + "\t\t\to = vec3(subPreset.x);\n"
                    + "\t\t\tif (col == 0) o.r = 1.0;\n"
                    + "\t\t\telse if (col == 1) o.g = 1.0;\n"
                    + "\t\t\telse o.b = 1.0;\n"
                    + "\t\t}\n"
                    + "\t\tif (v >= 0.75) o *= subPreset.z;\n"
                    + "\t}\n"
                    + "\treturn o;\n"
                    + "}\n"
                    + "\n"
                    + "vec3 maskAt() {\n"
                    + "\tfloat k = strength / 100.0;\n"
                    + "\tvec2 cellPx = dstSize / srcSize;\n"
                    + "\tvec2 pos = vTex * dstSize;\n"
                    + "\tbool small = cellPx.x < 3.0 || cellPx.y < 3.0;\n"
                    + "\tif (pattern == 1 || (pattern == 3 && small)) {\n"
                    + "\t\t// the grid family: pipe_grid at a whole multiple,\n"
                    + "\t\t// pipe_grid_fine otherwise (shader_mask())\n"
                    + "\t\tfloat kx = floor(cellPx.x + 0.5);\n"
                    + "\t\tfloat ky = floor(cellPx.y + 0.5);\n"
                    + "\t\tbool whole = kx >= 1.0 && ky >= 1.0\n"
                    + "\t\t\t\t&& abs(cellPx.x - kx) < 0.001 && abs(cellPx.y - ky) < 0.001;\n"
                    + "\t\tif (whole) {\n"
                    + "\t\t\tvec2 cp = mod(floor(pos), vec2(kx, ky));\n"
                    + "\t\t\tfloat c = 1.0;\n"
                    + "\t\t\tif (cp.x == kx - 1.0 || cp.y == ky - 1.0) c = gridLine;\n"
                    + "\t\t\telse if (kx >= 5.0 && (cp.x == 0.0 || cp.y == 0.0)) c = gridSoft;\n"
                    + "\t\t\treturn vec3(c);\n"
                    + "\t\t}\n"
                    + "\t\tfloat px = floor(pos.x);\n"
                    + "\t\tfloat py = floor(pos.y);\n"
                    + "\t\tfloat cx = gapUpto(px + 1.0, cellPx.x, 0.25) - gapUpto(px, cellPx.x, 0.25);\n"
                    + "\t\tfloat cy = gapUpto(py + 1.0, cellPx.y, 0.25) - gapUpto(py, cellPx.y, 0.25);\n"
                    + "\t\tfloat cover = cx + cy - cx * cy;\n"
                    + "\t\tfloat c = floor(255.0 * (1.0 - k * cover) + 0.5) / 255.0;\n"
                    + "\t\treturn vec3(c);\n"
                    + "\t}\n"
                    + "\t// pipe_pattern: the average over 4 x 4 points in\n"
                    + "\t// the destination pixel; stripes averaged to\n"
                    + "\t// grey under 3 screen pixels a cell\n"
                    + "\tvec3 sum = vec3(0.0);\n"
                    + "\tfor (int sy = 0; sy < 4; sy++) {\n"
                    + "\t\tfor (int sx = 0; sx < 4; sx++) {\n"
                    + "\t\t\tvec2 f = (floor(pos) + (vec2(float(sx), float(sy)) + 0.5) / 4.0) / cellPx;\n"
                    + "\t\t\tsum += patternAt(pattern, fract(f.x), fract(f.y), k);\n"
                    + "\t\t}\n"
                    + "\t}\n"
                    + "\tvec3 avg = sum / 16.0;\n"
                    + "\tif (small) avg = vec3((avg.r + avg.g + avg.b) / 3.0);\n"
                    + "\treturn floor(255.0 * avg + 0.5) / 255.0;\n"
                    + "}\n"
                    + "\n"
                    + "void main() {\n"
                    + "\tvec4 c = texture2D(tex, vTex);\n"
                    + "\tif (pattern != 0) c.rgb *= maskAt();\n"
                    + "\tgl_FragColor = vec4(c.rgb, 1.0);\n"
                    + "}\n";

    private final Context context;
    private volatile Fx fx = new Fx();

    // Frame hand-off (UI thread writes, GL thread reads).
    private final Object frameLock = new Object();
    private final int[] pendingFrame = new int[SRC_W * SRC_H];
    private long pendingSeq;
    private long uploadedSeq = -1;

    private int surfaceW, surfaceH;
    private int srcTex;
    private final ByteBuffer srcBytes =
            ByteBuffer.allocateDirect(SRC_W * SRC_H * 4).order(ByteOrder.nativeOrder());

    private int quadVbo; // vec2 positions, fullscreen strip (upscale passes)
    private int fbo;
    private final int[] stepTex = new int[2];
    private final int[] stepW = new int[2];
    private final int[] stepH = new int[2];

    private static final class Prog {
        boolean tried, ok;
        int prog, locTexSize = -1, locOutputSize = -1;
    }

    private final Prog[] progs = new Prog[6]; // PROG_SCALE2X + 5 packs
    private int finalProg;
    private int finalLocTex, finalLocSrc, finalLocDst, finalLocPattern,
            finalLocStrength, finalLocSub, finalLocGridLine, finalLocGridSoft;
    private int gpuClass; // upscale.c gpu_class(): -1 too weak, 0 untried, 1 fine
    private final Map<String, String> packGlsl = new HashMap<>();

    public VmuGlRenderer(Context context) {
        this.context = context.getApplicationContext();
        for (int i = 0; i < progs.length; i++)
            progs[i] = new Prog();
    }

    /** New settings take effect on the next drawn frame. */
    public void setFx(Fx newFx) {
        fx = newFx;
    }

    /**
     * Publish a 48x32 frame in displayed orientation (row 0 = top),
     * already recolored, ghosted and color-corrected by
     * VmuPresentation's CPU stages.
     */
    public void setFrame(int[] argb48x32) {
        synchronized (frameLock) {
            System.arraycopy(argb48x32, 0, pendingFrame, 0, pendingFrame.length);
            pendingSeq++;
        }
    }

    // ---------------------------------------------------------------
    // GLSurfaceView.Renderer
    // ---------------------------------------------------------------

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        String gpu = GLES20.glGetString(GLES20.GL_RENDERER);
        gpuClass = gpuClass(gpu);
        Log.i(TAG, "VMU GL: renderer " + gpu + ", gpu class " + gpuClass);

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        srcTex = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SRC_W, SRC_H, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        uploadedSeq = -1;

        int[] buf = new int[1];
        GLES20.glGenBuffers(1, buf, 0);
        quadVbo = buf[0];
        FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        quad.put(new float[] { -1, -1, 1, -1, -1, 1, 1, 1 }).position(0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, quad, GLES20.GL_STATIC_DRAW);

        int[] fb = new int[1];
        GLES20.glGenFramebuffers(1, fb, 0);
        fbo = fb[0];
        for (int i = 0; i < stepTex.length; i++) {
            stepTex[i] = 0;
            stepW[i] = stepH[i] = 0;
        }
        for (Prog p : progs) {
            p.tried = false;
            p.ok = false;
            p.prog = 0;
        }
        finalProg = buildFinalProg();
        GLES20.glClearColor(0f, 0f, 0f, 1f);
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        surfaceW = width;
        surfaceH = height;
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, surfaceW, surfaceH);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (surfaceW <= 0 || surfaceH <= 0 || finalProg == 0)
            return;
        uploadFrameIfNeeded();

        Fx f = fx;
        int[] dst = fitRect(surfaceW, surfaceH, SRC_W, SRC_H, f.scaleMode);
        if (dst[2] <= 0 || dst[3] <= 0)
            return;

        int drawTex = srcTex;
        int drawW = SRC_W, drawH = SRC_H;
        boolean upscaled = false;
        if (FILTER_PROG[f.filter] >= 0) {
            int result = runUpscale(f.filter);
            if (result != 0) {
                drawTex = result;
                int factor = 1;
                for (int i = 0; i < FILTER_PASSES[f.filter]; i++)
                    factor *= FILTER_PASS_SCALE[f.filter];
                drawW = SRC_W * factor;
                drawH = SRC_H * factor;
                upscaled = true;
            }
        }

        // draw_pixels' sampling rules (see the class doc).
        int sampling;
        if (upscaled)
            sampling = (dst[2] == drawW && dst[3] == drawH)
                    ? GLES20.GL_NEAREST : GLES20.GL_LINEAR;
        else
            sampling = f.filter == FILTER_SMOOTH ? GLES20.GL_LINEAR : GLES20.GL_NEAREST;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, drawTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, sampling);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, sampling);

        GLES20.glUseProgram(finalProg);
        GLES20.glUniform1i(finalLocTex, 0);
        GLES20.glUniform2f(finalLocSrc, drawW, drawH);
        GLES20.glUniform2f(finalLocDst, dst[2], dst[3]);
        // An upscaling filter turns every shader off (GBA DS).
        GLES20.glUniform1i(finalLocPattern, upscaled ? SH_OFF : f.pattern);
        GLES20.glUniform1f(finalLocStrength, f.strength);
        GLES20.glUniform3f(finalLocSub, f.subOther, f.subGap, f.subRow);
        int line = 255 * (100 - f.strength) / 100;   // pipe_grid, C int math
        int soft = 255 * (100 - f.strength / 3) / 100;
        GLES20.glUniform1f(finalLocGridLine, line / 255f);
        GLES20.glUniform1f(finalLocGridSoft, soft / 255f);

        FloatBuffer verts = buildFinalVerts(dst, f.scaleMode);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 0, verts);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, verts.capacity() / 4);
        GLES20.glDisableVertexAttribArray(0);
    }

    // ---------------------------------------------------------------
    // Frame upload
    // ---------------------------------------------------------------

    private void uploadFrameIfNeeded() {
        long seq;
        synchronized (frameLock) {
            seq = pendingSeq;
            if (seq == uploadedSeq)
                return;
            srcBytes.position(0);
            for (int p : pendingFrame) {
                srcBytes.put((byte) ((p >>> 16) & 255));
                srcBytes.put((byte) ((p >>> 8) & 255));
                srcBytes.put((byte) (p & 255));
                srcBytes.put((byte) ((p >>> 24) & 255));
            }
            srcBytes.position(0);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, SRC_W, SRC_H,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, srcBytes);
        uploadedSeq = seq;
    }

    // ---------------------------------------------------------------
    // Scale modes: fit_rect_at() and the Edge Stretch curve
    // ---------------------------------------------------------------

    /** fit_rect_at(area, w, h, mode, align 0): x, y (from bottom), w, h. */
    private int[] fitRect(int areaW, int areaH, int w, int h, int mode) {
        if (mode == SCALE_STRETCH || mode == SCALE_EDGES)
            return new int[] { 0, 0, areaW, areaH };
        double s = Math.min((double) areaW / w, (double) areaH / h);
        if (mode == SCALE_INTEGER && s >= 1.0)
            s = (int) s;
        if (mode == SCALE_ZOOM)
            s = (double) areaH / h;
        int ow = (int) (w * s), oh = (int) (h * s);
        return new int[] { (areaW - ow) / 2, (areaH - oh) / 2, ow, oh };
    }

    private static final double CURVE_MID_SHARE = 0.54;
    private static final int CURVE_STEPS = 64;

    /** curve_setup(): 0 = no curve, 1 = across, 2 = down; A in [1]. */
    private double[] curveSetup(int areaW, int areaH, int w, int h) {
        int[] fit = fitRect(areaW, areaH, w, h, SCALE_FIT);
        int axis = 0;
        double avg = 1;
        if (fit[2] > 0 && fit[2] < areaW) {
            axis = 1;
            avg = (double) areaW / fit[2];
        } else if (fit[3] > 0 && fit[3] < areaH) {
            axis = 2;
            avg = (double) areaH / fit[3];
        }
        double a = Math.min(avg / (1 + CURVE_MID_SHARE * (avg - 1)), 1.4);
        if (a < 1.001)
            axis = 0;
        return new double[] { axis, a };
    }

    /**
     * The final draw's vertices: attribute vec4 (NDC x, NDC y, tex u,
     * tex v with v = 0 at the picture's top row). A plain quad, or
     * put_pic()'s 64-strip geometry when Edge Stretch curves.
     */
    private FloatBuffer buildFinalVerts(int[] dst, int scaleMode) {
        int axis = 0;
        double a = 1;
        if (scaleMode == SCALE_EDGES) {
            double[] curve = curveSetup(surfaceW, surfaceH, SRC_W, SRC_H);
            axis = (int) curve[0];
            a = curve[1];
        }
        float x0 = (float) (2.0 * dst[0] / surfaceW - 1.0);
        float x1 = (float) (2.0 * (dst[0] + dst[2]) / surfaceW - 1.0);
        // dst y is from the bottom: top edge NDC = 2*(y+h)/H - 1.
        float yTop = (float) (2.0 * (dst[1] + dst[3]) / surfaceH - 1.0);
        float yBot = (float) (2.0 * dst[1] / surfaceH - 1.0);
        FloatBuffer buf;
        if (axis == 0) {
            buf = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            buf.put(new float[] {
                    x0, yTop, 0, 0,
                    x1, yTop, 1, 0,
                    x0, yBot, 0, 1,
                    x1, yBot, 1, 1 });
        } else {
            buf = ByteBuffer.allocateDirect((CURVE_STEPS + 1) * 2 * 4 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            for (int i = 0; i <= CURVE_STEPS; i++) {
                double t = (double) i / CURVE_STEPS, v = 2 * t - 1;
                double u = (1 + a * v - (a - 1) * v * v * v) / 2;
                u = u < 0 ? 0 : u > 1 ? 1 : u;
                if (axis == 1) {
                    float x = (float) (x0 + t * (x1 - x0));
                    buf.put(new float[] { x, yTop, (float) u, 0 });
                    buf.put(new float[] { x, yBot, (float) u, 1 });
                } else {
                    // put_pic walks from the picture's top; this strip
                    // walks from the GL bottom, and u(1 - t) = 1 - u(t),
                    // so the same source row lands at the same place.
                    float y = (float) (yBot + t * (yTop - yBot));
                    buf.put(new float[] { x0, y, 0, (float) (1.0 - u) });
                    buf.put(new float[] { x1, y, 1, (float) (1.0 - u) });
                }
            }
        }
        buf.position(0);
        return buf;
    }

    // ---------------------------------------------------------------
    // The upscaler passes: upscale.c's harness
    // ---------------------------------------------------------------

    private int gpuClass(String gpu) {
        if (gpu == null || gpu.isEmpty())
            return 0;
        for (String s : TOO_WEAK)
            if (gpu.contains(s))
                return -1;
        for (String s : TRIED_FINE)
            if (gpu.contains(s))
                return 1;
        return 0;
    }

    private int upscaleFactor(int filter) {
        int f = 1;
        for (int i = 0; i < FILTER_PASSES[filter]; i++)
            f *= FILTER_PASS_SCALE[filter];
        return f;
    }

    /** upscale_filter_ready(): the filter runs here, or it doesn't. */
    private boolean filterReady(int filter) {
        if (FILTER_PROG[filter] < 0)
            return false;
        if (FILTER_HEAVY[filter] && gpuClass < 0) {
            Log.i(TAG, "upscale: " + PACK_NAME[FILTER_PROG[filter]]
                    + " too heavy on this GPU, drawn as Sharp");
            return false;
        }
        Prog p = progs[FILTER_PROG[filter]];
        if (!p.tried) {
            p.tried = true;
            p.ok = makeProg(FILTER_PROG[filter]);
        }
        return p.ok;
    }

    /** upscale_run(): the passes; returns the result texture or 0. */
    private int runUpscale(int filter) {
        if (!filterReady(filter))
            return 0;
        Prog pr = progs[FILTER_PROG[filter]];
        int scale = FILTER_PASS_SCALE[filter];
        int passes = FILTER_PASSES[filter];
        int sw = SRC_W, sh = SRC_H;
        for (int i = 0; i < passes; i++) {
            int ow = sw * scale, oh = sh * scale;
            int target = stepTexture(i, ow, oh);
            if (target == 0)
                return 0;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target, 0);
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                Log.i(TAG, "upscale: framebuffer incomplete, drawing without the filter");
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                return 0;
            }
            GLES20.glViewport(0, 0, ow, oh);
            GLES20.glUseProgram(pr.prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, i == 0 ? srcTex : stepTex[i - 1]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            if (pr.locTexSize >= 0)
                GLES20.glUniform2f(pr.locTexSize, sw, sh);
            if (pr.locOutputSize >= 0)
                GLES20.glUniform2f(pr.locOutputSize, ow, oh);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(0);
            sw = ow;
            sh = oh;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, surfaceW, surfaceH);
        return stepTex[passes - 1];
    }

    private int stepTexture(int i, int w, int h) {
        if (stepTex[i] != 0 && stepW[i] == w && stepH[i] == h)
            return stepTex[i];
        if (stepTex[i] != 0) {
            int[] t = { stepTex[i] };
            GLES20.glDeleteTextures(1, t, 0);
        }
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        stepTex[i] = t[0];
        stepW[i] = w;
        stepH[i] = h;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stepTex[i]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        return stepTex[i];
    }

    // ---------------------------------------------------------------
    // Program building: upscale.c's build_prog / make_prog
    // ---------------------------------------------------------------

    private int compile(int type, String header, String src, StringBuilder err) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, header + src);
        GLES20.glCompileShader(sh);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            err.append(type == GLES20.GL_VERTEX_SHADER ? "vertex" : "fragment")
                    .append(" shader: ").append(GLES20.glGetShaderInfoLog(sh));
            GLES20.glDeleteShader(sh);
            return 0;
        }
        return sh;
    }

    private int buildProg(int v, String vsSrc, String fsSrc, StringBuilder err) {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VS_HEADER[v], vsSrc, err);
        int fs = vs != 0 ? compile(GLES20.GL_FRAGMENT_SHADER, FS_HEADER[v], fsSrc, err) : 0;
        int prog = 0;
        if (vs != 0 && fs != 0) {
            prog = GLES20.glCreateProgram();
            GLES20.glAttachShader(prog, vs);
            GLES20.glAttachShader(prog, fs);
            GLES20.glBindAttribLocation(prog, 0, "position");
            GLES20.glLinkProgram(prog);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                err.append("link: ").append(GLES20.glGetProgramInfoLog(prog));
                GLES20.glDeleteProgram(prog);
                prog = 0;
            }
        }
        if (vs != 0)
            GLES20.glDeleteShader(vs);
        if (fs != 0)
            GLES20.glDeleteShader(fs);
        return prog;
    }

    private boolean makeProg(int progIdx) {
        Prog pr = progs[progIdx];
        String vsSrc = PLAIN_VS, fsSrc = SCALE2X_FS;
        if (progIdx != PROG_SCALE2X) {
            String asset = PACK_ASSET[progIdx];
            String vs = packGlsl.get(asset + ".vs");
            if (vs != null)
                vsSrc = vs;
            fsSrc = packGlsl.get(asset + ".fs");
            if (fsSrc == null) {
                Log.i(TAG, "upscale: " + PACK_NAME[progIdx] + " not available (no shader source)");
                return false;
            }
        }
        StringBuilder[] errs = { new StringBuilder(), new StringBuilder() };
        int v = 0;
        for (; v < 2 && pr.prog == 0; v++)
            pr.prog = buildProg(v, vsSrc, fsSrc, errs[v]);
        if (pr.prog == 0) {
            Log.i(TAG, "upscale: " + PACK_NAME[progIdx] + " not available (didn't build)\n"
                    + "  GLSL ES 1.00: " + errs[0] + "\n  GLSL ES 3.00: " + errs[1]);
            return false;
        }
        GLES20.glUseProgram(pr.prog);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pr.prog, "tex"), 0);
        pr.locTexSize = GLES20.glGetUniformLocation(pr.prog, "texSize");
        pr.locOutputSize = GLES20.glGetUniformLocation(pr.prog, "outputSize");
        if (progIdx == 3 || progIdx == 4) { // xBR-lv2 / xBR-lv3 uniforms
            String[] names = PACK_UNIFORM_NAMES[progIdx];
            float[] values = PACK_UNIFORM_VALUES[progIdx];
            for (int i = 0; i < names.length; i++) {
                int loc = GLES20.glGetUniformLocation(pr.prog, names[i]);
                if (loc >= 0)
                    GLES20.glUniform1f(loc, values[i]);
            }
        }
        Log.i(TAG, "upscale: " + PACK_NAME[progIdx] + " ready ("
                + (v - 1 == 0 ? "GLSL ES 1.00" : "GLSL ES 3.00") + ")");
        return true;
    }

    private int buildFinalProg() {
        StringBuilder err = new StringBuilder();
        int prog = buildProg(0, FINAL_VS, FINAL_FS, err);
        if (prog == 0) {
            Log.e(TAG, "VMU final shader didn't build: " + err);
            return 0;
        }
        finalLocTex = GLES20.glGetUniformLocation(prog, "tex");
        finalLocSrc = GLES20.glGetUniformLocation(prog, "srcSize");
        finalLocDst = GLES20.glGetUniformLocation(prog, "dstSize");
        finalLocPattern = GLES20.glGetUniformLocation(prog, "pattern");
        finalLocStrength = GLES20.glGetUniformLocation(prog, "strength");
        finalLocSub = GLES20.glGetUniformLocation(prog, "subPreset");
        finalLocGridLine = GLES20.glGetUniformLocation(prog, "gridLine");
        finalLocGridSoft = GLES20.glGetUniformLocation(prog, "gridSoft");
        return prog;
    }

    /** Load the packs' GLSL from assets (called before first use). */
    public void loadPackSources() {
        for (String asset : PACK_ASSET) {
            if (asset == null)
                continue;
            packGlsl.put(asset + ".fs", readAsset("vmu_shaders/" + asset + ".fs"));
            String vs = readAsset("vmu_shaders/" + asset + ".vs");
            if (vs != null)
                packGlsl.put(asset + ".vs", vs);
        }
    }

    private String readAsset(String path) {
        try {
            InputStream in = context.getAssets().open(path);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0)
                out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        }
    }
}
