package app.tenshu.control.lifecycle.sni;

import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.messages.DBusSignal;

/**
 * What an item uses of {@code org.kde.StatusNotifierWatcher}: the call that registers it, and the
 * two signals that say a host (the thing that draws items) came or went. Whether one is there now
 * is the watcher's {@code IsStatusNotifierHostRegistered} property.
 */
@DBusInterfaceName("org.kde.StatusNotifierWatcher")
public interface StatusNotifierWatcherInterface extends DBusInterface {
    String HOST_REGISTERED_PROPERTY = "IsStatusNotifierHostRegistered";

    void RegisterStatusNotifierItem(String service);

    class StatusNotifierHostRegistered extends DBusSignal {
        public StatusNotifierHostRegistered(String path) throws DBusException {
            super(path);
        }
    }

    class StatusNotifierHostUnregistered extends DBusSignal {
        public StatusNotifierHostUnregistered(String path) throws DBusException {
            super(path);
        }
    }
}
