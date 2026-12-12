import javax.microedition.midlet.MIDlet;

public final class LifecycleCheck extends MIDlet {
    protected void startApp() {
        if (!"Lifecycle Check".equals(getAppProperty("MIDlet-Name"))) {
            throw new AssertionError("MIDlet manifest not available");
        }
        notifyDestroyed();
    }

    protected void pauseApp() {
        throw new AssertionError("MIDlet already requested destruction");
    }

    protected void destroyApp(boolean unconditional) {
        if (!unconditional) {
            throw new AssertionError("Expected immediate destruction");
        }
    }
}
