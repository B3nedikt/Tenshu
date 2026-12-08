package app.tenshu.control.lifecycle.sni;

import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.messages.DBusSignal;

/**
 * The methods and signals of {@code org.kde.StatusNotifierItem} that a tray host calls. The item's
 * properties are served through {@code org.freedesktop.DBus.Properties} on the same object.
 *
 * Java, not Kotlin: dbus-java derives each D-Bus signature from the reflected generic types, and
 * Kotlin's declaration-site variance turns {@code Map<String, Variant<*>>} into a wildcard type it
 * cannot map.
 */
@DBusInterfaceName("org.kde.StatusNotifierItem")
public interface StatusNotifierItemInterface extends DBusInterface {
    void ContextMenu(int x, int y);

    void Activate(int x, int y);

    void SecondaryActivate(int x, int y);

    void Scroll(int delta, String orientation);

    final class NewIcon extends DBusSignal {
        public NewIcon(String path) throws DBusException {
            super(path);
        }
    }

    final class NewTitle extends DBusSignal {
        public NewTitle(String path) throws DBusException {
            super(path);
        }
    }

    final class NewToolTip extends DBusSignal {
        public NewToolTip(String path) throws DBusException {
            super(path);
        }
    }
}
