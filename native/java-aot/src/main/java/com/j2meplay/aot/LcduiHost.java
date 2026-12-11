package com.j2meplay.aot;

import java.io.IOException;
import java.util.*;

/** Per-session MIDP high-level display state and guest command dispatch. */
final class LcduiHost {
    static final String P = "javax/microedition/lcdui/";
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList(
            "Displayable", "Screen", "Form", "List", "TextBox", "Alert", "AlertType",
            "Command", "CommandListener", "Item", "ItemStateListener", "ItemCommandListener",
            "TextField", "StringItem", "ChoiceGroup", "Choice", "Ticker", "Font"));
    private static final CoreHost.Ref SELECT = new CoreHost.Ref(P + "Command", new Command("Select", 4, 0));
    interface Callback { void call(Object listener, String name, String desc, Object... args) throws IOException; }
    private final Callback callback;
    LcduiHost(Callback callback) { this.callback = callback; }
    static boolean supports(String type) { return type != null && type.startsWith(P) && TYPES.contains(type.substring(P.length())); }
    static boolean assignable(String source, String target) {
        if (source.equals(target)) return true;
        if (!supports(source) || !supports(target)) return false;
        String s = source.substring(P.length()), t = target.substring(P.length());
        if (Arrays.asList("Form","List","TextBox","Alert").contains(s))
            return t.equals("Screen") || t.equals("Displayable") || (s.equals("List") && t.equals("Choice"));
        if (s.equals("Screen")) return t.equals("Displayable");
        if (Arrays.asList("TextField","StringItem","ChoiceGroup").contains(s))
            return t.equals("Item") || (s.equals("ChoiceGroup") && t.equals("Choice"));
        return false;
    }
    static Object field(String owner, String name) {
        if (owner.equals(P + "List") && name.equals("SELECT_COMMAND")) return SELECT;
        if (owner.equals(P + "AlertType") && Arrays.asList("INFO","WARNING","ERROR","ALARM","CONFIRMATION").contains(name))
            return new CoreHost.Ref(owner, name);
        if (owner.equals(P + "Alert") && name.equals("FOREVER")) return -2;
        throw new NoSuchFieldError(owner + "." + name);
    }
    static final class Command {
        final String label; final int type, priority;
        Command(String label, int type, int priority) { this.label = label; this.type = type; this.priority = priority; }
    }
    static final class State {
        final String kind;
        String title = "", text = "";
        int max = 1024, constraints, choiceType, focus, timeout = -2;
        Object listener, itemListener, ticker, next, select = SELECT;
        final ArrayList<Object> items = new ArrayList<>(), commands = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        final ArrayList<MidpImage> images = new ArrayList<>();
        final BitSet selected = new BitSet();
        State(String kind) { this.kind = kind; }
    }
    private static int n(Object o) { return ((Number)o).intValue(); }
    private static String str(Object o) { return o == null ? "" : CoreHost.string(o); }
    private static State state(Object o) { return (State)CoreHost.value(o); }
    private static String cut(String s, int max) { return s.substring(0, Math.min(max, s.length())); }
    private static int append(State s, String label, MidpImage image) {
        if (s.labels.size() >= 2048) throw new IllegalStateException("Choice limit");
        int i = s.labels.size(); s.labels.add(label); s.images.add(image);
        if (i == 0 && s.choiceType != 2) s.selected.set(0);
        return i;
    }
    Object invoke(String owner, String key, CoreHost.Ref ref, Object[] a) throws IOException {
        String kind = owner.substring(P.length());
        if (kind.equals("Font")) return MidpFont.invoke(key, ref, a);
        if (kind.equals("Command")) {
            if (key.startsWith("<init>")) {
                int i = a.length - 2;
                ref.value = new Command(str(a[0]), n(a[i]), n(a[i+1])); return null;
            }
            Command c = (Command)ref.value;
            switch (key) {
                case "getLabel()Ljava/lang/String;": case "getLongLabel()Ljava/lang/String;": return c.label;
                case "getCommandType()I": return c.type;
                case "getPriority()I": return c.priority;
            }
        }
        if (key.startsWith("<init>")) {
            State s = new State(kind); ref.value = s;
            if (a.length > 0) s.title = str(a[0]);
            switch (kind) {
                case "TextField": case "TextBox":
                    s.max = n(a[2]); if (s.max <= 0 || s.max > 65536) throw new IllegalArgumentException("Text size");
                    s.constraints = n(a[3]); s.text = cut(str(a[1]), s.max); break;
                case "StringItem": case "Alert": if (a.length > 1) s.text = str(a[1]); break;
                case "Ticker": s.text = s.title; break;
                case "Form":
                    if (a.length > 1 && a[1] != null) Collections.addAll(s.items, GuestVm.referenceValues(a[1]));
                    break;
                case "ChoiceGroup": case "List":
                    s.choiceType = n(a[1]);
                    if (a.length > 2 && a[2] != null) {
                        Object[] labels = GuestVm.referenceValues(a[2]);
                        Object[] images = a[3] == null ? null : GuestVm.referenceValues(a[3]);
                        for (int i = 0; i < labels.length; i++) append(s, str(labels[i]), images == null ? null : (MidpImage)images[i]);
                    }
                    break;
            }
            return null;
        }
        if (ref == null) throw new NoSuchMethodError(owner + "." + key);
        if (ref.value == null) ref.value = new State(kind);
        State s = state(ref);
        switch (key) {
            case "getTitle()Ljava/lang/String;": case "getLabel()Ljava/lang/String;": return s.title;
            case "setTitle(Ljava/lang/String;)V": case "setLabel(Ljava/lang/String;)V": s.title = str(a[0]); return null;
            case "getString()Ljava/lang/String;": case "getText()Ljava/lang/String;": return s.text;
            case "setString(Ljava/lang/String;)V": case "setText(Ljava/lang/String;)V": s.text = cut(str(a[0]), s.max); return null;
            case "setConstraints(I)V": s.constraints = n(a[0]); return null;
            case "getConstraints()I": return s.constraints;
            case "getMaxSize()I": return s.max;
            case "setMaxSize(I)I": if (n(a[0]) <= 0 || n(a[0]) > 65536) throw new IllegalArgumentException(); s.max = n(a[0]); s.text = cut(s.text,s.max); return s.max;
            case "getCaretPosition()I": return s.text.length();
            case "addCommand(Ljavax/microedition/lcdui/Command;)V":
                if (!s.commands.contains(a[0])) s.commands.add(a[0]); return null;
            case "removeCommand(Ljavax/microedition/lcdui/Command;)V": s.commands.remove(a[0]); return null;
            case "setCommandListener(Ljavax/microedition/lcdui/CommandListener;)V": s.listener = a[0]; return null;
            case "setItemStateListener(Ljavax/microedition/lcdui/ItemStateListener;)V": s.itemListener = a[0]; return null;
            case "setTicker(Ljavax/microedition/lcdui/Ticker;)V": s.ticker = a[0]; return null;
            case "getTicker()Ljavax/microedition/lcdui/Ticker;": return s.ticker;
            case "setSelectCommand(Ljavax/microedition/lcdui/Command;)V": s.select = a[0]; return null;
            case "setTimeout(I)V": s.timeout = n(a[0]); return null;
            case "getTimeout()I": return s.timeout;
            case "size()I": return s.kind.equals("Form") ? s.items.size() : s.kind.equals("TextBox") || s.kind.equals("TextField") ? s.text.length() : s.labels.size();
            case "append(Ljava/lang/String;)I":
                CoreHost.Ref item = new CoreHost.Ref(P + "StringItem", new State("StringItem"));
                state(item).text = str(a[0]); s.items.add(item); return s.items.size()-1;
            case "append(Ljavax/microedition/lcdui/Item;)I": s.items.add(a[0]); return s.items.size()-1;
            case "insert(ILjavax/microedition/lcdui/Item;)V": s.items.add(n(a[0]),a[1]); return null;
            case "set(ILjavax/microedition/lcdui/Item;)V": s.items.set(n(a[0]),a[1]); return null;
            case "get(I)Ljavax/microedition/lcdui/Item;": return s.items.get(n(a[0]));
            case "append(Ljava/lang/String;Ljavax/microedition/lcdui/Image;)I": return append(s,str(a[0]),(MidpImage)a[1]);
            case "getString(I)Ljava/lang/String;": return s.labels.get(n(a[0]));
            case "getImage(I)Ljavax/microedition/lcdui/Image;": return s.images.get(n(a[0]));
            case "getSelectedIndex()I": return s.choiceType == 2 ? -1 : s.selected.nextSetBit(0);
            case "isSelected(I)Z": s.labels.get(n(a[0])); return s.selected.get(n(a[0])) ? 1 : 0;
            case "setSelectedIndex(IZ)V":
                s.labels.get(n(a[0]));
                if (n(a[1]) != 0) { if (s.choiceType != 2) s.selected.clear(); s.selected.set(n(a[0])); }
                else if (s.choiceType == 2) s.selected.clear(n(a[0]));
                return null;
            case "getSelectedFlags([Z)I": {
                boolean[] flags = (boolean[])a[0];
                if (flags.length < s.labels.size()) throw new IllegalArgumentException();
                for (int i = 0; i < flags.length; i++) flags[i] = i < s.labels.size() && s.selected.get(i);
                return s.selected.cardinality();
            }
            case "deleteAll()V": s.items.clear(); s.labels.clear(); s.images.clear(); s.selected.clear(); s.focus=0; return null;
            case "delete(I)V":
                int index = n(a[0]);
                if (s.kind.equals("Form")) s.items.remove(index);
                else { s.labels.remove(index); s.images.remove(index); for (int i=index; i<s.labels.size(); i++) s.selected.set(i,s.selected.get(i+1)); s.selected.clear(s.labels.size()); if (s.choiceType!=2 && !s.labels.isEmpty() && s.selected.isEmpty()) s.selected.set(0); }
                return null;
        }
        throw new NoSuchMethodError(owner + "." + key);
    }
    private static void fill(MidpGraphics g,int color,int x,int y,int w,int h) {
        g.invoke("setColor(I)V",new Object[]{color}); g.invoke("fillRect(IIII)V",new Object[]{x,y,w,h});
    }
    private static void text(MidpGraphics g,String value,int color,int x,int y) {
        g.invoke("setColor(I)V",new Object[]{color}); g.invoke("drawString(Ljava/lang/String;III)V",new Object[]{value,x,y,20});
    }
    private static List<Object> commands(State s) {
        ArrayList<Object> commands = new ArrayList<>(s.commands);
        Collections.sort(commands, new Comparator<Object>() {
            @Override public int compare(Object a, Object b) {
                return Integer.compare(((Command)CoreHost.value(a)).priority,
                        ((Command)CoreHost.value(b)).priority);
            }
        });
        return commands;
    }
    void render(State s, MidpGraphics g) {
        fill(g,0xf5f5f5,0,0,g.width,g.height);
        fill(g,0x163b65,0,0,g.width,23); text(g,s.title,0xffffff,4,4);
        int y=26;
        if (s.kind.equals("Form")) {
            int start=Math.max(0,s.focus-(g.height-52)/32+1);
            for (int i=start; i<s.items.size() && y<g.height-25; i++,y+=32) {
                Object item=s.items.get(i); if (!(item instanceof CoreHost.Ref)) continue;
                State v=state(item);
                if (i==s.focus) fill(g,0xd9e8ff,0,y,g.width,30);
                text(g,v.title,0x333333,4,y);
                String value=v.kind.equals("ChoiceGroup") && v.selected.nextSetBit(0)>=0 ? v.labels.get(v.selected.nextSetBit(0)) : v.text;
                if ((v.constraints & 0x10000)!=0) value=mask(value);
                text(g,value,0x111111,4,y+14);
            }
        } else if (s.kind.equals("List")) {
            int start=Math.max(0,s.focus-(g.height-52)/20+1);
            for (int i=start;i<s.labels.size() && y<g.height-25;i++,y+=20) {
                if (i==s.focus) fill(g,0xd9e8ff,0,y,g.width,19);
                text(g,(s.selected.get(i) ? "* " : "  ")+s.labels.get(i),0x111111,4,y+2);
            }
        } else {
            String value=(s.constraints & 0x10000)!=0 ? mask(s.text) : s.text;
            int limit=Math.max(1,(g.width-8)/7);
            for (String paragraph:value.split("\n",-1)) {
                for (int pos=0;pos<paragraph.length() && y<g.height-25;pos+=limit,y+=15)
                    text(g,paragraph.substring(pos,Math.min(paragraph.length(),pos+limit)),0x111111,4,y);
                if (paragraph.isEmpty()) y+=15;
            }
        }
        List<Object> c=commands(s); fill(g,0x163b65,0,g.height-22,g.width,22);
        if (!c.isEmpty()) text(g,((Command)CoreHost.value(c.get(0))).label,0xffffff,4,g.height-18);
        if (c.size()>1) {
            String label=((Command)CoreHost.value(c.get(c.size()-1))).label;
            text(g,label,0xffffff,Math.max(4,g.width-label.length()*7-4),g.height-18);
        }
    }
    private static String mask(String value) { char[] c=new char[value.length()]; Arrays.fill(c,'*'); return new String(c); }
    private void command(State s,Object display,Object c) throws IOException {
        if (c!=null && s.listener!=null) callback.call(s.listener,"commandAction","(Ljavax/microedition/lcdui/Command;Ljavax/microedition/lcdui/Displayable;)V",c,display);
    }
    boolean canvasCommand(State s, Object display, int code, boolean down) throws IOException {
        if ((code != -6 && code != -7) || s.listener == null || s.commands.isEmpty()) return false;
        if (down) {
            List<Object> c = commands(s);
            command(s, display, c.get(code == -6 ? 0 : c.size() - 1));
        }
        return true;
    }
    void key(State s,Object display,int code) throws IOException {
        List<Object> c=commands(s);
        if (code==-6 || code==-7) { if (!c.isEmpty()) command(s,display,c.get(code==-6?0:c.size()-1)); return; }
        int count=s.kind.equals("Form")?s.items.size():s.labels.size();
        if (code==-1 || code==-2) {
            s.focus=Math.max(0,Math.min(Math.max(0,count-1),s.focus+(code==-1?-1:1))); return;
        }
        if (s.kind.equals("List") && count>0 && (code==-5 || code==53)) {
            if (s.choiceType==2) s.selected.flip(s.focus); else { s.selected.clear(); s.selected.set(s.focus); }
            if (s.choiceType==3) command(s,display,s.select);
            return;
        }
        State field=s;
        Object item=null;
        if (s.kind.equals("Form") && count>0) { item=s.items.get(Math.min(s.focus,count-1)); if (!(item instanceof CoreHost.Ref)) return; field=state(item); }
        if (field.kind.equals("ChoiceGroup") && (code==-5 || code==53) && !field.labels.isEmpty()) {
            int index=(field.selected.nextSetBit(0)+1)%field.labels.size();
            if (field.choiceType!=2) field.selected.clear(); field.selected.flip(index);
        } else if (field.kind.equals("TextField") || field.kind.equals("TextBox")) {
            if ((field.constraints & 0x20000)!=0) return;
            if ((code==8 || code==-8) && !field.text.isEmpty()) field.text=field.text.substring(0,field.text.length()-1);
            else if (code>=32 && code<=126 && field.text.length()<field.max) field.text+=(char)code;
            else return;
        } else return;
        if (item!=null && s.itemListener!=null) callback.call(s.itemListener,"itemStateChanged","(Ljavax/microedition/lcdui/Item;)V",item);
    }
    void pointer(State s,Object display,int x,int y,MidpGraphics g) throws IOException {
        if (y>=g.height-22) { key(s,display,x<g.width/2?-6:-7); return; }
        if (y<26) return;
        int count=s.kind.equals("Form")?s.items.size():s.labels.size();
        int row=s.kind.equals("Form")?32:20;
        int start=Math.max(0,s.focus-(g.height-52)/row+1);
        int index=start+(y-26)/row;
        if (index<count) { s.focus=index; if (s.kind.equals("List")) key(s,display,-5); }
    }
}
