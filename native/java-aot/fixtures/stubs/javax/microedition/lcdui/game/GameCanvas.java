package javax.microedition.lcdui.game;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Graphics;
public abstract class GameCanvas extends Canvas {
    public static final int FIRE_PRESSED = 1 << 8;
    protected GameCanvas(boolean suppressKeyEvents) {}
    protected Graphics getGraphics() { throw new AssertionError(); }
    public int getKeyStates() { throw new AssertionError(); }
    public void flushGraphics() { throw new AssertionError(); }
    public void flushGraphics(int x, int y, int w, int h) { throw new AssertionError(); }
    protected void paint(Graphics g) {}
}
