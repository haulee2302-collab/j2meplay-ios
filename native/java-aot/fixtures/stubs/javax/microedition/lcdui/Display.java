package javax.microedition.lcdui;
import javax.microedition.midlet.MIDlet;
public final class Display {
    public static Display getDisplay(MIDlet midlet) { throw new AssertionError(); }
    public void callSerially(Runnable task) { throw new AssertionError(); }
    public void setCurrent(Displayable displayable) { throw new AssertionError(); }
}
