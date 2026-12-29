package app.tenshu.control.lifecycle.sni;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.messages.DBusSignal;
import org.freedesktop.dbus.types.UInt32;
import org.freedesktop.dbus.types.Variant;

/**
 * What Control uses of {@code org.freedesktop.Notifications} (the Desktop Notifications
 * Specification, served by GNOME Shell, KDE Plasma and every common desktop): posting one
 * notification, and the signal that says its default action was clicked.
 */
@DBusInterfaceName("org.freedesktop.Notifications")
public interface FreedesktopNotificationsInterface extends DBusInterface {
    String BUS_NAME = "org.freedesktop.Notifications";
    String PATH = "/org/freedesktop/Notifications";

    UInt32 Notify(
        String appName,
        UInt32 replacesId,
        String appIcon,
        String summary,
        String body,
        List<String> actions,
        Map<String, Variant<?>> hints,
        int expireTimeout
    );

    class ActionInvoked extends DBusSignal {
        public final UInt32 id;
        public final String actionKey;

        public ActionInvoked(String path, UInt32 id, String actionKey) throws DBusException {
            super(path, id, actionKey);
            this.id = id;
            this.actionKey = actionKey;
        }
    }
}
