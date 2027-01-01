package com.textrelay.texts;

/** What this app says about calls: codes from the relay phone, the inbox and Handset, each in this app's own words. */
final class CallWords {
    private CallWords() {}

    /** Who a call is with, as a title: the name, else the number as people write it. */
    static String who(String name, String num) {
        if (name != null && !name.isEmpty() && !Numbers.isNumber(name)) return name;
        if ("voicemail".equals(num)) return "Voicemail";
        String n = num != null && !num.isEmpty() ? num : name;
        return n == null || n.isEmpty() ? "Private number" : Numbers.pretty(n);
    }

    /** The line under it: the number, when the title is a name. */
    static String number(String name, String num) {
        if (num == null || num.isEmpty() || "voicemail".equals(num) || name == null || name.isEmpty() || Numbers.isNumber(name)) return "";
        return Numbers.pretty(num);
    }

    /** Why a call ended, in a few words. */
    static String over(Handset.State s) {
        switch (s.why) {
            case "over": return "Call ended";
            case "declined": return "Declined";
            case "missed": return "Missed call";
            case "home": return "Answered on the relay phone";
            case "elsewhere": return "Answered on another device";
            case "moved": return "Now on your other device";
            case "busy": return "Busy";
            case "line": return "Your relay phone is on another call";
            case "off": return "Calls are off on the relay phone";
            case "number": return "That number can't be called";
            case "emergency": return "Not from Paigr: use this phone's own dialer";
            case "unreachable": return "Couldn't reach your relay phone";
            case "lost": return "The connection was lost";
            case "permission": return "Paigr Relay isn't allowed to make calls";
            case "mic": return "Paigr needs the microphone";
            case "plan": return "Calls aren't part of this inbox's plan";
            case "minutes": return "This month's call minutes are used up";
            case "limit": return "Too many calls today";
            default: return "The call didn't go through";
        }
    }

    /** Why something asked for in a call didn't happen. */
    static String cant(String why) {
        switch (why) {
            case "busy": return "There's no room for another call.";
            case "number": return "That number can't be called.";
            case "emergency": return "Paigr can't call emergency numbers. Use this phone's own dialer.";
            default: return "The relay phone couldn't do that.";
        }
    }

    /** Whether the relay phone can carry calls now. */
    static boolean ready(Model.Relay r) {
        return r != null && "ready".equals(r.calls);
    }

    /** Whether calls have anything to do with this inbox: its relay phone carries them, or is meant to. */
    static boolean used(Model.Relay r) {
        return r != null && !r.calls.isEmpty() && !"off".equals(r.calls);
    }

    /** What keeps the relay phone from carrying calls, and what to do about it; "" when nothing does. */
    static String problem(Model.Relay r) {
        if (r == null) return "";
        switch (r.calls) {
            case "ready": return "";
            case "": return "Update Paigr Relay on the relay phone to make and take its calls here.";
            case "off": return "Calls are off. In Paigr Relay on the relay phone, open Calls and turn them on.";
            case "android": return "The relay phone needs Android 12 or later to carry calls.";
            case "no_phone": return "The relay phone can't make phone calls.";
            case "tor": return "The relay phone connects through Tor, which can't carry calls.";
            case "plan": return "Calls aren't part of this inbox's plan.";
            case "shizuku_missing": return "Calls need Shizuku on the relay phone. Open Paigr Relay there, then Calls.";
            case "shizuku_stopped": return "Shizuku isn't running on the relay phone. Maybe that phone restarted. Open Shizuku there and start it.";
            case "shizuku_old": return "Shizuku on the relay phone is too old. Update it there.";
            case "starting": return "The relay phone is getting ready for calls.";
            default: return "Something keeps calls from going through. Open Paigr Relay on the relay phone, then Calls.";
        }
    }

    /** Minutes and seconds (or hours) a call has lasted. */
    static String time(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600, m = s / 60 % 60;
        return h > 0 ? h + ":" + two(m) + ":" + two(s % 60) : m + ":" + two(s % 60);
    }

    /** How long a finished call was, as the list says it. */
    static String length(long secs) {
        if (secs < 60) return secs + " sec";
        if (secs < 3600) return secs / 60 + " min";
        return secs / 3600 + " h " + secs / 60 % 60 + " min";
    }

    private static String two(long n) {
        return n < 10 ? "0" + n : String.valueOf(n);
    }
}
