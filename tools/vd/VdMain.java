package vd;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.lang.reflect.Method;

/**
 * Hosts a public virtual display as the shell user, matching the main display.
 *
 * This is a fork of MerlinShieh/vdisplay-android's single-file host with these changes:
 *  - the display size and density are read from the real main display instead of being the
 *    fixed 720x1280@320, which made the remote window a small letterboxed area;
 *  - it is compiled against the public SDK, so `createVirtualDisplay` is reached reflectively
 *    (it is a hidden API). Same runtime behaviour, buildable on a normal CI runner;
 *  - `--probe` validates the whole path (context, hidden-API access, display service) and
 *    exits, so the app can decide whether this host works before spending 15 s on it;
 *  - `--size=WxH@DPI` overrides the detected geometry.
 *
 * The jar must contain `classes.dex`: ART loads dex, not Java bytecode. A jar of `.class`
 * files starts and then aborts with `ClassNotFoundException: vd.VdMain`, which is what the
 * classpath looked like before d8 ran in the build.
 *
 * Usage: app_process -Djava.class.path=/data/local/tmp/vd.jar /system/bin vd.VdMain --serve
 * The state file (/data/local/tmp/vdisplay.state) carries `display=`, `pid=` and `size=`.
 */
public class VdMain {
    static final String BASE = "/data/local/tmp";
    static final String NAME = "minivd";
    static volatile int frames = 0;

    static int W = 720, H = 1280, DPI = 320;
    static boolean sizeForced = false;

    /**
     * A frame is only copied when the app asked for one: a full RGBA copy per frame is ~10 MB
     * for a 1080x2400 display and would run at the refresh rate for nothing. The app touches
     * `vdisplay.capture`; the reader thread notices, writes one PNG and clears the request.
     */
    static volatile boolean captureRequested = false;

    /** When the pending capture was requested, so a still screen can fall back to the cache. */
    static volatile long captureRequestedAt = 0L;

    /**
     * The newest frame, kept as raw RGBA (at most every [CACHE_INTERVAL_MS]).
     *
     * A still display produces no new frames, and a capture that waits for one therefore timed
     * out seconds after the window stopped drawing - the preview worked once and then said
     * "capture failed" forever. The cached frame is what the screen still shows, so it is a
     * correct answer for a capture request when nothing new arrives.
     */
    static volatile Frame lastFrame;
    static volatile long lastFrameAt = 0L;
    static final long CACHE_INTERVAL_MS = 400L;
    static final long STALE_CAPTURE_MS = 400L;

