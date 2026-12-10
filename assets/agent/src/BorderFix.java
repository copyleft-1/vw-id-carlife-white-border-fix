package probe11;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Resident agent, version 11.
 *
 * v8 required the HMI to be fully up before injection: if the event dispatcher
 * was not resolvable yet, agentmain returned without ever starting the loop,
 * so the boot script had to sleep 45 seconds and hope. On a cold boot that
 * meant the border stayed visible for the first ~47 seconds.
 *
 * v11 removes that dependency. agentmain only records what it can and always
 * starts the daemon. The loop itself waits for the dispatcher, so the agent can
 * be injected a few seconds after the HMI process appears and still catch the
 * canvas the moment the widget framework is ready.
 *
 * options: log=/path/to/log;scan=ms
 */
public final class BorderFix {

    private static final String DEFAULT_LOG = "/lge/app_rw/borderfix/agent.log";
    private static final String TUNE_FILE = "/lge/app_rw/borderfix/scan.ms";
    private static final long DEFAULT_SCAN_MS = 100L;
    private static final long MIN_SCAN_MS = 30L;
    private static final int COST_SAMPLES = 600;   // ~1 minute at 100ms
    private static final long WAIT_TICK_MS = 200L;

    private static ClassLoader cl;
    private static volatile Object ed;
    private static volatile Method uiInvoke;
    private static String logPath = DEFAULT_LOG;
    private static long scanMs = DEFAULT_SCAN_MS;
    private static volatile boolean installed = false;

    /** class -> method name + arity -> Method */
    private static final Map<String, Method> METHOD_CACHE = new HashMap<String, Method>();

    private BorderFix() {
    }

    public static void agentmain(String args, Instrumentation inst) throws Exception {
        try {
            run(args, inst);
        } catch (Throwable t) {
            // The attach API only reports "agent failed to initialize", so the
            // real cause has to be written somewhere durable.
            try {
                FileWriter w = new FileWriter("/lge/app_rw/borderfix/v11.err", true);
                PrintWriter p = new PrintWriter(w);
                t.printStackTrace(p);
                p.flush();
                w.close();
            } catch (Throwable ignore) {
                // nothing left to do
            }
        }
    }

    private static void run(String args, Instrumentation inst) throws Exception {
        if (args != null) {
            for (String kv : args.split(";")) {
                int i = kv.indexOf('=');
                if (i <= 0) continue;
                String k = kv.substring(0, i).trim();
                String v = kv.substring(i + 1).trim();
                if ("log".equals(k)) logPath = v;
                else if ("scan".equals(k)) scanMs = clamp(v, scanMs);
            }
        }

        scanMs = clamp(readTune(), scanMs);

        if (installed) {
            log("v11 already installed, skip duplicate attach");
            return;
        }
        installed = true;

        // Best effort: find a HMI class loader. A null result is fine and even
        // expected, because the HMI jars live on -Xbootclasspath/a and are
        // loaded by the bootstrap loader. If no HMI class has been loaded yet
        // we simply proceed and let the loop resolve classes later.
        boolean found = false;
        ClassLoader nonNull = null;
        try {
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (!c.getName().startsWith("de.vw.mib.")) continue;
                found = true;
                ClassLoader l = c.getClassLoader();
                if (l != null) {
                    nonNull = l;
                    break;
                }
            }
        } catch (Throwable t) {
            log("v11 warn=scan_classes_failed " + t);
        }
        cl = nonNull;

        log("v11 installed loader=" + (cl == null ? "bootstrap" : cl.getClass().getName())
                + (found ? "" : " (hmi not loaded yet, loop will wait)"));

