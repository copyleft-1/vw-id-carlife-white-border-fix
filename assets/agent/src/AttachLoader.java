package carplay.loader;

import com.sun.tools.attach.VirtualMachine;

import java.io.File;

/**
 * Minimal JDK Attach helper: connect to a running JVM and load an agent jar
 * into it. Used by the border-fix boot script to inject the resident agent
 * into the HMI process without restarting it.
 *
 * usage: AttachLoader --pid <pid> --agent <jar> [--options k=v;k=v]
 */
public final class AttachLoader {

    private AttachLoader() {
    }

    public static void main(String[] args) {
        String pid = null;
        String agent = null;
        String options = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--pid".equals(a) && i + 1 < args.length) {
                pid = args[++i];
            } else if ("--agent".equals(a) && i + 1 < args.length) {
                agent = args[++i];
            } else if ("--options".equals(a) && i + 1 < args.length) {
                options = args[++i];
            } else if ("--help".equals(a) || "-h".equals(a)) {
                usage();
                System.exit(0);
            }
        }

        if (pid == null || pid.isEmpty() || agent == null || agent.isEmpty()) {
            usage();
            System.exit(2);
        }

        File jar = new File(agent);
        if (!jar.isFile()) {
            System.err.println("ERROR: agent jar not found: " + jar.getAbsolutePath());
            System.exit(3);
        }

        VirtualMachine vm = null;
        try {
            vm = VirtualMachine.attach(pid);
            vm.loadAgent(jar.getAbsolutePath(), options == null ? "" : options);
            System.out.println("OK: agent loaded into pid " + pid + " (" + jar.getName() + ")");
        } catch (Throwable t) {
            System.err.println("ERROR: attach failed for pid " + pid);
            System.err.println("  " + t.getClass().getName() + ": " + t.getMessage());
            System.err.println("  hint: the target JVM must allow attach; check pid and");
            System.err.println("        that /tmp is writable and the AttachListener can start.");
            System.exit(1);
        } finally {
            if (vm != null) {
                try {
                    vm.detach();
                } catch (Throwable ignore) {
                    // nothing to do
                }
            }
        }
    }

    private static void usage() {
        System.err.println("usage: AttachLoader --pid <pid> --agent <jar> [--options k=v;k=v]");
    }
}