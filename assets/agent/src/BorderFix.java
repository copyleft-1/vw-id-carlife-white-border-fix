package probe8;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Resident agent, version 8.
 *
 * probe7 cached reflective Method lookups, which dropped a full widget tree
 * walk from ~10ms to ~1ms. At that cost the scan can simply run at 100ms, so a
 * newly created canvas is caught within a few frames and the border is barely
 * perceptible.
 *
 * The interval can also be retuned at runtime by writing a number of
 * milliseconds into TUNE_FILE, without recompiling or re-injecting.
 *
 * options: log=/path/to/log;scan=ms
 */
public final class BorderFix {

    private static final String DEFAULT_LOG = "/lge/app_rw/borderfix/agent.log";
    private static final String TUNE_FILE = "/lge/app_rw/borderfix/scan.ms";
    private static final long DEFAULT_SCAN_MS = 100L;
    private static final long MIN_SCAN_MS = 30L;
    private static final int COST_SAMPLES = 600;   // ~1 minute at 100ms

    private static ClassLoader cl;
    private static Object ed;
    private static String logPath = DEFAULT_LOG;
    private static long scanMs = DEFAULT_SCAN_MS;
    private static volatile boolean installed = false;

    /** class -> method name + arity -> Method */
    private static final Map<String, Method> METHOD_CACHE = new HashMap<String, Method>();

    private BorderFix() {
    }

    public static void agentmain(String args, Instrumentation inst) throws Exception {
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
            log("v8 already installed, skip duplicate attach");
            return;
        }

        boolean found = false;
        ClassLoader nonNull = null;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (!c.getName().startsWith("de.vw.mib.")) continue;
            found = true;
            ClassLoader l = c.getClassLoader();
            if (l != null) {
                nonNull = l;
                break;
            }
        }
        cl = nonNull;
        if (!found) {
            log("v8 error=no_hmi_class");
            return;
        }

        ed = field("de.vw.mib.widgets.internal.ServiceManager", "eventDispatcher");
        if (ed == null) {
            ed = field("de.vw.mib.asl.framework.internal.framework.ServiceManager", "eventDispatcher");
        }
        if (ed == null) {
            log("v8 error=no_eventdispatcher");
            return;
        }

        installed = true;
        log("v8 installed loader=" + (cl == null ? "bootstrap" : cl.getClass().getName()));

        Thread t = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        });
        t.setDaemon(true);
        t.setName("border-fix-v8");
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

    private static void loop() {
        log("v8 watching scan=" + scanMs + "ms");

        boolean hadCanvas = false;
        int scans = 0;
        long stamp = tuneStampNow();
        long costSum = 0L;
        int costN = 0;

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
                            log("v8 scan retuned to " + scanMs + "ms");
                        }
                    }
                }

                long t0 = System.nanoTime();
                int[] r = scan();
                long costUs = (System.nanoTime() - t0) / 1000L;
                scans++;

                boolean hasCanvas = r[0] > 0;

                if (r[1] > 0) {
                    log("v8 patched canvas=" + r[0] + " changed=" + r[1] + " cost=" + costUs + "us");
                } else if (hasCanvas != hadCanvas) {
                    log("v8 canvas " + (hasCanvas ? "appeared" : "gone")
                            + " n=" + r[0] + " cost=" + costUs + "us");
                }
                hadCanvas = hasCanvas;

                costSum += costUs;
                costN++;
                if (scans % COST_SAMPLES == 0) {
                    log("v8 alive scans=" + scans + " canvas=" + r[0]
                            + " avgCost=" + (costSum / Math.max(1, costN)) + "us scan=" + scanMs + "ms");
                    costSum = 0L;
                    costN = 0;
                }

                Thread.sleep(scanMs);
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                log("v8 loop_error=" + t);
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
                        log("v8 walk_error=" + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("v8 scan_error=" + t);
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
                    log("v8 set mode " + mode + " -> " + after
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

        Method m = findMethod(ed.getClass(), "invoke", 1);
        if (m == null) {
            log("v8 error=no_dispatcher_invoke");
            return;
        }
        m.invoke(ed, w);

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