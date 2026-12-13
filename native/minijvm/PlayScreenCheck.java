package javax.microedition.lcdui;

public final class PlayScreenCheck {
    public static void main(String[] args) {
        System.setProperty("j2me.screen.width", "320");
        System.setProperty("j2me.screen.height", "480");
        Canvas canvas = new Canvas() { protected void paint(Graphics g) {} };
        if (canvas.getWidth() != 320 || canvas.getHeight() != 480) {
            throw new AssertionError("Canvas size before setCurrent");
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
