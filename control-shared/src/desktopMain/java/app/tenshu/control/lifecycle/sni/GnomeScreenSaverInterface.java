package app.tenshu.control.lifecycle.sni;

import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;

/** GNOME Shell's screen shield: the blank screen and the lock screen. */
@DBusInterfaceName("org.gnome.ScreenSaver")
public interface GnomeScreenSaverInterface extends DBusInterface {
    boolean GetActive();
}
