package app.tenshu.ui.window

import java.awt.GraphicsEnvironment
import java.awt.Toolkit

/**
 * Gives a Linux app's windows a class of their own, so the desktop can tie a window to the app's
 * launcher (`docs/proposals/desktop-linux-port.md` §13.4).
 *
 * AWT's X11 toolkit names every window of a process after the class at the bottom of the stack of
 * **the thread that first touches the toolkit**, with its dots turned into dashes. Left alone that
 * thread is a worker, and every Tenshu app's windows read `java-lang-Thread`: GNOME then matches
 * none of them to a desktop entry, shows a generic icon, and groups all the apps as one.
 *
 * ⚠⚠ So [claim] is the **first statement of `main`, on the main thread**, where the bottom of the
 * stack is the app's own main class. Called later, or from another thread, it does nothing useful
 * and nothing says so. The class the windows get is [of] the main class, and the app's desktop entry
 * names the same in `StartupWMClass` (`scripts/linux-package.sh` refuses a package where they differ).
 */
object LinuxWindowClass {

    /**
     * Touches the toolkit from this thread. A no-op off Linux and where there is no display.
     *
     * ⚠ A failure is reported, not thrown: with a display that is named but cannot be reached, every
     * later use of AWT fails with `NoClassDefFoundError`, and this first failure is the only one that
     * says why.
     */
    fun claim(
        osName: String = System.getProperty("os.name").orEmpty(),
        touchToolkit: () -> Unit = { if (!GraphicsEnvironment.isHeadless()) Toolkit.getDefaultToolkit() },
    ) {
        if (!osName.startsWith("Linux", ignoreCase = true)) return
        runCatching(touchToolkit).onFailure {
            System.err.println("LinuxWindowClass: the toolkit could not be started (${it::class.simpleName}: ${it.message})")
        }
    }

    /** The window class AWT derives for an app whose main class is [mainClass]. */
    fun of(mainClass: String): String = mainClass.replace('.', '-')
}
