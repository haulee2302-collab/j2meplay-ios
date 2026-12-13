package javax.microedition.lcdui;

public final class VmIsolationCheck {
    private static String token;

    public static void main(String[] args) throws InterruptedException {
        if (token != null) throw new AssertionError("Shared guest static state");
        token = args[0];
        Display display = Display.getDisplay(null);
        TextBox box = new TextBox("VM " + token, "", 40, 0);
        display.setCurrent(box);
        String event = PlayScreen.poll();
        if (event == null) throw new AssertionError("Missing session input");
        PlayScreen.apply(display, event);
        if (!("session-" + token).equals(box.getString()) || PlayScreen.poll() != null) {
            throw new AssertionError("Input crossed session boundaries");
        }
        PlayScreen.show(box);
        int number = Integer.parseInt(token);
        int[] key = NativeBridge.pollInputEvent();
        int[] touch = NativeBridge.pollInputEvent();
        if (key == null || key[0] != 3 || key[3] != 48 + number ||
                touch == null || touch[0] != 0 || touch[1] != 19 + number || touch[2] != 39 + number ||
                NativeBridge.pollInputEvent() != null || NativeBridge.isStopRequested()) {
            throw new AssertionError("Key or touch crossed session boundaries");
        }
        int iterations = 6 + number * 3;
        for (int i = 0; i < iterations; i++) {
            if (!args[0].equals(token) || !token.equals(System.getProperty("j2meplay.test.session"))) {
                throw new AssertionError("Guest state crossed session boundaries");
            }
            Thread.sleep(25);
        }
        System.out.println("VM isolation OK " + token);
    }
}
