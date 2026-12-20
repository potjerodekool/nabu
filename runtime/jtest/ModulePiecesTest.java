import java.lang.management.ManagementFactory;
import java.util.prefs.Preferences;
import javax.management.ObjectName;
import javax.management.StandardMBean;

/* Preferences and the platform MBean server (#74), in modules other than java.base. */
public class ModulePiecesTest {
    public static void main(String[] args) throws Exception {
        System.out.println(Preferences.userRoot().node("nabu-test").get("missing", "default"));
        var server = ManagementFactory.getPlatformMBeanServer();
        var name = new ObjectName("nabu:type=Test");
        server.registerMBean(new StandardMBean((Runnable) () -> { }, Runnable.class), name);
        System.out.println(server.isRegistered(name));
        System.out.println(server.isRegistered(new ObjectName("java.lang:type=Memory")));
        System.out.println(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() > 0);
        System.out.println(ManagementFactory.getThreadMXBean().getThreadCount() > 0);
    }
}
