import java.lang.management.ManagementFactory;
import java.util.prefs.Preferences;
import javax.management.ObjectName;
import javax.management.StandardMBean;

/* Preferences and the platform MBean server (#74), in modules other than java.base. */
public class ModulePiecesTest {
    public static void main(String[] args) throws Exception {
        var node = Preferences.userRoot().node("nabu-test");
        System.out.println(node.get("missing", "default"));
        if (!System.getProperty("os.name").startsWith("Mac")) {   // macOS stores preferences through native code
            node.put("key", "value");
            node.flush();
            System.out.println(node.get("key", "default"));
            node.remove("key");
        }
        var log = java.util.logging.Logger.getLogger("nabu");
        log.setUseParentHandlers(false);
        log.addHandler(new java.util.logging.StreamHandler(System.out, new java.util.logging.SimpleFormatter() {
            @Override public String format(java.util.logging.LogRecord r) { return r.getLevel() + " " + r.getMessage() + System.lineSeparator(); }
        }));
        log.info("closed at exit");
        var server = ManagementFactory.getPlatformMBeanServer();
        var name = new ObjectName("nabu:type=Test");
        server.registerMBean(new StandardMBean((Runnable) () -> { }, Runnable.class), name);
        System.out.println(server.isRegistered(name));
        System.out.println(server.isRegistered(new ObjectName("java.lang:type=Memory")));
        System.out.println(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() > 0);
        System.out.println(ManagementFactory.getThreadMXBean().getThreadCount() > 0);
    }
}
