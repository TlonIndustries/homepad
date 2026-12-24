package app.homepad;

import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Fire OS foreground and media information, never notification/recommendation data. */
final class FireNow {
    static final String STATUS = "dumpsys power | grep mWakefulness=; "
            + "focus=$(dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp='); echo \"$focus\"; "
            + "dumpsys activity activities | grep -E 'mResumedActivity:|topResumedActivity='; "
            + "dumpsys dreams | grep 'mCurrentDreamName='; "
            + "case \"$focus\" in *tvinput*|*livetv*|*hdmi*) dumpsys hdmi_control | grep mActiveRoutingPath ;; esac; "
            + "dumpsys media_session; echo PAD_UPTIME $(cat /proc/uptime)";

    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package=([\\w.]+)\\s*$");
    private static final Pattern ACTIVE = Pattern.compile("(?m)^\\s*active=true\\s*$");
    private static final Pattern STATE = Pattern.compile("state=PlaybackState\\s*\\{state=(?:\\w+\\()?(\\d+)([^}\\r\\n]*)");
    private static final Pattern DESCRIPTION = Pattern.compile("(?m)^\\s*metadata:.*?description=(.*)$");
    private static final Pattern UPTIME = Pattern.compile("(?m)^PAD_UPTIME\\s+([\\d.]+)");
    private static final Pattern COMPONENT = Pattern.compile("\\b([a-zA-Z][\\w]*(?:\\.[\\w]+)+)/[.\\w$]+");
    private static final Pattern PORT = Pattern.compile("(?i)\\bHDMI[ _-]?(\\d)\\b|mActiveRoutingPath\\s*[:=]\\s*0x([1-9])\\w{3}");
    private static final Map<String,String> LABELS = new HashMap<>();
    static {
        String[][] names = {
            {"com.amazon.avod","Prime Video"},{"com.amazon.firebat","Prime Video"},
            {"com.amazon.amazonvideo.livingroom","Prime Video"},{"com.hulu.plus","Hulu"},
            {"com.hulu.livingroomplus","Hulu"},{"com.peacock.peacockfiretv","Peacock"},
            {"com.peacocktv.peacockandroid","Peacock"},{"com.tubitv.ott","Tubi"},
            {"com.disney.datg.videoplatforms.android.amazon.kindle.abc","ABC"},
            {"com.disney.datg.videoplatforms.android.amazon.kindle.watchdc","Disney NOW"},
            {"com.amazon.firetv.youtube.tv","YouTube TV"},{"com.google.android.youtube.tvunplugged","YouTube TV"},
            {"com.apple.atve.amazon.appletv","Apple TV"},{"com.amazon.bueller.music","Amazon Music"},
            {"com.amazon.venezia","Appstore"},{"com.amazon.cloud9","Silk Browser"},
            {"com.amazon.tv.settings.v2","Settings"},{"com.amazon.tv.launcher","Home"},
            {"com.amazon.ftv.screensaver","Screensaver"},{"com.android.dreams.basic","Screensaver"},
            {"com.amazon.cast.sink","Screen mirroring"}
        };
        for (String[] pair : names) LABELS.put(pair[0], pair[1]);
    }

    static JSONObject parse(String out, java.util.function.Function<String,String> lookup) throws JSONException {
        if (!out.contains("mWakefulness=Awake")) {
            boolean asleep = out.contains("mWakefulness=Asleep") || out.contains("mWakefulness=Dozing");
            return new JSONObject().put("state", asleep ? "asleep" : "missing");
        }
        JSONObject result = new JSONObject().put("state","on");
        String pkg = foreground(out);
        String source = name(pkg, out);
        if ("Screensaver".equals(source) || "Home".equals(source) ||
                source != null && (source.startsWith("HDMI") || source.equals("Live TV")))
            return result.put("show",source);
        if (pkg.isEmpty()) return result;
        String shortcut = Tvs.fireShortcut(pkg);
        if (shortcut != null) result.put("app",shortcut);
        else {
            if (source == null) source = clean(lookup.apply(pkg));
            result.put("show",source.isEmpty() ? pkg : source);
        }
        return result.put("np",session(out,pkg));
    }

