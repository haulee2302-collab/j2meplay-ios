package javax.microedition.lcdui;

public final class PlayScreenCheck {
    public static void main(String[] args) {
        System.setProperty("j2me.screen.width", "320");
        System.setProperty("j2me.screen.height", "480");
        final int[] draws = {0};
        Canvas canvas = new Canvas() {
            protected void paint(Graphics g) {
                int draw = draws[0]++;
                if (draw == 0) {
                    if (g.getClipX() != 0 || g.getClipY() != 0 ||
                            g.getClipWidth() != 320 || g.getClipHeight() != 480) {
                        throw new AssertionError("First frame must cover the whole viewport");
                    }
                    repaint(10, 20, 30, 40);
                    repaint(20, 30, 40, 50);
                } else if (g.getClipX() != 10 || g.getClipY() != 20 ||
                        g.getClipWidth() != 50 || g.getClipHeight() != 60) {
                    throw new AssertionError("Dirty regions must be merged across frames");
                }
            }
        };
        if (canvas.getWidth() != 320 || canvas.getHeight() != 480) {
            throw new AssertionError("Canvas size before setCurrent");
        }
        canvas.doPaint();
        canvas.serviceRepaints();
        canvas.doPaint();
        if (draws[0] != 2) throw new AssertionError("Repaint during paint was lost or drawn twice");
        PlayFrameClock clock = new PlayFrameClock();
        clock.begin(1000000000L, 60);
        if (clock.remaining(1010000000L, 60) != 6666666L ||
                clock.remaining(1010000000L, 30) != 0 ||
                clock.remaining(1010000000L, 0) != 0) {
            throw new AssertionError("Frame deadline did not respect the configured FPS");
        }
        clock.begin(1100000000L, 60);
        if (clock.remaining(1100000000L, 60) != 16666666L) {
            throw new AssertionError("Long stalls must not trigger catch-up frames");
        }
        Display display = Display.getDisplay(null);
        TextBox text = new TextBox("Login", "", 50, TextField.PASSWORD);
        display.setCurrent(text);
        PlayScreen.apply(display, PlayScreen.poll());
        if (!"Mật khẩu\nDòng 2".equals(text.getString())) {
            throw new AssertionError("Textbox contained unexpected text");
        }
        Form form = new Form("Account");
        TextField field = new TextField("Email", "", 40, TextField.EMAILADDR);
        form.append(field);
        display.setCurrent(form);
        PlayScreen.apply(display, PlayScreen.poll());
        if (!"email".equals(field.getString())) throw new AssertionError("Form input");
        List list = new List("Servers", Choice.EXCLUSIVE);
        list.append("1", null);
        list.append("2", null);
        list.addCommand(new Command("OK", Command.OK, 0));
        list.setCommandListener(new CommandListener() {
            public void commandAction(Command command, Displayable source) {
                if (list.getSelectedIndex() != 1) throw new AssertionError("List selection");
                display.setCurrent(new Alert("MIDP input verified"));
            }
        });
        display.setCurrent(list);
        PlayScreen.apply(display, PlayScreen.poll());
        PlayScreen.apply(display, PlayScreen.poll());
    }
}
