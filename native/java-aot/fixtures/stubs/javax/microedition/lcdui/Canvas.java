package javax.microedition.lcdui;
public abstract class Canvas extends Displayable {
    protected abstract void paint(Graphics g);
    protected void showNotify() {}
    protected void hideNotify() {}
    protected void sizeChanged(int w, int h) {}
    protected void keyPressed(int key) {}
    protected void pointerPressed(int x, int y) {}
    public int getWidth() { throw new AssertionError(); }
    public int getHeight() { throw new AssertionError(); }
    public void repaint() { throw new AssertionError(); }
}