    private static String foreground(String out) {
        String[] lines = out.split("\n");
        for (String field : new String[]{"mCurrentFocus=", "mFocusedApp=", "mResumedActivity:", "topResumedActivity="}) {
            for (String line : lines) {
                if (!line.trim().startsWith(field)) continue;
                Matcher m = COMPONENT.matcher(line);
                if (m.find()) return m.group(1);
            }
        }
        return "";
    }

    private static String name(String pkg, String out) {
        if (Pattern.compile("(?m)^\\s*mCurrentDreamName=(?!null\\s*$)\\S+").matcher(out).find()) return "Screensaver";
        if (pkg.contains("tvinput") || pkg.contains("livetv") || pkg.contains("hdmi")) {
            Matcher port = PORT.matcher(out.split("MEDIA SESSION SERVICE",2)[0]);
            if (port.find()) return "HDMI " + (port.group(1) == null ? port.group(2) : port.group(1));
            return pkg.contains("hdmi") ? "HDMI" : "Live TV";
        }
        return LABELS.get(pkg);
    }

    static String label(String output) {
        Matcher m = Pattern.compile("nonLocalizedLabel=(.+?)(?: \\w+=|\\r?$)", Pattern.MULTILINE).matcher(output);
        while (m.find()) {
            String label = clean(m.group(1));
            if (!label.isEmpty() && label.length() <= 100) return label;
        }
        return "";
    }

    static String clean(String text) {
        return text == null || "null".equalsIgnoreCase(text.trim()) ? "" : text.trim();
    }

    private static double number(String data, String key, double fallback) {
        Matcher m = Pattern.compile("(?:^|,\\s*)" + key + "=(-?[\\d.]+)").matcher(data);
        if (m.find()) try {
            double value = Double.parseDouble(m.group(1));
            if (Double.isFinite(value)) return value;
        } catch (NumberFormatException ignored) {}
        return fallback;
    }

    private static String field(String block, String keys) {
        Matcher m = Pattern.compile("(?m)^\\s*(?:" + keys + ")=(.*)$").matcher(block);
        return m.find() ? clean(m.group(1)) : "";
    }

    /** MediaSession positions and update timestamps are in milliseconds on the TV's monotonic clock. */
    private static JSONObject session(String out, String foreground) throws JSONException {
        Matcher uptime = UPTIME.matcher(out);
        double now = -1;
        if (uptime.find()) try { now = Double.parseDouble(uptime.group(1)) * 1000; }
        catch (NumberFormatException ignored) {}
        Matcher packages = PACKAGE.matcher(out);
        JSONObject paused = null;
        while (packages.find()) {
            if (!foreground.equals(packages.group(1))) continue;
            int start = packages.end();
            Matcher next = PACKAGE.matcher(out);
            String block = out.substring(start, next.find(start) ? next.start() : out.length());
            Matcher state = STATE.matcher(block);
            if (!ACTIVE.matcher(block).find() || !state.find()) continue;
            String code = state.group(1);
            boolean playing = code.equals("3") || code.equals("6");
            if (!playing && !code.equals("2")) continue;
            String details = state.group(2);
            double pos = number(details,"position",-1);
            double updated = number(details,"updated",-1);
            double speed = code.equals("3") ? number(details,"speed",1) : 0;
            JSONObject np = new JSONObject().put("playing", playing).put("speed", speed);
            if (pos >= 0) {
                if (updated > 0 && now > updated) pos += (now - updated)*speed;
                np.put("pos",Math.max(0,pos/1000)).put("sampledAt",System.currentTimeMillis());
            }
            Matcher desc = DESCRIPTION.matcher(block);
            String title = field(block,"title|android.media.metadata.TITLE");
            String sub = field(block,"subtitle|artist|android.media.metadata.ARTIST");
            if (desc.find()) {
                // MediaDescription.toString(): title, subtitle, description. Titles may contain commas.
                String text = desc.group(1).trim();
                int end = text.lastIndexOf(", "), middle = text.lastIndexOf(", ",end-1);
                if (middle >= 0) {
                    if (sub.isEmpty()) sub = clean(text.substring(middle+2,end));
                    text = text.substring(0,middle);
                }
                if (title.isEmpty()) title = clean(text);
            }
            np.put("title",title).put("sub",sub);
            if (playing) return np;
            paused = np;
        }
        return paused;
    }
}
