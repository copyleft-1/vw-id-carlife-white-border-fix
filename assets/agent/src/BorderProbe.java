package probe2;

import java.io.File;
import java.io.FileWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Read-only probe for Canvas border parameters in the VW MIB HMI widget tree.
 * Pure reflection: no compile-time dependency on de.vw.mib classes.
 *
 * options: status=/path/to/file;apply=0|1;dumpall=0|1
 */
public final class BorderProbe {

    private static ClassLoader cl;
    private static Object ed;
    private static String status = "/tmp/border-probe.status";
    private static boolean apply = false;
    private static boolean dumpAll = false;

    private BorderProbe() {
    }

    public static void agentmain(String args, Instrumentation inst) throws Exception {
        if (args != null) {
            for (String kv : args.split(";")) {
                int i = kv.indexOf('=');
                if (i <= 0) continue;
                String k = kv.substring(0, i).trim();
                String v = kv.substring(i + 1).trim();
                if ("status".equals(k)) status = v;
                else if ("apply".equals(k)) apply = "1".equals(v);
                else if ("dumpall".equals(k)) dumpAll = "1".equals(v);
            }
        }

        final StringBuilder log = new StringBuilder();
        log.append("info=probe_version=2\n");
        try {
            // HMI jars live on -Xbootclasspath/a, so their loader is the bootstrap
            // loader and getClassLoader() returns null. That is a valid state.
            boolean found = false;
            ClassLoader nonNull = null;
            int hmiCount = 0;
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (!c.getName().startsWith("de.vw.mib.")) continue;
                found = true;
                hmiCount++;
                ClassLoader l = c.getClassLoader();
                if (l != null) {
                    nonNull = l;
                    break;
                }
            }
            cl = nonNull;
            log.append("info=hmi_classes_seen=").append(hmiCount)
                    .append(" loader=").append(cl == null ? "bootstrap" : cl.getClass().getName())
                    .append('\n');
            if (!found) {
                log.append("error=no_hmi_classloader\n");
            } else {
                ed = field("de.vw.mib.widgets.internal.ServiceManager", "eventDispatcher");
                if (ed == null) ed = field("de.vw.mib.asl.framework.internal.framework.ServiceManager", "eventDispatcher");
                if (ed == null) {
                    log.append("error=no_eventdispatcher\n");
                    for (Class<?> c : inst.getAllLoadedClasses()) {
                        String n = c.getName();
                        if (n.endsWith("ServiceManager")) log.append("candidate=").append(n).append('\n');
                    }
                } else {
                    final StringBuilder out = log;
                    runOnUi(new Runnable() {
                        public void run() {
                            try {
                                walk(out);
                            } catch (Throwable t) {
                                out.append("error=").append(t).append('\n');
                            }
                        }
                    });
                }
            }
        } catch (Throwable t) {
            log.append("error=").append(t).append('\n');
        }