        Thread t = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        });
        t.setDaemon(true);
        t.setName("border-fix-v11");
        t.start();
    }

    private static long clamp(String raw, long fallback) {
        try {
            long n = Long.parseLong(raw.trim());
            if (n < MIN_SCAN_MS) n = MIN_SCAN_MS;
            if (n > 10000L) n = 10000L;
            return n;
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static long clamp(long value, long fallback) {
        return clamp(Long.toString(value), fallback);
    }

    /** Optional runtime tuning: drop a number of ms into TUNE_FILE. */
    private static String readTune() {
        try {
            File f = new File(TUNE_FILE);
            if (!f.exists()) return null;
            long len = f.length();
            if (len <= 0L || len > 32L) return null;
            InputStream in = new FileInputStream(f);
            try {
                byte[] b = new byte[(int) len];
                int off = 0;
                while (off < b.length) {
                    int n = in.read(b, off, b.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                return new String(b, 0, off, "UTF-8").trim();
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Resolve the event dispatcher, or null if it is not usable yet.
     *
     * The static field is populated before the object is ready: on a cold boot
     * we saw a non-null value at ~8.6s whose class had no invoke(Runnable), so
     * a plain null check latched onto the wrong object and every UI post failed
     * forever. Only accept a value that can actually take a Runnable.
     */
    private static Object resolveDispatcher() {
        Object d = field("de.vw.mib.widgets.internal.ServiceManager", "eventDispatcher");
        if (d == null) {
            d = field("de.vw.mib.asl.framework.internal.framework.ServiceManager", "eventDispatcher");
        }
        if (d == null) return null;
        if (findInvokeRunnable(d.getClass()) == null) return null;
        return d;
    }

    /**
     * The one method we need from the dispatcher: something that accepts a
     * Runnable. Matching by name and arity alone is not enough here, because an
     * unrelated invoke(Object) would pass that test.
     */
    private static Method findInvokeRunnable(Class<?> c) {
        if (c == null) return null;
        for (Method x : c.getMethods()) {
            if (!"invoke".equals(x.getName())) continue;
            Class<?>[] pt = x.getParameterTypes();
            if (pt.length == 1 && pt[0].isAssignableFrom(Runnable.class)) {
                return x;
            }
        }
        return null;
    }

    private static void loop() {
        log("v11 watching scan=" + scanMs + "ms");

        long born = System.nanoTime();
        boolean hadCanvas = false;
        int scans = 0;
        long stamp = tuneStampNow();
        long costSum = 0L;
        int costN = 0;
        long waitedSince = 0L;

        while (true) {
            try {
                long current = tuneStampNow();
                if (current != stamp) {
                    stamp = current;
                    String t = readTune();
                    if (t != null) {
                        long v = clamp(t, scanMs);
                        if (v != scanMs) {
                            scanMs = v;
                            log("v11 scan retuned to " + scanMs + "ms");
                        }
                    }
                }

                // Wait for the widget framework instead of giving up. This is
                // the whole point of v11: the boot script can inject early.
                if (ed == null) {
                    if (waitedSince == 0L) {
                        waitedSince = System.nanoTime();
                    }
                    ed = resolveDispatcher();
                    if (ed == null) {
                        Thread.sleep(WAIT_TICK_MS);
                        continue;
                    }
                    long waitedMs = (System.nanoTime() - waitedSince) / 1000000L;
                    log("v11 dispatcher ready after " + waitedMs + "ms, since agent start "
                            + ((System.nanoTime() - born) / 1000000L) + "ms");
                }

                long t0 = System.nanoTime();
                int[] r = scan();
                long costUs = (System.nanoTime() - t0) / 1000L;
                scans++;

                boolean hasCanvas = r[0] > 0;

                if (r[1] > 0) {
                    log("v11 patched canvas=" + r[0] + " changed=" + r[1] + " cost=" + costUs + "us");
                } else if (hasCanvas != hadCanvas) {
                    log("v11 canvas " + (hasCanvas ? "appeared" : "gone")
                            + " n=" + r[0] + " cost=" + costUs + "us");
                }
                hadCanvas = hasCanvas;

                costSum += costUs;
                costN++;
                if (scans % COST_SAMPLES == 0) {
                    log("v11 alive scans=" + scans + " canvas=" + r[0]
                            + " avgCost=" + (costSum / Math.max(1, costN)) + "us scan=" + scanMs + "ms");
                    costSum = 0L;
                    costN = 0;
                }

                Thread.sleep(scanMs);
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                log("v11 loop_error=" + t);
            }
        }
    }

    private static long tuneStampNow() {
        try {
            return new File(TUNE_FILE).lastModified();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static int[] scan() {
        final int[] changed = new int[]{0, 0};
        try {
            runOnUi(new Runnable() {
                public void run() {
                    try {
                        walk(changed);
                    } catch (Throwable t) {
                        log("v11 walk_error=" + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("v11 scan_error=" + t);
        }
        return changed;
    }

    private static void walk(int[] changed) throws Exception {
        Object screen = screen();
        if (screen == null) return;

        Class<?> canvasModel = loadClass("de.vw.mib.widgets.models.CanvasModel", false);
        Class<?> containerModel = loadClass("de.vw.mib.widgets.models.ContainerModel", false);

        ArrayDeque<Object> q = new ArrayDeque<Object>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
        q.add(screen);
        int visited = 0;

        while (!q.isEmpty() && visited < 30000) {
            Object n = q.poll();
            if (n == null || seen.put(n, Boolean.TRUE) != null) continue;
            visited++;

            if (canvasModel != null && canvasModel.isInstance(n)) {
                changed[0]++;
                Object mode = invoke(n, "get_borderImageMode", null);
                if (!(mode instanceof Integer) || ((Integer) mode).intValue() != -1) {
                    Object ret = invoke(n, "set_borderImageMode", new Object[]{Integer.valueOf(-1)});
                    Object after = invoke(n, "get_borderImageMode", null);
                    changed[1]++;
                    log("v11 set mode " + mode + " -> " + after
                            + " ret=" + ret + " node=" + n.getClass().getName());
                }
            }

            if (containerModel != null && containerModel.isInstance(n)) {
                Object kids = invoke(n, "getChildren", null);
                if (kids instanceof Object[]) {
                    for (Object k : (Object[]) kids) {
                        if (k != null) q.add(k);
                    }
                }
            }
        }
    }

    private static Method findMethod(Class<?> c, String name, int arity) {
        if (c == null) return null;
        String key = c.getName() + '#' + name + '/' + arity;

        synchronized (METHOD_CACHE) {
            Method cached = METHOD_CACHE.get(key);
            if (cached != null) {
                return cached == MISSING ? null : cached;
            }
        }

        Method found = null;
        for (Method x : c.getMethods()) {
            if (!x.getName().equals(name)) continue;
            if (x.getParameterTypes().length != arity) continue;
            found = x;
            break;
        }

        synchronized (METHOD_CACHE) {
            if (found == null) {
                METHOD_CACHE.put(key, MISSING);
                return null;
            }
            try {
                found.setAccessible(true);
            } catch (Throwable t) {
                // ignore
            }
            METHOD_CACHE.put(key, found);
        }
        return found;
    }

    private static Object invoke(Object target, String name, Object[] args) {
        if (target == null) return null;
        int arity = args == null ? 0 : args.length;
        Method m = findMethod(target.getClass(), name, arity);
        if (m == null) return null;
        try {
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Sentinel for "this class has no such method". */
    private static final Method MISSING;

    static {
        Method s = null;
        try {
            s = BorderFix.class.getDeclaredMethod("missingSentinel");
        } catch (Throwable t) {
            // ignore
        }
        MISSING = s;
    }

    private static void missingSentinel() {
    }

    private static void runOnUi(final Runnable r) throws Exception {
        Object d = ed;
        if (d == null) return;

        Method m = uiInvoke;
        if (m == null || !m.getDeclaringClass().isInstance(d)) {
            m = findInvokeRunnable(d.getClass());
            if (m == null) {
                // Dispatcher vanished or was replaced (HMI restarting). Drop it
                // so the loop resolves a fresh one on the next tick.
                ed = null;
                return;
            }
            // The concrete dispatcher is package-private
            // (de.vw.mib.event.internal.dispatcher.k). Its invoke method is
            // public, but a cross-package caller still needs this.
            try {
                m.setAccessible(true);
            } catch (Throwable ignore) {
                // will surface as IllegalAccessException below
            }
            uiInvoke = m;
        }

        final Object latch = new Object();
        final boolean[] done = new boolean[]{false};

        Runnable w = new Runnable() {
            public void run() {
                try {
                    r.run();
                } catch (Throwable t) {
                    // never break the UI thread
                } finally {
                    synchronized (latch) {
                        done[0] = true;
                        latch.notifyAll();
                    }
                }
            }
        };

        m.invoke(d, w);

        synchronized (latch) {
            if (!done[0]) latch.wait(8000L);
        }
    }

    private static Object screen() {
        try {
            Object bc = field("de.vw.mib.widgets.internal.ServiceManager", "bundleContext");
            if (bc == null) {
                bc = field("de.vw.mib.asl.framework.internal.framework.ServiceManager", "bundleContext");
            }
            if (bc == null) return null;
            Object ref = invoke(bc, "getServiceReference",
                    new Object[]{"de.vw.mib.desktop.DesktopManager"});
            if (ref == null) return null;
            Object dm = invoke(bc, "getService", new Object[]{ref});
            return invoke(dm, "getScreen", null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object field(String cls, String name) {
        try {
            Class<?> c = loadClass(cls, true);
            if (c == null) return null;
            return c.getField(name).get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> loadClass(String name, boolean init) {
        ClassLoader[] ls = new ClassLoader[]{cl, BorderFix.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()};
        for (ClassLoader l : ls) {
            try {
                return Class.forName(name, init, l);
            } catch (Throwable t) {
                // try the next loader
            }
        }
        return null;
    }

    private static void log(String msg) {
        try {
            File f = new File(logPath);
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date());
            FileWriter w = new FileWriter(f, true);
            try {
                w.write(ts + " " + msg + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable t) {
            // nothing we can do
        }
    }
}