package com.j2meplay.aot;

import java.util.*;

/** Explicit, instance-local logging and date/time bindings. */
final class UtilityHost {
    private static final String DATE = "java/util/Date";
    private static final String CAL = "java/util/Calendar";
    private static final String ZONE = "java/util/TimeZone";
    private static final String LOG = "java/util/logging/";
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList(
            DATE, CAL, ZONE, LOG + "LogManager", LOG + "Logger", LOG + "Level"));
    private final CoreHost.Ref manager = new CoreHost.Ref(LOG + "LogManager");
    private final Map<String, CoreHost.Ref> loggers = new HashMap<>();
    private final ArrayDeque<String> messages = new ArrayDeque<>();

    static boolean supports(String owner) { return TYPES.contains(owner); }

    private static final class LoggerState {
        final String name;
        int level = 800;
        LoggerState(String name) { this.name = name; }
    }

    static Object field(String owner, String name, String desc) {
        if (owner.equals(LOG + "Level")) {
            int level;
            switch (name) {
                case "ALL": level = Integer.MIN_VALUE; break;
                case "FINEST": level = 300; break;
                case "FINER": level = 400; break;
                case "FINE": level = 500; break;
                case "CONFIG": level = 700; break;
                case "INFO": level = 800; break;
                case "WARNING": level = 900; break;
                case "SEVERE": level = 1000; break;
                case "OFF": level = Integer.MAX_VALUE; break;
                default: throw new NoSuchFieldError(owner + "." + name);
            }
            return new CoreHost.Ref(owner, level);
        }
        if (owner.equals(CAL)) {
            switch (name) {
                case "YEAR": return Calendar.YEAR;
                case "MONTH": return Calendar.MONTH;
                case "DATE": case "DAY_OF_MONTH": return Calendar.DAY_OF_MONTH;
                case "DAY_OF_WEEK": return Calendar.DAY_OF_WEEK;
                case "HOUR": return Calendar.HOUR;
                case "HOUR_OF_DAY": return Calendar.HOUR_OF_DAY;
                case "MINUTE": return Calendar.MINUTE;
                case "SECOND": return Calendar.SECOND;
                case "MILLISECOND": return Calendar.MILLISECOND;
                case "AM_PM": return Calendar.AM_PM;
            }
        }
        throw new NoSuchFieldError(owner + "." + name);
    }

    private static int n(Object o) { return ((Number)o).intValue(); }
    synchronized Object invoke(String owner, String key, Object receiver, Object[] a) {
        if (owner.equals(DATE)) {
            if (key.equals("<init>()V")) { ((CoreHost.Ref)receiver).value = new Date(); return null; }
            if (key.equals("<init>(J)V")) { ((CoreHost.Ref)receiver).value = new Date((Long)a[0]); return null; }
            Date d = (Date)CoreHost.value(receiver);
            switch (key) {
                case "getTime()J": return d.getTime();
                case "setTime(J)V": d.setTime((Long)a[0]); return null;
                case "equals(Ljava/lang/Object;)Z": return d.equals(CoreHost.value(a[0])) ? 1 : 0;
                case "hashCode()I": return d.hashCode();
                case "toString()Ljava/lang/String;": return d.toString();
            }
        }
        if (owner.equals(CAL)) {
            switch (key) {
                case "getInstance()Ljava/util/Calendar;":
                    return new CoreHost.Ref(CAL, Calendar.getInstance());
                case "getInstance(Ljava/util/TimeZone;)Ljava/util/Calendar;":
                    return new CoreHost.Ref(CAL, Calendar.getInstance((TimeZone)CoreHost.value(a[0])));
            }
            Calendar c = (Calendar)CoreHost.value(receiver);
            switch (key) {
                case "get(I)I": return c.get(n(a[0]));
                case "set(II)V": c.set(n(a[0]),n(a[1])); return null;
                case "setTime(Ljava/util/Date;)V": c.setTime((Date)CoreHost.value(a[0])); return null;
                case "setTimeZone(Ljava/util/TimeZone;)V": c.setTimeZone((TimeZone)CoreHost.value(a[0])); return null;
                case "getTime()Ljava/util/Date;": return new CoreHost.Ref(DATE,c.getTime());
                case "getTimeInMillis()J": return c.getTimeInMillis();
                case "setTimeInMillis(J)V": c.setTimeInMillis((Long)a[0]); return null;
                case "getTimeZone()Ljava/util/TimeZone;": return new CoreHost.Ref(ZONE,c.getTimeZone());
                case "add(II)V": c.add(n(a[0]),n(a[1])); return null;
            }
        }
        if (owner.equals(ZONE)) {
            switch (key) {
                case "getDefault()Ljava/util/TimeZone;": return new CoreHost.Ref(ZONE,TimeZone.getDefault());
                case "getTimeZone(Ljava/lang/String;)Ljava/util/TimeZone;":
                    return new CoreHost.Ref(ZONE,TimeZone.getTimeZone(CoreHost.string(a[0])));
                case "getID()Ljava/lang/String;": return ((TimeZone)CoreHost.value(receiver)).getID();
                case "getRawOffset()I": return ((TimeZone)CoreHost.value(receiver)).getRawOffset();
                case "getAvailableIDs()[Ljava/lang/String;": return TimeZone.getAvailableIDs();
            }
        }
        if (owner.equals(LOG + "LogManager")) {
            switch (key) {
                case "getLogManager()Ljava/util/logging/LogManager;": return manager;
                case "reset()V":
                    for (CoreHost.Ref ref : loggers.values()) ((LoggerState)ref.value).level = 800;
                    messages.clear(); return null;
            }
        }
        if (owner.equals(LOG + "Logger")) {
            if (key.equals("getLogger(Ljava/lang/String;)Ljava/util/logging/Logger;")) {
                String name = CoreHost.string(a[0]);
                CoreHost.Ref existing = loggers.get(name);
                if (existing != null) return existing;
                if (loggers.size() >= 256) throw new GuestVm.VmLimit("Guest logger limit exceeded");
                CoreHost.Ref ref = new CoreHost.Ref(owner,new LoggerState(name));
                loggers.put(name,ref); return ref;
            }
            LoggerState logger = (LoggerState)CoreHost.value(receiver);
            switch (key) {
                case "setLevel(Ljava/util/logging/Level;)V":
                    logger.level = a[0] == null ? 800 : n(CoreHost.value(a[0])); return null;
                case "getLevel()Ljava/util/logging/Level;": return new CoreHost.Ref(LOG + "Level",logger.level);
                case "getName()Ljava/lang/String;": return logger.name;
                case "isLoggable(Ljava/util/logging/Level;)Z":
                    return logger.level != Integer.MAX_VALUE && n(CoreHost.value(a[0])) >= logger.level ? 1 : 0;
                case "log(Ljava/util/logging/Level;Ljava/lang/String;)V":
                    log(logger,n(CoreHost.value(a[0])),CoreHost.string(a[1])); return null;
                case "info(Ljava/lang/String;)V": log(logger,800,CoreHost.string(a[0])); return null;
                case "warning(Ljava/lang/String;)V": log(logger,900,CoreHost.string(a[0])); return null;
                case "severe(Ljava/lang/String;)V": log(logger,1000,CoreHost.string(a[0])); return null;
                case "fine(Ljava/lang/String;)V": log(logger,500,CoreHost.string(a[0])); return null;
            }
        }
        if (owner.equals(LOG + "Level") && key.equals("intValue()I")) return CoreHost.value(receiver);
        throw new NoSuchMethodError(owner + "." + key);
    }
    private void log(LoggerState logger, int level, String text) {
        if (level < logger.level || logger.level == Integer.MAX_VALUE) return;
        if (messages.size() >= 128) messages.removeFirst();
        String message = logger.name + ": " + text;
        messages.addLast(message.substring(0,Math.min(message.length(),2048)));
    }
}
