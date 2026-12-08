package app.tenshu.control.lifecycle.sni;

import java.util.List;
import org.freedesktop.dbus.Struct;
import org.freedesktop.dbus.annotations.Position;

/** {@code (iiay)}: one icon size as ARGB32 pixels in network byte order. */
public final class IconPixmap extends Struct {
    /** D-Bus signature of the {@code IconPixmap} property. */
    public static final String LIST_SIGNATURE = "a(iiay)";

    @Position(0)
    public final int width;
    @Position(1)
    public final int height;
    @Position(2)
    public final byte[] argb;

    public IconPixmap(int width, int height, byte[] argb) {
        this.width = width;
        this.height = height;
        this.argb = argb;
    }

    /** {@code (sa(iiay)ss)}: icon name, icon pixmaps, title, text. */
    public static final class ToolTip extends Struct {
        public static final String SIGNATURE = "(sa(iiay)ss)";

        @Position(0)
        public final String iconName;
        @Position(1)
        public final List<IconPixmap> icon;
        @Position(2)
        public final String title;
        @Position(3)
        public final String text;

        public ToolTip(String iconName, List<IconPixmap> icon, String title, String text) {
            this.iconName = iconName;
            this.icon = icon;
            this.title = title;
            this.text = text;
        }
    }
}
