package vd;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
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
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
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
    static final java.util.concurrent.atomic.AtomicInteger frames =
            new java.util.concurrent.atomic.AtomicInteger();

    static int W = 720, H = 1280, DPI = 320;
    static boolean sizeForced = false;

    /**
     * A frame is only copied when the app asked for one: a full RGBA copy per frame is ~10 MB
     * for a 1080x2400 display and would run at the refresh rate for nothing. The app touches
     * `vdisplay.capture`; the reader thread notices, writes one JPEG and clears the request.
     */
    /**
     * Number of unsatisfied capture requests. A plain boolean lost a newer request when an
     * older onImageAvailable callback finished saving and cleared the flag for the new one,
     * causing the app's capture script to time out and blame the host.
     */
    static final java.util.concurrent.atomic.AtomicInteger captureRequests =
            new java.util.concurrent.atomic.AtomicInteger(0);

    static boolean captureRequested() {
        return captureRequests.get() > 0;
    }

    static void clearCaptureRequests() {
        captureRequests.set(0);
    }

    /** When the pending capture was requested, so a still screen can fall back to the cache. */
    static volatile long captureRequestedAt = 0L;

    /**
     * What a capture request asked for: the maximum width of the JPEG. The app writes the
     * number into `vdisplay.capture`; empty means [DEFAULT_PREVIEW_WIDTH].
     *
     * The capture used to be returned to the app as a base64 string through the Shizuku binder
     * reply. A 1272x2800 PNG of a text-filled screen is several megabytes, which exceeds the
     * 1 MB binder transaction limit, so the very first frame (a blank screen, a tiny PNG)
     * worked and every later capture failed forever. The host now writes a bounded JPEG to a
     * file and the app streams that file over a pipe, which has no size limit.
     */
    static volatile int captureWidth = 0;

    static final String PREVIEW_FILE = BASE + "/vdisplay-preview.jpg";
    static final String PREVIEW_TMP = BASE + "/vdisplay-preview.jpg.tmp";
    static final int DEFAULT_PREVIEW_WIDTH = 720;
    static final int JPEG_QUALITY = 82;

    /** Serialises the file write: the reader thread and the serve loop can both encode. */
    static final Object WRITE_LOCK = new Object();

    /**
     * Reusable scratch surfaces for the capture pipeline.
     *
     * A 1272x2800 display needs a ~14 MB ARGB bitmap to decode one frame into; allocating and
     * recycling that per capture was ~70 MB/s of garbage at a live preview's ~5 fps. Each
     * pipeline stage owns its own Scratch and redraws into the same bitmaps while the geometry
     * keeps matching.
     */
    static final class Scratch {
        Bitmap padded;
        int paddedW = -1, paddedH = -1;
        Bitmap cropped;
        int croppedW = -1, croppedH = -1;
        Bitmap scaled;
        int scaledW = -1, scaledH = -1;
        // Separate canvases per destination bitmap: one shared canvas was bound to whichever
        // bitmap was created last, so a steady-state call drew the crop into the scaled bitmap
        Canvas croppedCanvas;
        Canvas scaledCanvas;
        final Rect dst = new Rect();
        // Per-scratch Paint: the stream thread and the capture callback both draw concurrently
        final Paint scalePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    }

    static final Scratch CAPTURE_SCRATCH = new Scratch();

    /** ImageReader.acquireLatestImage is not safe from two threads at once. */
    static final Object ACQUIRE_LOCK = new Object();

    static Image acquire(ImageReader r) {
        synchronized (ACQUIRE_LOCK) {
            return r.acquireLatestImage();
        }
    }

    /**
     * Scratch for the cached-frame encoder. Its target width (the stream width, 480) differs
     * from one-shot captures (720), so sharing CAPTURE_SCRATCH made the two paths recycle and
     * re-create a multi-megabyte bitmap every time they alternated.
     */
    static final Scratch CACHE_SCRATCH = new Scratch();

    /**
     * Two-stage stream pipeline: the scaler thread decodes+scales the newest frame into one of
     * two Scratch slots while the encoder thread compresses the previous one to JPEG and writes
     * it to the FIFO, so scale and JPEG encode of consecutive frames overlap. With only two
     * slots a slow encoder simply drops frames instead of building a backlog.
     */
    static final class StreamJob {
        final Scratch scratch = new Scratch();
        volatile Bitmap out;
    }

    static final java.util.concurrent.ArrayBlockingQueue<StreamJob> STREAM_FREE =
            new java.util.concurrent.ArrayBlockingQueue<StreamJob>(2);
    static final java.util.concurrent.ArrayBlockingQueue<StreamJob> STREAM_READY =
            new java.util.concurrent.ArrayBlockingQueue<StreamJob>(1);
    static final ByteArrayOutputStream STREAM_JPEG_BUFFER = new ByteArrayOutputStream(256 * 1024);
    static boolean streamPipelineStarted = false;

    /**
     * Live frame streaming: when `/data/local/tmp/vdisplay.stream` exists the host encodes
     * every frame it gets straight into a FIFO that a single long-lived `cat` on the app side
     * reads, prefixed by a 4-byte big-endian length. This removes the per-frame shell spawn
     * (request file + poll + cat) that capped the old preview at a few frames per second.
     */
    static final String STREAM_FILE = BASE + "/vdisplay.stream";
    static final String FIFO_FILE = BASE + "/vdisplay.fifo";
    static final int STREAM_DEFAULT_WIDTH = 480;
    static final int STREAM_JPEG_QUALITY = 75;

    static volatile boolean streamingRequested = false;
    static volatile int streamWidth = 0;
    static volatile OutputStream fifoOut = null;
    static volatile boolean fifoOpening = false;
    static volatile OutputStream pendingFifo = null;

    /** Serialises reading, publishing and closing of [fifoOut] and [pendingFifo]. */
    static final Object FIFO_LOCK = new Object();

    /** Smallest interval between two scaler enqueues (target ~15 fps for the live preview). */
    static final long STREAM_MIN_FRAME_INTERVAL_MS = 66L;
    /** Short sleep when the scaler drops a frame because of back-pressure. */
    static final long STREAM_BACKOFF_SLEEP_MS = 8L;
    static volatile long lastStreamEnqueuedAt = 0L;

    /**
     * The FIFO write runs on its own thread and the encoder only hands it the newest JPEG.
     *
     * Writing a frame straight from the encoder blocked forever when the reader (a frozen app,
     * or a `cat` whose pipe filled) stopped draining the FIFO: the pipe holds ~64 KB, a JPEG
     * is tens of KB to a few MB, so `out.write` parked the encoder thread, both StreamJob
     * slots stayed taken, the scaler stopped acquiring images and the ImageReader's 3 buffers
     * filled up - the virtual display froze for good. Now a full pipe only wedges the writer
     * thread; the scaler notices the stall, drops the FIFO and keeps draining frames.
     */
    static final Object FIFO_WRITE_LOCK = new Object();
    static volatile byte[] pendingFifoJpeg = null;
    static volatile long fifoWriteStartedAt = 0L;
    /**
     * Generation of the FIFO writer thread that is currently running, or -1 when none is.
     *
     * A writer thread can die without going through closeFifo(): an OutOfMemoryError while the
     * grow-only frame buffer is allocated (that allocation was outside the try/catch), or any
     * Error escaping the loop. The encoder kept publishing to pendingFifoJpeg because fifoOut
     * was still set, and the scaler's back-pressure gate (pendingFifoJpeg != null) then stayed
     * true forever - no frame was ever enqueued again and fifoWriteStalled() (which needs a
     * non-zero fifoWriteStartedAt) could not see it. The stream showed exactly one frame and
     * froze until the marker was removed (activity stopped) and the FIFO torn down.
     *
     * streamLoop() now also drops the FIFO when a frame is pending and the live generation has
     * no running writer, so a dead writer can only cost one reconnect.
     */
    static volatile int fifoWriterRunningGen = -1;
    static final java.util.concurrent.atomic.AtomicInteger fifoWriterGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    static final long FIFO_STALL_MS = 2_000L;
    /** Total budget for writing one 4+len framed JPEG before closing the FIFO and resyncing. */
    static final long FIFO_WRITE_TIMEOUT_MS = 1_800L;
    static final ByteArrayOutputStream JPEG_BUFFER = new ByteArrayOutputStream(256 * 1024);
    static final int MAX_STREAM_FRAME_BYTES = 4 * 1024 * 1024;

    /** Last frame pushed on the stream: replayed as a heartbeat while the screen is static. */
    static volatile byte[] lastStreamJpeg = null;
    /** Width in pixels of lastStreamJpeg, so heartbeats never replay a frame of another geometry. */
    static volatile int lastStreamJpegWidth = 0;
    static volatile long lastStreamPushAt = 0L;
    static final long STREAM_HEARTBEAT_MS = 700L;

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

    /**
     * Cache refresh interval while the live stream owns frame acquisition.
     *
     * The stream scaler runs at display rate, and a cacheFrame copies the whole RGBA frame; at
     * 400 ms that was tens of MB/s of memory bandwidth for a cache only one-shot captures read.
     */
    static final long STREAM_CACHE_INTERVAL_MS = 1000L;
    static final long STALE_CAPTURE_MS = 250L;

    /**
     * Guards the cached frame's pixel buffer.
     *
     * The cache used to allocate a fresh array (14 MB for a 1272x2800 display) on every cache
     * tick, i.e. tens of MB/s of garbage while the screen was drawing. The pixels now live in a
     * single grow-only buffer: [cacheFrame] copies into it and publishes a new [Frame] under
     * this lock, and the two readers (encodeFromCache / writeJpegFromCache) decode under the
     * same lock, so a reader can never see a half-overwritten frame.
     */
    static final Object FRAME_LOCK = new Object();
    static byte[] cachedPixels = null;

    /**
     * Encoder-side copies of the cached frame, guarded by FRAME_LOCK.
     *
     * Decoding + JPEG compression used to run while holding FRAME_LOCK (the cached buffer is
     * reused, so it could not be overwritten mid-decode), which parked the ImageReader callback
     * thread - the other user of that lock - for 100-300 ms on every capture. The frame is now
     * copied into one of these two reusable buffers under the lock and encoded outside it.
     */
    static byte[] cacheCaptureCopy = null;
    static byte[] cacheEncodeCopy = null;

    /** Failed cached-capture attempts before the pending capture is given up. */
    static int cacheCaptureFailures = 0;
    static final int MAX_CACHE_CAPTURE_FAILURES = 3;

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
                } finally {
                    // The main thread is parked in Looper.loop() below and never returns.
                    // Without this exit the process outlived its display: `pgrep` kept finding
                    // a host that had already released everything, so the app's stop sequence
                    // waited out its whole timeout and the next start could leave a ghost
                    // process behind. The exit was originally only in the catch branch: a
                    // *normal* end of work() (the 300 s non-serve session ran out, the serve
                    // loop saw vdisplay.stop) returned from run() while the main thread sat in
                    // Looper.loop() forever - the released display left behind a live process
                    // holding the shell session, exactly the ghost this was meant to prevent.
                    System.out.flush();
                    System.exit(0);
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

                // Same bounds as the app-side sanitizeSize: a huge geometry used to make
                // ImageReader.newInstance fail and kill the host before it reported a display
                boolean sane = width >= 240 && height >= 240 && width <= 4096 && height <= 4096
                        && (long) width * height <= 4096L * 2160L && dpi >= 120 && dpi <= 640;

                if (sane) {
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

    /**
     * Decodes an RGBA frame into a reused bitmap scaled to no wider than [maxWidth].
     * Caller must hold [WRITE_LOCK] when [sc] is one of the shared scratches
     * ([CAPTURE_SCRATCH] / [CACHE_SCRATCH]); the stream pipeline passes a per-StreamJob scratch
     * that no other thread touches, so it deliberately runs without [WRITE_LOCK]. The returned
     * bitmap is owned by the host and must not be recycled by the caller.
     */
    static Bitmap decodeInto(Scratch sc, int width, int height, int rowStride, int pixelStride,
                             ByteBuffer buffer, int maxWidth) {
        if (width <= 0 || height <= 0 || pixelStride <= 0 || rowStride < pixelStride * width) {
            // A hostile/broken HAL plane used to throw / by zero here and surface as a generic
            // CAPTURE_FAIL, which also counts towards marking a healthy host dead
            System.out.println("CAPTURE_FAIL bad-plane w=" + width + " h=" + height
                    + " rs=" + rowStride + " ps=" + pixelStride);
            return null;
        }

        int requestedWidth = maxWidth > 0 ? maxWidth : DEFAULT_PREVIEW_WIDTH;
        int targetWidth = Math.min(requestedWidth, width);

        int rowPadding = rowStride - pixelStride * width;
        int paddedWidth = width + rowPadding / pixelStride;

        // copyPixelsFromBuffer needs paddedWidth * height * 4 bytes; a plane whose last row is
        // not padded returned a smaller buffer, the call threw RuntimeException inside the
        // stream loop and one malformed frame tore down the whole live stream (closeFifo)
        buffer.position(0);
        long needed = (long) paddedWidth * height * 4L;
        if ((long) buffer.remaining() < needed) {
            System.out.println("CAPTURE_FAIL short-plane w=" + width + " h=" + height
                    + " rs=" + rowStride + " ps=" + pixelStride
                    + " have=" + buffer.remaining() + " need=" + needed);
            return null;
        }

        // copyPixelsFromBuffer is row-major and ignores row padding, so the bitmap is
        // created wide enough to absorb the padding and then cropped
        if (sc.padded == null || sc.paddedW != paddedWidth || sc.paddedH != height) {
            if (sc.padded != null) sc.padded.recycle();
            sc.padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
            sc.paddedW = paddedWidth;
            sc.paddedH = height;
        }

        Bitmap padded = sc.padded;
        padded.copyPixelsFromBuffer(buffer);

        Bitmap cropped;
        if (paddedWidth == width) {
            cropped = padded;
        } else {
            if (sc.cropped == null || sc.croppedW != width || sc.croppedH != height) {
                if (sc.cropped != null) sc.cropped.recycle();
                sc.cropped = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                sc.croppedW = width;
                sc.croppedH = height;
                sc.croppedCanvas = null;
            }

            if (sc.croppedCanvas == null) sc.croppedCanvas = new Canvas(sc.cropped);
            sc.croppedCanvas.drawBitmap(padded, 0, 0, null);
            cropped = sc.cropped;
        }

        Bitmap out;
        if (targetWidth < width) {
            int targetHeight = Math.max(1, (int) ((long) height * targetWidth / width));

            if (sc.scaled == null || sc.scaledW != targetWidth || sc.scaledH != targetHeight) {
                if (sc.scaled != null) sc.scaled.recycle();
                sc.scaled = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
                sc.scaledW = targetWidth;
                sc.scaledH = targetHeight;
                sc.scaledCanvas = null;
            }

            if (sc.scaledCanvas == null) sc.scaledCanvas = new Canvas(sc.scaled);
            sc.dst.set(0, 0, targetWidth, targetHeight);
            sc.scaledCanvas.drawBitmap(cropped, null, sc.dst, sc.scalePaint);
            out = sc.scaled;
        } else {
            out = cropped;
        }

        return out;
    }

    /**
     * Encodes the RGBA buffer to a JPEG no wider than [maxWidth] and replaces the preview file
     * atomically (write a temp file, then rename), so the app never reads a half-written frame.
     */
    static boolean writeJpeg(int width, int height, int rowStride, int pixelStride,
                             ByteBuffer buffer, int maxWidth) {
        try {
            synchronized (WRITE_LOCK) {
                Bitmap out = decodeInto(CAPTURE_SCRATCH, width, height, rowStride, pixelStride, buffer, maxWidth);
                if (out == null) return false;

                File tmp = new File(PREVIEW_TMP);
                boolean compressed;
                FileOutputStream fos = new FileOutputStream(tmp);
                try {
                    compressed = out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos);
                    fos.flush();
                } finally {
                    fos.close();
                }

                File dst = new File(PREVIEW_FILE);
                // A failed compress must not delete the previous good frame: the app would read
                // nothing at all instead of the last picture it already had. Only a real rename
                // problem falls through to the delete-and-retry below.
                if (!compressed) {
                    tmp.delete();
                    System.out.println("CAPTURE_FAIL encode");
                    return false;
                }

                if (!tmp.renameTo(dst)) {
                    // renameTo is a no-op when dst exists on some runtimes: move the previous
                    // good frame aside first so it can be restored when the replacement fails.
                    // Deleting dst up front lost the last frame whenever the second rename
                    // failed - the app then read "no image" and eventually marked a healthy host
                    // as dead.
                    File backup = new File(PREVIEW_FILE + ".bak");
                    backup.delete();
                    boolean parked = dst.exists() && dst.renameTo(backup);

                    if (!tmp.renameTo(dst)) {
                        if (parked) backup.renameTo(dst);
                        tmp.delete();
                        System.out.println("CAPTURE_FAIL write");
                        return false;
                    }

                    if (parked) backup.delete();
                }

                System.out.println("CAPTURE_OK " + out.getWidth() + "x" + out.getHeight()
                        + " " + dst.length());
                return true;
            }
        } catch (Throwable t) {
            System.out.println("CAPTURE_FAIL " + t);
            return false;
        }
    }

    /** Host streaming setup: make sure the FIFO exists before any reader opens it. */
    static void prepareFifo() {
        try {
            File fifo = new File(FIFO_FILE);
            if (!fifo.exists()) {
                Process p = null;
                try {
                    p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "mkfifo " + FIFO_FILE});
                    p.waitFor();
                } finally {
                    // The three pipes of the mkfifo child leaked one fd triple per host start
                    if (p != null) {
                        try { p.getInputStream().close(); } catch (Throwable ignored) { }
                        try { p.getOutputStream().close(); } catch (Throwable ignored) { }
                        try { p.getErrorStream().close(); } catch (Throwable ignored) { }
                        try { p.destroy(); } catch (Throwable ignored) { }
                    }
                }
            }
            System.out.println("FIFO_READY " + fifo.exists());
        } catch (Throwable t) {
            System.out.println("FIFO_FAIL " + t);
        }
    }

    /**
     * OutputStream over a raw fd opened with O_NONBLOCK; owns the fd.
     *
     * Os.write on a non-blocking FIFO can accept only part of a buffer. The old single-call
     * write dropped the rest of the JPEG, leaving the reader with a 4-byte length prefix and a
     * truncated body - every subsequent frame was then permanently misaligned. Writing in a
     * loop until every byte is accepted keeps the wire protocol intact; EAGAIN/EWOULDBLOCK/
     * EINTR only sleep this writer thread (back-pressure, not a broken connection).
     */
    static final class FdOutputStream extends OutputStream {
        private final FileDescriptor fd;
        private volatile boolean closed = false;
        /**
         * Guards the descriptor against close() racing an in-flight Os.write(). Closing the fd
         * from another thread while a writer thread was between its `closed` check and the
         * write syscall let the kernel reuse the descriptor number for the next Os.open of the
         * FIFO, and the stale writer then wrote half a frame into the NEW FIFO: the reader saw
         * a desynchronised length prefix and fell back to slow polling. Os.write is on a
         * non-blocking fd so it returns immediately; holding this lock across it is cheap.
         */
        private final Object fdLock = new Object();

        /** Makes close() idempotent without taking the stream monitor the writer used to hold. */
        private final java.util.concurrent.atomic.AtomicBoolean closeOnce =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        FdOutputStream(FileDescriptor fd) {
            this.fd = fd;
        }

        boolean isClosed() {
            return closed;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            writeWithDeadline(b, off, len, 0L);
        }

        /** Writes all [len] bytes, retrying transient errno until [deadlineMs] (0 = no deadline). */
        void writeWithDeadline(byte[] b, int off, int len, long deadlineMs) throws IOException {
            if (b == null) throw new NullPointerException("b");
            if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();

            int end = off + len;
            while (off < end) {
                if (closed) throw new IOException("fifo fd closed");
                if (deadlineMs != 0L && SystemClock.uptimeMillis() >= deadlineMs) {
                    throw new IOException("fifo write timed out");
                }

                try {
                    int n = 0;
                    synchronized (fdLock) {
                        if (closed) throw new IOException("fifo fd closed");
                        n = Os.write(fd, b, off, end - off);
                    }
                    if (n <= 0) {
                        // No progress: never spin on a full pipe
                        sleepBackoff();
                        continue;
                    }
                    off += n;
                } catch (ErrnoException e) {
                    int errno = e.errno;
                    if (errno == OsConstants.EAGAIN
                            || errno == OsConstants.EINTR) {
                        if (deadlineMs != 0L && SystemClock.uptimeMillis() >= deadlineMs) {
                            throw new IOException("fifo write timed out (errno=" + errno + ")", e);
                        }
                        sleepBackoff();
                        continue;
                    }
                    // EPIPE and friends mean the reader is gone: propagate so the writer closes
                    // this FIFO and lets the next reader resynchronise.
                    throw new IOException("Os.write failed: " + e, e);
                }
            }
        }

        private static void sleepBackoff() throws IOException {
            try {
                Thread.sleep(3);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("fifo write interrupted", e);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            // No `synchronized (this)`: callers closing a FIFO waited on the stream monitor that
            // the writer thread used to hold for up to FIFO_WRITE_TIMEOUT_MS while retrying a
            // full pipe - which froze the display pipeline for that long. Only the descriptor
            // needs guarding (fdLock, held across Os.write and Os.close).
            if (!closeOnce.compareAndSet(false, true)) return;
            closed = true;
            // Waits for an in-flight Os.write (which re-checks `closed` under the lock) before
            // the descriptor number can be handed to a new Os.open
            synchronized (fdLock) {
                try {
                    Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Opens the FIFO for writing without blocking.
     *
     * A blocking `new FileOutputStream(FIFO_FILE)` parked its helper thread forever when no
     * reader ever attached (a stale `vdisplay.stream` marker, a `cat` that died before opening
     * the FIFO), so `fifoOpening` was never reset and live preview could never recover.
     * O_WRONLY|O_NONBLOCK fails immediately with ENXIO while no reader is attached and succeeds
     * the moment one is; [streamLoop] retries every few milliseconds. O_RDWR is deliberately not
     * used: it would keep the writer's own read end open, so a dead reader would never produce
     * EPIPE and a full pipe would stall the writer with no way to detect it. The wire protocol
     * (4-byte big-endian length prefix + JPEG bytes) is unchanged.
     */
    static void ensureFifoOpened() {
        synchronized (FIFO_LOCK) {
            if (fifoOut != null || pendingFifo != null || fifoOpening) return;
            fifoOpening = true;
        }

        FileDescriptor fd = null;
        try {
            fd = Os.open(FIFO_FILE, OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            FdOutputStream out = new FdOutputStream(fd);
            fd = null; // ownership transferred to out
            boolean keep = false;
            synchronized (FIFO_LOCK) {
                if (streamingRequested && fifoOut == null && pendingFifo == null) {
                    pendingFifo = out;
                    keep = true;
                }
            }
            if (!keep) out.close();
        } catch (Throwable ignored) {
            // ENXIO (no reader yet) or a missing FIFO: the next streamLoop tick retries
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (Throwable ignored2) {
                }
            }
        } finally {
            synchronized (FIFO_LOCK) {
                fifoOpening = false;
            }
        }
    }

    /** Closes the current and pending FIFO fds, bumps the writer generation and clears the queue. */
    static void closeFifo() {
        final FdOutputStream out;
        final FdOutputStream pending;
        synchronized (FIFO_LOCK) {
            out = fifoOut instanceof FdOutputStream ? (FdOutputStream) fifoOut : null;
            pending = pendingFifo instanceof FdOutputStream
                    ? (FdOutputStream) pendingFifo : null;
            fifoOut = null;
            pendingFifo = null;
            fifoWriterGen.incrementAndGet();
            fifoWriteStartedAt = 0L;
            synchronized (FIFO_WRITE_LOCK) {
                pendingFifoJpeg = null;
                FIFO_WRITE_LOCK.notifyAll();
            }
        }
        // Closed outside FIFO_LOCK: close() waits for an in-flight Os.write (fdLock), and
        // holding FIFO_LOCK across that parked every FIFO user behind a slow write
        lastStreamJpeg = null;
        lastStreamJpegWidth = 0;
        if (out != null) out.close();
        if (pending != null) pending.close();
    }

    /**
     * Closes a writer only if it is still the live one for [gen].
     *
     * A failing old writer must never call the global [closeFifo]: that could kill a fresh
     * connection established just after the old reader died.
     */
    static void closeFifoIfCurrent(FdOutputStream myOut, int gen) {
        boolean close = false;
        synchronized (FIFO_LOCK) {
            if (gen != fifoWriterGen.get() || fifoOut != myOut) return;
            fifoOut = null;
            fifoWriterGen.incrementAndGet();
            fifoWriteStartedAt = 0L;
            synchronized (FIFO_WRITE_LOCK) {
                pendingFifoJpeg = null;
                FIFO_WRITE_LOCK.notifyAll();
            }
            close = true;
        }
        // Outside FIFO_LOCK, same reason as closeFifo()
        if (close) myOut.close();
    }

    /** Starts the dedicated FIFO writer for the current fifoOut (one per opened FIFO). */
    static void startFifoWriter() {
        final int gen;
        final FdOutputStream myOut;
        synchronized (FIFO_LOCK) {
            if (!(fifoOut instanceof FdOutputStream)) return;
            myOut = (FdOutputStream) fifoOut;
            gen = fifoWriterGen.incrementAndGet();
        }
        startFifoWriterThread(gen, myOut);
    }

    static void startFifoWriterThread(final int gen, final FdOutputStream myOut) {
        // The generation is published *before* the thread starts: the scaler treats a pending
        // frame whose writer generation does not match as a dead writer and closes the FIFO.
        // When this was set only from inside run(), a newly opened FIFO could already have a
        // pending frame while fifoWriterRunningGen was still -1 (or the previous generation) -
        // the healthy connection was torn down on every reconnect.
        // Set under FIFO_LOCK, same lock the finally block below uses, so a previous writer
        // finishing late can never overwrite the generation of this new writer with -1 and
        // make the scaler tear down a healthy connection
        synchronized (FIFO_LOCK) {
            fifoWriterRunningGen = gen;
        }
        Thread w = new Thread(new Runnable() {
            public void run() {
                synchronized (FIFO_LOCK) {
                    if (fifoWriterGen.get() == gen) fifoWriterRunningGen = gen;
                }
                try {
                    fifoWriterLoop(gen, myOut);
                } catch (Throwable t) {
                    // An Error (OOM allocating the frame buffer, ...) must tear the FIFO down:
                    // the reader sees EOF and reconnects, instead of a dead writer leaving
                    // pendingFifoJpeg queued forever and the scaler permanently back-pressured
                    System.out.println("FIFO_WRITER_FAIL " + t);
                    try {
                        closeFifoIfCurrent(myOut, gen);
                    } catch (Throwable ignored) {
                    }
                } finally {
                    synchronized (FIFO_LOCK) {
                        if (fifoWriterRunningGen == gen) fifoWriterRunningGen = -1;
                    }
                }
            }
        }, "fifowrite");
        w.setDaemon(true);
        w.start();
    }

    static void fifoWriterLoop(int gen, FdOutputStream myOut) {
        // Grow-only buffer owned solely by this writer thread; never published to the frame
        // queue, so a later frame cannot overwrite bytes still being written.
        byte[] frameBuf = null;

        while (gen == fifoWriterGen.get() && fifoOut == myOut && !myOut.isClosed()) {
          try {
            byte[] jpeg;
            synchronized (FIFO_WRITE_LOCK) {
                if (pendingFifoJpeg == null) {
                    try {
                        FIFO_WRITE_LOCK.wait(100);
                    } catch (InterruptedException e) {
                        return;
                    }
                    continue;
                }
                jpeg = pendingFifoJpeg;
                pendingFifoJpeg = null;
            }

            if (gen != fifoWriterGen.get() || fifoOut != myOut || myOut.isClosed()) return;
            if (jpeg == null || jpeg.length == 0) continue;

            // One contiguous 4-byte big-endian length + JPEG body buffer, written as a single
            // frame: a header written without its body would desynchronise the reader forever.
            int frameLen = 4 + jpeg.length;
            if (frameBuf == null || frameBuf.length < frameLen) {
                frameBuf = new byte[Math.max(frameLen, 64 * 1024)];
            }
            frameBuf[0] = (byte) (jpeg.length >>> 24);
            frameBuf[1] = (byte) (jpeg.length >>> 16);
            frameBuf[2] = (byte) (jpeg.length >>> 8);
            frameBuf[3] = (byte) jpeg.length;
            System.arraycopy(jpeg, 0, frameBuf, 4, jpeg.length);

            try {
                // Not synchronized on myOut: writeWithDeadline already guards the fd with
                // fdLock, and holding the stream monitor across a retrying write blocked
                // close()/closeFifo() for up to FIFO_WRITE_TIMEOUT_MS
                if (gen != fifoWriterGen.get() || fifoOut != myOut || myOut.isClosed()) return;
                fifoWriteStartedAt = SystemClock.uptimeMillis();
                myOut.writeWithDeadline(
                        frameBuf, 0, frameLen, fifoWriteStartedAt + FIFO_WRITE_TIMEOUT_MS);
                fifoWriteStartedAt = 0L;
            } catch (Throwable t) {
                // Timeout or non-EAGAIN error: drop this FIFO so the reader sees EOF and can
                // resynchronise, instead of leaving a half-frame in the pipe.
                fifoWriteStartedAt = 0L;
                closeFifoIfCurrent(myOut, gen);
                return;
            }
          } catch (Throwable t) {
            // Allocation failure (frameBuf) or any Error escaping the per-frame write try:
            // same teardown, so no pending frame can be left without a writer
            System.out.println("FIFO_WRITER_FAIL " + t);
            fifoWriteStartedAt = 0L;
            closeFifoIfCurrent(myOut, gen);
            return;
          }
        }
    }

    static int streamWidthOrDefault() {
        return streamWidth > 0 ? streamWidth : STREAM_DEFAULT_WIDTH;
    }

    /** Encodes the cached raw frame (screen not drawing) to a stream JPEG; null if none. */
    static byte[] encodeFromCache() {
        return encodeFromCache(streamWidthOrDefault());
    }

    static byte[] encodeFromCache(int wantedWidth) {
        byte[] pixels;
        Frame frame;
        synchronized (FRAME_LOCK) {
            Frame current = lastFrame;
            if (current == null) return null;

            if (cacheEncodeCopy == null || cacheEncodeCopy.length < current.length) {
                cacheEncodeCopy = new byte[current.length];
            }
            System.arraycopy(current.pixels, 0, cacheEncodeCopy, 0, current.length);
            pixels = cacheEncodeCopy;
            frame = current;
        }

        try {
            synchronized (WRITE_LOCK) {
                Bitmap out = decodeInto(
                        CACHE_SCRATCH,
                        frame.width,
                        frame.height,
                        frame.rowStride,
                        frame.pixelStride,
                        ByteBuffer.wrap(pixels, 0, frame.length),
                        wantedWidth
                );

                if (out == null) return null;

                JPEG_BUFFER.reset();
                boolean ok = out.compress(Bitmap.CompressFormat.JPEG, STREAM_JPEG_QUALITY, JPEG_BUFFER);

                return ok ? JPEG_BUFFER.toByteArray() : null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** Hands the newest frame to the FIFO writer thread; never blocks on a full pipe. */
    static void writeFifoFrame(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return;
        if (jpeg.length > MAX_STREAM_FRAME_BYTES) {
            // Never silent: a frame over the reader's limit was dropped here without a trace,
            // and the preview just skipped it
            System.out.println("STREAM_FRAME_TOO_LARGE " + jpeg.length);
            return;
        }
        // The null check and the publish must be atomic with closeFifo() (which takes
        // FIFO_LOCK then FIFO_WRITE_LOCK): checking outside let a frame slip into
        // pendingFifoJpeg after close, and the next preview connection received that stale
        // frame as its first image.
        synchronized (FIFO_LOCK) {
            if (fifoOut == null) return;
            synchronized (FIFO_WRITE_LOCK) {
                pendingFifoJpeg = jpeg;
                FIFO_WRITE_LOCK.notifyAll();
            }
        }
    }

    /** True when the FIFO writer has been parked in a write for longer than FIFO_STALL_MS. */
    static boolean fifoWriteStalled(long now) {
        long started = fifoWriteStartedAt;
        return started != 0L && now - started > FIFO_STALL_MS;
    }

    /**
     * Encoder half of the stream pipeline: compresses a scaled frame to JPEG and writes it to
     * the FIFO, then hands the slot back to the scaler. Runs on its own thread so JPEG encoding
     * overlaps the decoding+scaling of the next frame.
     */
    static void streamEncodeLoop() {
        while (true) {
            StreamJob job = null;
            try {
                job = STREAM_READY.take();

                Bitmap out = job.out;
                byte[] jpeg = null;

                // Skip the JPEG work when the reader is gone by now: writeFifoFrame would drop
                // the frame anyway
                if (out != null && fifoOut != null) {
                    STREAM_JPEG_BUFFER.reset();

                    if (out.compress(Bitmap.CompressFormat.JPEG, STREAM_JPEG_QUALITY, STREAM_JPEG_BUFFER)) {
                        jpeg = STREAM_JPEG_BUFFER.toByteArray();
                    }
                }

                if (jpeg != null) {
                    lastStreamJpeg = jpeg;
                    lastStreamJpegWidth = out.getWidth();
                    writeFifoFrame(jpeg);
                    lastStreamPushAt = SystemClock.uptimeMillis();
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                System.out.println("STREAM_ENCODE_FAIL " + t);
            } finally {
                if (job != null) {
                    job.out = null;
                    STREAM_FREE.offer(job);
                }
            }
        }
    }

    /**
     * Scaler half of the stream pipeline: while a preview is attached, decode+scale the newest
     * frame into a free slot and hand it to the encoder. Without a reader the frame is acquired
     * and dropped so the display never stalls on a full ImageReader.
     */
    static void streamLoop(ImageReader reader) {
        if (!streamPipelineStarted) {
            streamPipelineStarted = true;

            for (int i = 0; i < 2; i++) {
                STREAM_FREE.offer(new StreamJob());
            }

            Thread encoder = new Thread(new Runnable() {
                public void run() {
                    streamEncodeLoop();
                }
            }, "vencode");
            encoder.setDaemon(true);
            encoder.start();
        }

        while (true) {
            try {
                synchronized (FIFO_LOCK) {
                    FdOutputStream ready = pendingFifo instanceof FdOutputStream
                            ? (FdOutputStream) pendingFifo : null;
                    if (ready != null) {
                        pendingFifo = null;
                        if (streamingRequested && fifoOut == null) {
                            fifoOut = ready;
                            startFifoWriterThread(fifoWriterGen.incrementAndGet(), ready);
                        } else {
                            ready.close();
                        }
                    }
                }

                if (!streamingRequested) {
                    // 10 wakeups/s instead of 66: this thread lives for the whole host session
                    // and an idle preview (the common case: only the log window is used) kept
                    // the process out of deep sleep for 5 minutes
                    Thread.sleep(100);
                    continue;
                }

                if (fifoOut == null) {
                    // No reader attached yet: retry at 20/s (it used to retry every 5 ms, i.e.
                    // ~200 failed Os.open per second) and do not decode/encode frames. A stale
                    // `vdisplay.stream` marker (LogFox killed while previewing) used to keep the
                    // host compressing ~15 JPEG frames per second that writeFifoFrame then
                    // dropped on the floor, because fifoOut stayed null.
                    //
                    // The listener returns early while streamingRequested is true, so this loop
                    // is the ONLY ImageReader consumer. Not acquiring here filled the 3-buffer
                    // ImageReader and froze the display's producer (SurfaceFlinger stops
                    // composing) until a reader attached or the marker disappeared. Drain one
                    // frame (keep the capture cache fresh) before retrying the FIFO.
                    Image drop = acquire(reader);
                    if (drop != null) {
                        if (SystemClock.uptimeMillis() - lastFrameAt >= STREAM_CACHE_INTERVAL_MS) {
                            cacheFrame(drop);
                        }
                        drop.close();
                    }

                    ensureFifoOpened();
                    Thread.sleep(50);
                    continue;
                } else if (fifoWriteStalled(SystemClock.uptimeMillis())
                        || (pendingFifoJpeg != null
                            && fifoWriterRunningGen != fifoWriterGen.get())) {
                    // Reader stopped draining, or the writer thread for this generation is
                    // gone while a frame is still queued: drop the wedged FIFO instead of
                    // letting the back-pressure gate freeze the frame pipeline. The next
                    // iteration re-opens it (and starts a fresh writer) while a preview is
                    // still attached.
                    closeFifo();
                    System.out.println("STREAM_STALL drop fifo");
                }

                // A one-shot capture request (preview action / MCP) has priority over the live
                // stream: let the ImageReader listener take the next frame for it
                if (captureRequested()) {
                    Thread.sleep(2);
                    continue;
                }

                // Frame pacing / back-pressure: with no throttle the scaler decoded and scaled
                // every frame the display produced (~60 fps at 1080x2400), while the JPEG encoder
                // and the FIFO could only take a fraction of that, so the loop spun continuously
                // and burned CPU/battery on frames that were immediately discarded. When the
                // writer still has a frame queued or the minimum interval has not elapsed, drop
                // the newest frame (keeping the frame cache fresh) and sleep briefly instead.
                long now = SystemClock.uptimeMillis();
                boolean backpressured = pendingFifoJpeg != null ||
                        now - lastStreamEnqueuedAt < STREAM_MIN_FRAME_INTERVAL_MS;
                if (backpressured) {
                    Image drop = acquire(reader);
                    if (drop != null) {
                        if (now - lastFrameAt >= STREAM_CACHE_INTERVAL_MS) cacheFrame(drop);
                        drop.close();
                    }
                    Thread.sleep(STREAM_BACKOFF_SLEEP_MS);
                    continue;
                }

                StreamJob job = STREAM_FREE.poll();
                if (job == null) {
                    // Both slots are in flight (slow encoder): drop the newest frame so the
                    // ImageReader's 3 buffers never fill up, then short-wait instead of
                    // spinning at 1 ms
                    Image drop = acquire(reader);
                    if (drop != null) {
                        // Keep the cached frame fresh here too: this branch skipped cacheFrame,
                        // so while the stream was visibly moving a one-shot capture (whose
                        // fallback is the cached frame) returned a picture from seconds ago
                        if (now - lastFrameAt >= STREAM_CACHE_INTERVAL_MS) cacheFrame(drop);
                        drop.close();
                    }
                    Thread.sleep(STREAM_BACKOFF_SLEEP_MS);
                    continue;
                }

                boolean handed = false;
                Image img = null;
                try {
                    img = acquire(reader);
                    if (img != null) {
                        frames.incrementAndGet();

                        if (fifoOut != null) {
                            Image.Plane plane = img.getPlanes()[0];

                            // Per-job scratch is private to this scaler thread; no WRITE_LOCK
                            // needed, so JPEG encoding of the previous job can overlap.
                            job.out = decodeInto(
                                    job.scratch,
                                    img.getWidth(),
                                    img.getHeight(),
                                    plane.getRowStride(),
                                    plane.getPixelStride(),
                                    plane.getBuffer(),
                                    streamWidth > 0 ? streamWidth : STREAM_DEFAULT_WIDTH
                            );

                            // Keep the cached frame fresh while streaming too: the listener
                            // returns early during streaming, so a one-shot capture on a still
                            // screen would otherwise encode a frame from before the stream
                            if (SystemClock.uptimeMillis() - lastFrameAt >= STREAM_CACHE_INTERVAL_MS) {
                                cacheFrame(img);
                            }

                            // Replace an older frame the encoder has not taken yet
                            StreamJob older = STREAM_READY.poll();
                            if (older != null) {
                                older.out = null;
                                STREAM_FREE.offer(older);
                            }

                            STREAM_READY.offer(job);
                            lastStreamEnqueuedAt = SystemClock.uptimeMillis();
                            handed = true;
                        } else if (SystemClock.uptimeMillis() - lastFrameAt >= STREAM_CACHE_INTERVAL_MS) {
                            // Stream reconnect window (streaming requested, FIFO not open yet):
                            // the frame used to be dropped without caching, so a one-shot capture
                            // in this window encoded the stale frame from before the stream
                            cacheFrame(img);
                        }
                    } else {
                        // Static screen (no new frame): replay the last streamed frame - or the
                        // cached one when the stream has not sent anything yet - as a heartbeat,
                        // so an idle display still opens the preview instead of timing out
                        now = SystemClock.uptimeMillis();
                        if (fifoOut != null && now - lastStreamPushAt >= STREAM_HEARTBEAT_MS) {
                            int wantedWidth = streamWidthOrDefault();
                            // Never replay a frame encoded at another width after a marker change.
                            byte[] cached = (lastStreamJpeg != null && lastStreamJpegWidth == wantedWidth)
                                    ? lastStreamJpeg : null;
                            byte[] heartbeat = cached != null ? cached : encodeFromCache(wantedWidth);
                            if (heartbeat != null) {
                                lastStreamJpeg = heartbeat;
                                lastStreamJpegWidth = wantedWidth;
                                writeFifoFrame(heartbeat);
                                lastStreamPushAt = now;
                            }
                        }
                        // Sleep until the next heartbeat is due instead of a fixed 5 ms: on a
                        // static screen this loop used to spin ~200 times per second (each round
                        // taking FIFO_LOCK and checking the stalled flags) just to wait for the
                        // 700 ms heartbeat. With no reader attached keep the short interval so
                        // a just-opened FIFO is noticed quickly.
                        if (fifoOut == null) {
                            Thread.sleep(15);
                        } else {
                            long untilHeartbeat = STREAM_HEARTBEAT_MS - (now - lastStreamPushAt);
                            Thread.sleep(Math.max(15L, Math.min(untilHeartbeat, STREAM_HEARTBEAT_MS)));
                        }
                    }
                } finally {
                    if (img != null) img.close();
                    if (!handed) {
                        job.out = null;
                        STREAM_FREE.offer(job);
                    }
                }
            } catch (Throwable t) {
                // Only an IO failure of the FIFO itself justifies dropping it; a decode/encode
                // failure of one frame (bad plane, OOM of a bitmap) used to close a healthy
                // connection and cost the preview its live stream for the next reconnect
                if (t instanceof IOException) {
                    closeFifo();
                }
                System.out.println("STREAM_FAIL " + t);
                try {
                    Thread.sleep(20);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Encodes the newest frame to JPEG. Called on the reader thread; closes nothing. */
    static boolean saveJpeg(Image image, int maxWidth) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();

            return writeJpeg(
                    image.getWidth(),
                    image.getHeight(),
                    plane.getRowStride(),
                    plane.getPixelStride(),
                    buffer,
                    maxWidth
            );
        } catch (Throwable t) {
            System.out.println("CAPTURE_FAIL " + t);
            return false;
        }
    }

    /** One captured frame: replaced as a whole, so a reader never mixes two frames. */
    static final class Frame {
        final byte[] pixels;
        final int length;
        final int width, height, rowStride, pixelStride;

        Frame(byte[] pixels, int length, int width, int height, int rowStride, int pixelStride) {
            this.pixels = pixels;
            this.length = length;
            this.width = width;
            this.height = height;
            this.rowStride = rowStride;
            this.pixelStride = pixelStride;
        }
    }

    /** Copies the frame so a later capture still has something to encode. Called on the reader
     *  thread at most every [CACHE_INTERVAL_MS] - a full RGBA copy per frame would be tens of
     *  megabytes per second for a preview nobody is watching. The pixel buffer is reused. */
    static void cacheFrame(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            buffer.position(0);

            int need = buffer.remaining();

            synchronized (FRAME_LOCK) {
                if (cachedPixels == null || cachedPixels.length < need) {
                    cachedPixels = new byte[need];
                }

                buffer.get(cachedPixels, 0, need);

                lastFrame = new Frame(
                        cachedPixels,
                        need,
                        image.getWidth(),
                        image.getHeight(),
                        plane.getRowStride(),
                        plane.getPixelStride()
                );
                lastFrameAt = SystemClock.uptimeMillis();
            }
        } catch (Throwable t) {
            System.out.println("CACHE_FAIL " + t);
        }
    }

    /** Writes the cached frame when no new one arrived (the display is not drawing). */
    static boolean writeJpegFromCache() {
        byte[] pixels;
        Frame frame;
        synchronized (FRAME_LOCK) {
            Frame current = lastFrame;
            if (current == null) return false;

            if (cacheCaptureCopy == null || cacheCaptureCopy.length < current.length) {
                cacheCaptureCopy = new byte[current.length];
            }
            System.arraycopy(current.pixels, 0, cacheCaptureCopy, 0, current.length);
            pixels = cacheCaptureCopy;
            frame = current;
        }

        return writeJpeg(
                frame.width,
                frame.height,
                frame.rowStride,
                frame.pixelStride,
                ByteBuffer.wrap(pixels, 0, frame.length),
                captureWidth
        );
    }

    /** Reads at most [limit] bytes of a request file (the capture width / launch component). */
    static String readRequest(File file, int limit) {
        try {
            byte[] data = new byte[limit];
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            try {
                int read = in.read(data);
                return read <= 0 ? "" : new String(data, 0, read, "UTF-8").trim();
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    /** A numeric capture width, or 0 for the default when the request carried none. */
    static int parseWidth(String request) {
        try {
            if (request == null) return 0;
            String first = request.trim().split("\\s+")[0];
            int value = Integer.parseInt(first);
            return value > 0 ? Math.min(value, W) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Launches a component on the virtual display from this host's shell context. */
    static void launchComponent(Context ctx, int id, String component) {
        try {
            String[] parts = component.trim().split("/");
            if (parts.length != 2) throw new IllegalArgumentException("bad component " + component);

            // NEW_TASK | MULTIPLE_TASK: an app already open on the phone must not have its
            // phone task pulled to the front; the copy started here belongs to this display
            Intent i = new Intent(Intent.ACTION_MAIN)
                    .setClassName(parts[0], parts[1])
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            Bundle b = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle();
            ctx.startActivity(i, b);
            System.out.println("LAUNCH_HOST_OK " + component);
        } catch (Throwable e) {
            System.out.println("LAUNCH_HOST_FAIL " + e);
        }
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
                boolean wantCapture = captureRequested();
                boolean saved = false;

                // The stream thread owns frame acquisition while a live preview is attached
                if (streamingRequested && !wantCapture) {
                    frames.incrementAndGet();
                    return;
                }

                try {
                    img = acquire(r);
                    if (img != null) {
                        frames.incrementAndGet();
                        if (wantCapture) {
                            saved = saveJpeg(img, captureWidth);
                            cacheFrame(img);
                        } else if (SystemClock.uptimeMillis() - lastFrameAt >= CACHE_INTERVAL_MS) {
                            cacheFrame(img);
                        }
                    }
                } catch (Throwable e) {
                    if (wantCapture) System.out.println("CAPTURE_FAIL " + e);
                } finally {
                    if (img != null) img.close();
                    // A frame that could not be saved must not consume the request: the serve
                    // loop retries from the cache instead of the app timing out for nothing
                    if (wantCapture && saved) {
                        captureRequests.updateAndGet(v -> v > 0 ? v - 1 : 0);
                    }
                }
            }
        }, new Handler(ht.getLooper()));

        VirtualDisplay vd = createDisplay(dm, reader);
        int id = vd.getDisplay().getDisplayId();
        System.out.println("VD_CREATED id=" + id);

        boolean serve = contains(args, "--serve");

        if (serve) {
            prepareFifo();

            Thread streamThread = new Thread(new Runnable() {
                public void run() {
                    streamLoop(reader);
                }
            }, "vstream");
            streamThread.setDaemon(true);
            streamThread.start();

            try {
                // Written to a temp file and renamed so the app's probe never reads a
                // half-written state file; a write failure is reported instead of killing the
                // host with an unattributed FATAL stack trace
                File stateTmp = new File(BASE + "/vdisplay.state.tmp");
                File stateDst = new File(BASE + "/vdisplay.state");
                FileWriter fw = new FileWriter(stateTmp);
                try {
                    fw.write("display=" + id + "\n");
                    fw.write("pid=" + android.os.Process.myPid() + "\n");
                    fw.write("size=" + W + "x" + H + "@" + DPI + "\n");
                } finally {
                    fw.close();
                }
                if (!stateTmp.renameTo(stateDst)) {
                    stateDst.delete();
                    if (!stateTmp.renameTo(stateDst)) {
                        System.out.println("STATE_WRITE_FAIL rename");
                    }
                }
            } catch (Throwable t) {
                System.out.println("STATE_WRITE_FAIL " + t);
            }
            System.out.println("VD_READY display=" + id + " size=" + W + "x" + H + "@" + DPI);

            File stop = new File(BASE + "/vdisplay.stop");
            File capture = new File(BASE + "/vdisplay.capture");
            File launch = new File(BASE + "/vdisplay.launch");
            File stream = new File(STREAM_FILE);
            long lastStreamReadAt = 0L;
            try {
            while (!stop.exists()) {
                if (stream.exists()) {
                    long now = SystemClock.uptimeMillis();
                    if (!streamingRequested || now - lastStreamReadAt >= 250L) {
                        streamWidth = parseWidth(readRequest(stream, 32));
                        lastStreamReadAt = now;
                    }
                    streamingRequested = true;
                } else if (streamingRequested) {
                    streamingRequested = false;
                    closeFifo();
                }
                if (capture.exists()) {
                    // Read the requested width before deleting the request file
                    String request = readRequest(capture, 64);
                    capture.delete();
                    captureWidth = parseWidth(request);
                    captureRequestedAt = SystemClock.uptimeMillis();
                    cacheCaptureFailures = 0;
                    captureRequests.incrementAndGet();
                } else if (captureRequested()
                        && SystemClock.uptimeMillis() - captureRequestedAt > STALE_CAPTURE_MS) {
                    // Nothing is drawing: encode the last frame instead of waiting for a new
                    // one that will never come
                    if (writeJpegFromCache()) {
                        clearCaptureRequests();
                    } else if (++cacheCaptureFailures >= MAX_CACHE_CAPTURE_FAILURES) {
                        // No cached frame either: release the request, otherwise the live stream
                        // loop keeps yielding to a request that can never be served
                        clearCaptureRequests();
                        System.out.println("CAPTURE_FAIL cache");
                    }
                }

                // Shortcut for ROMs that refuse `am start --display`: the host runs as the
                // shell user, so it can start an activity on its own display through the
                // public activity manager API instead
                if (launch.exists()) {
                    String component = readRequest(launch, 128);
                    launch.delete();

                    if (component.contains("/")) launchComponent(ctx, id, component);
                }

                // 25 ms while a live preview is attached (one loop iteration is the host's
                // share of the request -> frame round trip); a display nobody is watching
                // wakes up less often
                Thread.sleep(streamingRequested ? 25 : 80);
            }

            } catch (Throwable loopError) {
                // Any escape from the loop (an interrupted sleep, a failing request file) used
                // to skip the whole cleanup below: the display stayed alive, vdisplay.state
                // kept pointing at a host that was no longer serving it, and the live stream
                // FIFO stayed open. Cleanup is in the finally block now, for every exit.
                System.out.println("LOOP_ERROR " + loopError);
                loopError.printStackTrace(System.out);
            } finally {
                stop.delete();
                streamingRequested = false;

                // Tear the live stream down before the reader goes: a writer thread blocked on
                // the FIFO would otherwise keep the host process (and its shell) alive
                try { closeFifo(); } catch (Throwable ignored) {}
                try { reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}

                // The display is the producer of the ImageReader's surface: releasing it first
                // stops the frame flow, so the reader is never closed while the display still
                // writes into its buffer queue (which surfaces as a native "abandoned
                // BufferQueue" failure on some devices and can take the host down after it
                // already printed VD_STOPPED).
                try { vd.release(); } catch (Throwable ignored) {}
                try { reader.close(); } catch (Throwable ignored) {}
                ht.quitSafely();

                File st = new File(BASE + "/vdisplay.state");
                st.delete();
                System.out.println("VD_STOPPED");
                System.out.flush();
            }
            return;
        }

        // `vd.VdMain com.example/com.example.MainActivity`: launch that component on the display
        for (String arg : args) {
            if (arg == null || !arg.contains("/")) continue;

            // A malformed component (`pkg/`, `pkg/a/b`) used to throw outside the try below and
            // took the whole host - and with it the live display - down with it.
            String[] component = arg.split("/");
            if (component.length != 2) {
                System.out.println("LAUNCH_FAIL bad component " + arg);
                break;
            }

            try {
                Intent i = new Intent(Intent.ACTION_MAIN)
                        .setClassName(component[0], component[1])
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                Bundle b = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle();
                ctx.startActivity(i, b);
                System.out.println("LAUNCH_OK " + component[0] + "/" + component[1]);
            } catch (Throwable e) {
                System.out.println("LAUNCH_FAIL " + e);
            }

            break;
        }

        for (int s = 0; s < 300; s++) {
            Thread.sleep(1000);
            if (s % 15 == 0) System.out.println("ALIVE t=" + s + " frames=" + frames.get());
        }

        vd.release();
        System.out.println("DONE");
    }
}