    public static void main(final String[] args) {
        boolean probe = contains(args, "--probe");

        relaxHiddenApi();

        if (parseSize(args)) {
            System.out.println("FORCED_SIZE " + W + "x" + H + "@" + DPI);
        }

        Context ctx = buildContext();

        if (probe) {
            probeDisplay(ctx);
            return;
        }

        final Context fctx = ctx;

        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    work(fctx, args);
                } catch (Throwable e) {
                    System.out.println("FATAL: " + e);
                    e.printStackTrace(System.out);
                }
            }
        });
        t.start();
        Looper.loop();
    }

    static boolean contains(String[] args, String value) {
        if (args == null) return false;

        for (String arg : args) {
            if (value.equals(arg)) return true;
        }

        return false;
    }

    /** `--size=1080x2400@440` - lets the app ask for a geometry when detection is wrong. */
    static boolean parseSize(String[] args) {
        if (args == null) return false;

        for (String arg : args) {
            if (arg == null || !arg.startsWith("--size=")) continue;

            try {
                String value = arg.substring("--size=".length());
                String[] parts = value.split("@");
                String[] geometry = parts[0].split("x");

                int width = Integer.parseInt(geometry[0].trim());
                int height = Integer.parseInt(geometry[1].trim());
                int dpi = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : DPI;

                if (width > 0 && height > 0 && dpi > 0) {
                    W = width;
                    H = height;
                    DPI = dpi;
                    sizeForced = true;

                    return true;
                }
            } catch (Throwable t) {
                System.out.println("SIZE_ARG_FAIL " + t);
            }
        }

        return false;
    }

    /**
     * Uses the shell's own package context so the display is attributed to `com.android.shell`
     * (the user the host runs as). Falling back to the system context keeps older builds
     * working, where the shell package cannot be resolved this way.
     */
    static Context buildContext() {
        Context ctx = null;

        try {
            Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
            try {
                ctx = sys.createPackageContext("com.android.shell",
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                System.out.println("SHELL_CTX_OK " + ctx.getPackageName());
            } catch (Throwable e) {
                System.out.println("SHELL_CTX_FAIL " + e);
                ctx = sys;
            }
        } catch (Throwable t) {
            System.out.println("CTX_FAIL " + t);
            t.printStackTrace(System.out);
        }

        return ctx;
    }

    /**
     * Hidden-API enforcement: as the shell user this usually fails (the exemption list is
     * reserved for debuggable apps), but when it works `createVirtualDisplay` is reachable
     * without any wrapper at all.
     */
    static void relaxHiddenApi() {
        try {
            Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
            Object runtime = vmRuntime.getMethod("getRuntime").invoke(null);
            vmRuntime.getMethod("setHiddenApiExemptions", String[].class)
                    .invoke(runtime, (Object) new String[]{"L"});
            System.out.println("HIDDEN_API_EXEMPT_OK");
        } catch (Throwable t) {
            System.out.println("HIDDEN_API_EXEMPT_FAIL " + t);
        }
    }

    /** Validates everything except actually creating a display, then exits with 0. */
    static void probeDisplay(Context ctx) {
        if (ctx == null) {
            System.out.println("PROBE_FAIL no-context");
            System.out.println("PROBE_DONE");

            return;
        }

        try {
            Object service = ctx.getSystemService(Context.DISPLAY_SERVICE);
            System.out.println("PROBE_DISPLAY_SERVICE " + (service != null));

            Method method = DisplayManager.class.getMethod(
                    "createVirtualDisplay",
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    Surface.class,
                    int.class,
                    VirtualDisplay.Callback.class,
                    Handler.class
            );

            System.out.println("PROBE_METHOD " + (method != null));
            System.out.println("PROBE_OK");
        } catch (Throwable t) {
            System.out.println("PROBE_FAIL " + t);
        }

        System.out.println("PROBE_DONE");
    }

    /** Reads the main display's real size and density; keeps the defaults if it fails. */
    static void readMainDisplay(Context ctx) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);

            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                W = metrics.widthPixels;
                H = metrics.heightPixels;
                DPI = metrics.densityDpi > 0 ? metrics.densityDpi : DPI;
            }

            System.out.println("MAIN_DISPLAY " + W + "x" + H + "@" + DPI);
        } catch (Throwable t) {
            System.out.println("METRICS_FAIL " + t + ", using " + W + "x" + H + "@" + DPI);
        }
    }

    /** createVirtualDisplay is @hide: only reachable reflectively from a public-SDK build. */
    static VirtualDisplay createDisplay(DisplayManager dm, ImageReader reader) throws Exception {
        Method method = DisplayManager.class.getMethod(
                "createVirtualDisplay",
                String.class,
                int.class,
                int.class,
                int.class,
                Surface.class,
                int.class,
                VirtualDisplay.Callback.class,
                Handler.class
        );

        return (VirtualDisplay) method.invoke(
                dm,
                NAME,
                W,
                H,
                DPI,
                reader.getSurface(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                null,
                null
        );
    }

    /** Encodes the given RGBA buffer to PNG. */
    static void writePng(int width, int height, int rowStride, int pixelStride, ByteBuffer buffer) {
        FileOutputStream out = null;

        try {
            int rowPadding = rowStride - pixelStride * width;

            // copyPixelsFromBuffer is row-major and ignores row padding, so the bitmap is
            // created wide enough to absorb the padding and then cropped
            Bitmap padded = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
            );
            padded.copyPixelsFromBuffer(buffer);

            Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);

            out = new FileOutputStream(BASE + "/vdisplay-preview.png");
            cropped.compress(Bitmap.CompressFormat.PNG, 100, out);
            out.flush();

            System.out.println("CAPTURE_OK " + width + "x" + height);
        } catch (Throwable t) {
            System.out.println("CAPTURE_FAIL " + t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Encodes the newest frame to PNG. Called on the reader thread, so it closes nothing. */
    static void savePng(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            buffer.position(0);

            writePng(image.getWidth(), image.getHeight(), plane.getRowStride(), plane.getPixelStride(), buffer);
        } catch (Throwable t) {
            System.out.println("CAPTURE_FAIL " + t);
        }
    }

    /** One immutable captured frame: replaced as a whole, so a reader never mixes two frames. */
    static final class Frame {
        final byte[] pixels;
        final int width, height, rowStride, pixelStride;

        Frame(byte[] pixels, int width, int height, int rowStride, int pixelStride) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.rowStride = rowStride;
            this.pixelStride = pixelStride;
        }
    }

    /** Copies the frame so a later capture still has something to encode. Called on the reader
     *  thread at most every [CACHE_INTERVAL_MS] - a full RGBA copy per frame would be tens of
     *  megabytes per second for a preview nobody is watching. */
    static void cacheFrame(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            buffer.position(0);

            byte[] copy = new byte[buffer.remaining()];
            buffer.get(copy);

            lastFrame = new Frame(
                    copy,
                    image.getWidth(),
                    image.getHeight(),
                    plane.getRowStride(),
                    plane.getPixelStride()
            );
            lastFrameAt = SystemClock.uptimeMillis();
        } catch (Throwable t) {
            System.out.println("CACHE_FAIL " + t);
        }
    }

    /** Writes the cached frame when no new one arrived (the display is not drawing). */
    static boolean writePngFromCache() {
        Frame frame = lastFrame;

        if (frame == null) return false;

        writePng(
                frame.width,
                frame.height,
                frame.rowStride,
                frame.pixelStride,
                ByteBuffer.wrap(frame.pixels)
        );

        return true;
    }

    static void work(Context ctx, String[] args) throws Exception {
        if (ctx == null) return;

        if (!sizeForced) {
            readMainDisplay(ctx);
        }

        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        ImageReader reader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
        HandlerThread ht = new HandlerThread("img");
        ht.start();
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader r) {
                Image img = null;
                boolean wantCapture = captureRequested;
                try {
                    img = r.acquireLatestImage();
                    if (img != null) {
                        frames++;
                        if (wantCapture) {
                            savePng(img);
                            cacheFrame(img);
                        } else if (SystemClock.uptimeMillis() - lastFrameAt >= CACHE_INTERVAL_MS) {
                            cacheFrame(img);
                        }
                    }
                } catch (Throwable e) {
                    if (wantCapture) System.out.println("CAPTURE_FAIL " + e);
                } finally {
                    if (img != null) img.close();
                    if (wantCapture) captureRequested = false;
                }
            }
        }, new Handler(ht.getLooper()));

        VirtualDisplay vd = createDisplay(dm, reader);
        int id = vd.getDisplay().getDisplayId();
        System.out.println("VD_CREATED id=" + id);

        boolean serve = contains(args, "--serve");

        if (serve) {
            FileWriter fw = new FileWriter(BASE + "/vdisplay.state");
            fw.write("display=" + id + "\n");
            fw.write("pid=" + android.os.Process.myPid() + "\n");
            fw.write("size=" + W + "x" + H + "@" + DPI + "\n");
            fw.close();
            System.out.println("VD_READY display=" + id + " size=" + W + "x" + H + "@" + DPI);

            File stop = new File(BASE + "/vdisplay.stop");
            File capture = new File(BASE + "/vdisplay.capture");
            while (!stop.exists()) {
                if (!captureRequested && capture.exists()) {
                    capture.delete();
                    captureRequestedAt = SystemClock.uptimeMillis();
                    captureRequested = true;
                } else if (captureRequested
                        && SystemClock.uptimeMillis() - captureRequestedAt > STALE_CAPTURE_MS) {
                    // Nothing is drawing: encode the last frame instead of waiting for a new
                    // one that will never come
                    if (writePngFromCache()) {
                        captureRequested = false;
                    }
                }

                Thread.sleep(150);
            }

            stop.delete();
            vd.release();

            File st = new File(BASE + "/vdisplay.state");
            st.delete();
            System.out.println("VD_STOPPED");
            return;
        }

        // `vd.VdMain com.example/com.example.MainActivity`: launch that component on the display
        for (String arg : args) {
            if (arg == null || !arg.contains("/")) continue;

            String[] component = arg.split("/");
            Intent i = new Intent(Intent.ACTION_MAIN).setClassName(component[0], component[1])
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Bundle b = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle();
            try {
                ctx.startActivity(i, b);
                System.out.println("LAUNCH_OK " + component[0] + "/" + component[1]);
            } catch (Throwable e) {
                System.out.println("LAUNCH_FAIL " + e);
            }

            break;
        }

        for (int s = 0; s < 300; s++) {
            Thread.sleep(1000);
            if (s % 15 == 0) System.out.println("ALIVE t=" + s + " frames=" + frames);
        }

        vd.release();
        System.out.println("DONE");
    }
}