        write(status, log.toString());
    }

    private static void walk(StringBuilder out) throws Exception {
        Object screen = screen();
        if (screen == null) {
            out.append("error=no_screen\n");
            return;
        }
        Class<?> containerModel = loadClass("de.vw.mib.widgets.models.ContainerModel", false);
        if (containerModel == null) {
            out.append("note=ContainerModel_not_found\n");
        }
        Class<?> canvasModel = loadClass("de.vw.mib.widgets.models.CanvasModel", false);
        if (canvasModel == null) {
            out.append("note=CanvasModel_not_found\n");
        }

        ArrayDeque<Object> q = new ArrayDeque<Object>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
        q.add(screen);
        int visited = 0;
        int hits = 0;
        List<String> names = new ArrayList<String>();

        while (!q.isEmpty() && visited < 30000) {
            Object n = q.poll();
            if (n == null || seen.put(n, Boolean.TRUE) != null) continue;
            visited++;

            String nm = safeName(n);
            String cn = n.getClass().getName();
            boolean isCanvas = (canvasModel != null && canvasModel.isInstance(n))
                    || cn.endsWith(".Canvas") || cn.contains("Canvas");
            boolean interesting = isCanvas || "Canvas".equals(nm) || "Canvas_Container".equals(nm)
                    || "CanvasMask".equals(nm) || "CARLIFE_MAIN".equals(nm)
                    || "Carlife_Blackscreen".equals(nm) || "CARPLAY_MAIN".equals(nm)
                    || "Carplay_Blackscreen".equals(nm) || "AppConnectBackground".equals(nm);

            if (dumpAll) {
                names.add(nm + " | " + cn);
            }

            if (interesting) {
                hits++;
                out.append("== ").append(nm).append(" | ").append(cn).append('\n');
                out.append("   bounds=").append(num(call(n, "get_x"))).append(',')
                        .append(num(call(n, "get_y"))).append(',')
                        .append(num(call(n, "get_width"))).append(',')
                        .append(num(call(n, "get_height")))
                        .append(" vis=").append(bool(call(n, "is_visible")))
                        .append(" pvis=").append(bool(call(n, "areParentsVisible")))
                        .append(" canvasModel=").append(canvasModel != null && canvasModel.isInstance(n))
                        .append('\n');
                dumpBorder(out, n);
                if (apply && canvasModel != null && canvasModel.isInstance(n)) {
                    out.append("   APPLY set_borderImageMode(-1) -> ")
                            .append(String.valueOf(callWithInt(n, "set_borderImageMode", -1)))
                            .append('\n');
                }
            }

            if (containerModel != null && containerModel.isInstance(n)) {
                Object kids = call(n, "getChildren");
                if (kids instanceof Object[]) {
                    for (Object k : (Object[]) kids) {
                        if (k != null) q.add(k);
                    }
                }
            }
        }

        out.append("summary visited=").append(visited).append(" hits=").append(hits).append('\n');
        if (dumpAll) {
            for (String s : names) out.append("node | ").append(s).append('\n');
        }
    }

    /** Dump every zero-arg get* method whose name mentions border/corner/frame/mask. */
    private static void dumpBorder(StringBuilder out, Object n) {
        Method[] ms = n.getClass().getMethods();
        int found = 0;
        for (Method m : ms) {
            String mn = m.getName();
            if (m.getParameterTypes().length != 0) continue;
            String low = mn.toLowerCase();
            if (!(low.contains("border") || low.contains("corner") || low.contains("frame")
                    || low.contains("stroke") || low.contains("mask"))) continue;
            try {
                m.setAccessible(true);
                Object v = m.invoke(n);
                out.append("   ").append(mn).append(" = ").append(fmt(v)).append('\n');
                found++;
            } catch (Throwable t) {
                out.append("   ").append(mn).append(" = <err ").append(t.getClass().getSimpleName()).append(">\n");
            }
        }
        if (found == 0) out.append("   (no border-ish getters)\n");
    }

    private static String fmt(Object v) {
        if (v == null) return "null";
        String s = String.valueOf(v);
        if (s.length() > 120) s = s.substring(0, 120) + "...";
        return s + " [" + v.getClass().getSimpleName() + "]";
    }

    private static void runOnUi(final Runnable r) throws Exception {
        final CountDownLatch l = new CountDownLatch(1);
        Runnable w = new Runnable() {
            public void run() {
                try {
                    r.run();
                } catch (Throwable t) {
                    // ignore
                } finally {
                    l.countDown();
                }
            }
        };
        Method m = ed.getClass().getMethod("invoke", Runnable.class);
        m.setAccessible(true);
        m.invoke(ed, w);
        l.await(10, TimeUnit.SECONDS);
    }

    private static Object screen() {
        try {
            Object bc = field("de.vw.mib.widgets.internal.ServiceManager", "bundleContext");
            if (bc == null) bc = field("de.vw.mib.asl.framework.internal.framework.ServiceManager", "bundleContext");
            if (bc == null) return null;
            Object ref = call(bc, "getServiceReference", new Object[]{"de.vw.mib.desktop.DesktopManager"});
            if (ref == null) return null;
            Object dm = call(bc, "getService", new Object[]{ref});
            try {
                return call(dm, "getScreen");
            } finally {
                try {
                    call(bc, "ungetService", new Object[]{ref});
                } catch (Throwable t) {
                    // ignore
                }
            }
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

    /** Try the HMI loader, then our own, then the thread context loader. */
    private static Class<?> loadClass(String name, boolean init) {
        ClassLoader[] ls = new ClassLoader[]{cl, BorderProbe.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()};
        for (ClassLoader l : ls) {
            try {
                return Class.forName(name, init, l);
            } catch (Throwable t) {
                // try next
            }
        }
        return null;
    }

    private static Object call(Object t, String m) {
        return call(t, m, new Object[0]);
    }

    private static Object call(Object t, String m, Object[] a) {
        if (t == null) return null;
        Method[] ms = t.getClass().getMethods();
        for (Method x : ms) {
            if (!x.getName().equals(m)) continue;
            if (x.getParameterTypes().length != a.length) continue;
            try {
                x.setAccessible(true);
                return x.invoke(t, a);
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }

    private static Object callWithInt(Object t, String m, int v) {
        if (t == null) return null;
        for (Method x : t.getClass().getMethods()) {
            if (!x.getName().equals(m)) continue;
            Class<?>[] pt = x.getParameterTypes();
            if (pt.length != 1) continue;
            try {
                x.setAccessible(true);
                return x.invoke(t, Integer.valueOf(v));
            } catch (Throwable e) {
                return "err:" + e.getClass().getSimpleName();
            }
        }
        return "no_such_method";
    }

    private static String safeName(Object n) {
        try {
            Object v = call(n, "get_name");
            return v == null ? "" : String.valueOf(v);
        } catch (Throwable t) {
            return "";
        }
    }

    private static int num(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : -99999;
    }

    private static boolean bool(Object o) {
        return Boolean.TRUE.equals(o);
    }

    private static void write(String path, String text) {
        try {
            File f = new File(path);
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            FileWriter w = new FileWriter(f, false);
            try {
                w.write(text);
            } finally {
                w.close();
            }
        } catch (Throwable t) {
            // nowhere to report to
        }
    }
}