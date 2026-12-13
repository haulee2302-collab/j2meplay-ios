package javax.microedition.lcdui;

/** Serializes LCDUI screens and applies edits on the MIDlet event thread. */
final class PlayScreen {
    private static native void present(String json);
    static native String poll();
    private static volatile int revision;
    private static long alertDeadline;

    private static StringBuilder quote(StringBuilder out, String value) {
        out.append('"');
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '"' || c == '\\') out.append('\\').append(c);
                else if (c < 32) {
                    String digits = "0123456789abcdef";
                    out.append("\\u00").append(digits.charAt(c >> 4)).append(digits.charAt(c & 15));
                } else out.append(c);
            }
        }
        return out.append('"');
    }

    private static void field(StringBuilder out, String text, int max, int constraints) {
        quote(out.append("{\"kind\":\"field\",\"text\":"), text);
        out.append(",\"max\":").append(max).append(",\"constraints\":").append(constraints).append('}');
    }

    private static void options(StringBuilder out, Choice choice) {
        out.append('[');
        for (int i = 0; i < choice.size(); i++) {
            if (i > 0) out.append(',');
            quote(out.append("{\"text\":"), choice.getString(i));
            out.append(",\"selected\":").append(choice.isSelected(i)).append('}');
        }
        out.append(']');
    }

    static synchronized void show(Displayable screen) {
        int id = ++revision;
        alertDeadline = 0;
        if (screen instanceof Canvas) {
            present(null);
            return;
        }
        StringBuilder out = new StringBuilder("{\"id\":").append(id);
        quote(out.append(",\"title\":"), screen.getTitle());
        if (screen instanceof TextBox) {
            TextBox box = (TextBox) screen;
            out.append(",\"kind\":\"textbox\",\"items\":[");
            field(out, box.getString(), box.getMaxSize(), box.getConstraints());
            out.append(']');
        } else if (screen instanceof Form) {
            Form form = (Form) screen;
            out.append(",\"kind\":\"form\",\"items\":[");
            for (int i = 0; i < form.size(); i++) {
                if (i > 0) out.append(',');
                Item item = form.get(i);
                quote(out.append("{\"label\":"), item.getLabel());
                java.util.ArrayList<Command> itemCommands = item.getCommands();
                if (!itemCommands.isEmpty()) {
                    commands(out.append(",\"commands\":"), itemCommands);
                }
                out.append(",\"value\":");
                if (item instanceof TextField) {
                    TextField f = (TextField) item;
                    field(out, f.getString(), f.getMaxSize(), f.getConstraints());
                } else if (item instanceof ChoiceGroup) {
                    ChoiceGroup choice = (ChoiceGroup) item;
                    out.append("{\"kind\":\"choice\",\"type\":").append(choice.playChoiceType()).append(",\"options\":");
                    options(out, choice);
                    out.append('}');
                } else if (item instanceof Gauge) {
                    Gauge gauge = (Gauge) item;
                    out.append("{\"kind\":\"gauge\",\"value\":").append(gauge.getValue());
                    out.append(",\"max\":").append(gauge.getMaxValue()).append(",\"interactive\":").append(gauge.isInteractive()).append('}');
                } else {
                    quote(out.append("{\"kind\":\"text\",\"text\":"), item.getItemText()).append('}');
                }
                out.append('}');
            }
            out.append(']');
        } else if (screen instanceof List) {
            List list = (List) screen;
            out.append(",\"kind\":\"list\",\"type\":").append(list.playListType()).append(",\"options\":");
            options(out, list);
        } else if (screen instanceof Alert) {
            Alert alert = (Alert) screen;
            quote(out.append(",\"kind\":\"alert\",\"text\":"), alert.getString());
            if (alert.getTimeout() > 0 && alert.getCommands().size() <= 1) {
                alertDeadline = System.currentTimeMillis() + alert.getTimeout();
            }
        } else {
            out.append(",\"kind\":\"form\",\"items\":[]");
        }
        commands(out.append(",\"commands\":"), screen.getCommands());
        present(out.append('}').toString());
    }

    private static void commands(StringBuilder out, java.util.ArrayList<Command> commands) {
        out.append('[');
        for (int i = 0; i < commands.size(); i++) {
            if (i > 0) out.append(',');
            Command command = commands.get(i);
            quote(out.append("{\"label\":"), command.getLabel());
            out.append(",\"type\":").append(command.getCommandType()).append(",\"priority\":")
                .append(command.getPriority()).append('}');
        }
        out.append(']');
    }

    static void drain(final Display display) {
        String data;
        while ((data = poll()) != null) {
            final String event = data;
            display.callSerially(new Runnable() {
                public void run() { apply(display, event); }
            });
        }
        final int expires;
        synchronized (PlayScreen.class) {
            if (alertDeadline == 0 || System.currentTimeMillis() < alertDeadline) return;
            alertDeadline = 0;
            expires = revision;
        }
        display.callSerially(new Runnable() {
            public void run() {
                if (expires == revision && display.getCurrent() instanceof Alert) {
                    dismiss(display, (Alert) display.getCurrent());
                }
            }
        });
    }

    private static void dismiss(Display display, Alert alert) {
        if (alert.nextDisplayable != null) display.setCurrent(alert.nextDisplayable);
        else if (alert.getCommandListener() != null) {
            alert.getCommandListener().commandAction(Alert.DISMISS_COMMAND, alert);
        }
    }

    private static String constrain(String value, int constraints, int max) {
        if ((constraints & 0x20000) != 0) return null;
        if (max <= 0 || value.length() <= max) return value;
        int end = max;
        if (Character.isHighSurrogate(value.charAt(end - 1))) --end;
        return value.substring(0, end);
    }

    static void apply(Display display, String event) {
        // The final field may contain any text, including newlines.
        int a = event.indexOf('\n');
        int b = event.indexOf('\n', a + 1);
        int c = event.indexOf('\n', b + 1);
        if (a < 0 || b < 0 || c < 0) return;
        int id;
        int index;
        try {
            id = Integer.parseInt(event.substring(0, a));
            index = Integer.parseInt(event.substring(b + 1, c));
        } catch (NumberFormatException e) { return; }
        Displayable screen = display.getCurrent();
        if (id != revision || screen == null || screen instanceof Canvas) return;
        String kind = event.substring(a + 1, b);
        String value = event.substring(c + 1);
        if ("command".equals(kind)) {
            if (index < 0 && screen instanceof Alert) dismiss(display, (Alert) screen);
            else screen.fireCommandAction(index);
        } else if ("select".equals(kind) && screen instanceof List) {
            List list = (List) screen;
            if (index < 0 || index >= list.size()) return;
            if (list.playListType() == Choice.IMPLICIT) list.handleListSelect(index);
            else list.setSelectedIndex(index, !"0".equals(value));
        } else if ("text".equals(kind) && screen instanceof TextBox) {
            TextBox box = (TextBox) screen;
            String text = constrain(value, box.getConstraints(), box.getMaxSize());
            if (text != null) box.setString(text);
        } else if (screen instanceof Form) {
            Form form = (Form) screen;
            if (index < 0 || index >= form.size()) return;
            Item item = form.get(index);
            if ("text".equals(kind) && item instanceof TextField) {
                TextField f = (TextField) item;
                String text = constrain(value, f.getConstraints(), f.getMaxSize());
                if (text != null && !text.equals(f.getString())) {
                    f.setString(text);
                    f.notifyStateChanged();
                }
            } else if ("itemCommand".equals(kind)) {
                try { item.firePlayCommand(Integer.parseInt(value)); }
                catch (NumberFormatException ignored) { }
            } else if ("choice".equals(kind) && item instanceof ChoiceGroup) {
                ChoiceGroup choice = (ChoiceGroup) item;
                try {
                    int selected = Integer.parseInt(value);
                    int option = Math.abs(selected) - 1;
                    if (option >= 0 && option < choice.size()) {
                        choice.setSelectedIndex(option, selected > 0);
                        choice.notifyStateChanged();
                    }
                } catch (NumberFormatException ignored) { }
            } else if ("gauge".equals(kind) && item instanceof Gauge) {
                Gauge gauge = (Gauge) item;
                if (!gauge.isInteractive()) return;
                try {
                    gauge.setValue(Math.max(0, Math.min(gauge.getMaxValue(), Integer.parseInt(value))));
                    gauge.notifyStateChanged();
                } catch (NumberFormatException ignored) { }
            }
        }
    }
}
