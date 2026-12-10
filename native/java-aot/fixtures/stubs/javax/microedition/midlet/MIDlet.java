package javax.microedition.midlet;

/** Compile-time fixture only. Excluded from the guest JAR. */
public abstract class MIDlet {
    protected MIDlet() {}
    protected abstract void startApp();
    protected abstract void pauseApp();
    protected abstract void destroyApp(boolean unconditional);
    public final String getAppProperty(String name) { throw new AssertionError(); }
    public final void notifyDestroyed() { throw new AssertionError(); }
}
