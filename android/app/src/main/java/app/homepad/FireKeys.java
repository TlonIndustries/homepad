package app.homepad;

import java.io.*;
import java.util.*;
import java.util.regex.*;

/** One verified Fire TV connection. Only the fixed remote buttons below can be sent. */
final class FireKeys {
    interface Channel {
        String query(String command) throws IOException;
        String begin(String command) throws IOException;
        String exchange(String request) throws IOException;
    }

    private static final Map<String,String> BUTTONS = new HashMap<>();
    static {
        for (String pair : new String[]{"up DPAD_UP","down DPAD_DOWN","left DPAD_LEFT","right DPAD_RIGHT",
                "ok DPAD_CENTER","back BACK","home HOME","menu MENU","input TV_INPUT","volup VOLUME_UP",
                "voldn VOLUME_DOWN","mute VOLUME_MUTE","play MEDIA_PLAY","pause MEDIA_PAUSE",
                "wake WAKEUP","sleep SLEEP"}) {
            String[] fields = pair.split(" ");
            BUTTONS.put(fields[1], fields[0]);
        }
    }
    // Use the ABI of the process doing the write, not the phone or even the TV kernel.
    static final String PROBE = "od -An -tu1 -j4 -N2 /system/bin/printf; "
            + "dumpsys input | grep -E '^ +[0-9]+: |^ +(Path|KeyLayoutFile):' ; "
            + "getevent -p 2>/dev/null";
    private static final Pattern HEADER = Pattern.compile("^\\s*\\d+: (.+)$");
    private static final Pattern DEVICE = Pattern.compile("/dev/input/event[0-9]{1,4}");
    private static final Pattern LAYOUT = Pattern.compile("/(?:system|vendor|product|odm)/usr/keylayout/[A-Za-z0-9_.-]+\\.kl");
    private static final Pattern KEY = Pattern.compile("^key\\s+(\\d{1,4})\\s+(\\w+)(?:\\s.*)?$");
    private static final class Node {
        String path, layout, name;
        final Set<Integer> codes = new HashSet<>();
    }
    private final int size;
    private boolean refused;
    private final Map<String,String> requests = new HashMap<>();
    private final Channel channel;

    private FireKeys(Channel channel, int size) { this.channel = channel; this.size = size; }

    /** Match InputReader's chosen layout to the same named event node and its EV_KEY bitmap. */
    private static List<Node> nodes(String description) {
        Map<String,Node> byPath = new LinkedHashMap<>();
        Node current = null;
        boolean keys = false;
        for (String raw : description.split("\n")) {
            String line = raw.trim();
            Matcher header = HEADER.matcher(line);
            if (header.matches()) {
                current = null;
                String name = header.group(1);
                if (name.equals("amzkeyboard") || name.matches("Amazon Fire TV Remote(?: .*)?")) {
                    current = new Node();
                    current.name = name;
                }
            } else if (line.startsWith("add device ")) {
                current = byPath.get(line.substring(line.lastIndexOf(' ') + 1));
                keys = false;
            } else if (current != null) {
                if (line.startsWith("Path: ")) {
                    current.path = line.substring(6).trim();
                    if (DEVICE.matcher(current.path).matches()) byPath.put(current.path, current);
                } else if (line.startsWith("KeyLayoutFile: ")) {
                    String path = line.substring(15).trim();
                    if (LAYOUT.matcher(path).matches()) current.layout = path;
                } else if (line.startsWith("name:")) {
                    if (!line.endsWith("\"" + current.name + "\"")) current = null;
                } else {
                    if (line.contains(":")) {
                        keys = line.startsWith("KEY (0001):");
                        line = line.substring(line.indexOf(':')+1).trim();
                    }
                    if (keys) for (String hex : line.split("\\s+"))
                        if (hex.matches("[0-9a-fA-F]{4}")) current.codes.add(Integer.parseInt(hex,16));
                }
            }
        }
        List<Node> result = new ArrayList<>(byPath.values());
        result.removeIf(n -> n.layout == null || n.codes.isEmpty());
        // Prefer the built-in keyboard for identical mappings; it cannot go to sleep with Bluetooth.
        result.sort(Comparator.comparing(n -> !n.name.equals("amzkeyboard")));
        return result;
    }

    /** One small buffered write contains both edges. A lost Wi-Fi packet cannot split them. */
    static String packet(int size, int code) {
        byte[] b = new byte[4 * size];
        // Both zero-filled records after EV_KEY are EV_SYN/SYN_REPORT.
        for (int start : new int[]{size - 8, 3 * size - 8}) {
            b[start] = 1;
            b[start+2] = (byte)code;
            b[start+3] = (byte)(code >> 8);
        }
        b[size - 4] = 1;
        return octal(b);
    }

    private static String octal(byte[] bytes) {
        StringBuilder s = new StringBuilder();
        for (int b : bytes) s.append('\\').append((b >> 6) & 3).append((b >> 3) & 7).append(b & 7);
        return s.toString();
    }

    boolean refused() { return refused; }

    static FireKeys open(Channel channel) throws IOException {
        String data = channel.query(PROBE);
        Matcher abi = Pattern.compile("^\\s*([12])\\s+1\\s*$", Pattern.MULTILINE).matcher(data);
        if (!abi.find()) return null;
        FireKeys keys = new FireKeys(channel, "1".equals(abi.group(1)) ? 16 : 24);
        StringBuilder open = new StringBuilder(), cases = new StringBuilder();
        int fd = 6;
        for (Node n : nodes(data)) {
            if (fd > 8) break;
            String layout = channel.query("test -w " + n.path + " && grep '^key[[:space:]]' " + n.layout);
            int before = keys.requests.size();
            for (String line : layout.split("\n")) {
                Matcher m = KEY.matcher(line.trim());
                if (!m.matches()) continue;
                int code = Integer.parseInt(m.group(1));
                String button = BUTTONS.get(m.group(2));
                if (button != null && n.codes.contains(code))
                    keys.requests.putIfAbsent(button, fd + " " + packet(keys.size, code));
            }
            if (keys.requests.size() == before) continue;
            // Keep an open descriptor, never follow a reused event number after a Bluetooth disconnect.
            open.append("exec ").append(fd).append(">").append(n.path).append("; ")
                    .append("/system/bin/printf '").append(octal(new byte[keys.size])).append("' >&")
                    .append(fd).append(" || { echo BLOCKED; exit 1; }; ");
            cases.append(fd).append(") [ ${#data} -eq ").append(keys.size * 16)
                    .append(" ] && /system/bin/printf \"$data\" >&").append(fd).append(" ;; ");
            fd++;
        }
        if (keys.requests.isEmpty()) return null;
        String command = open + "echo READY; while read -r -t 135 dest data; do case \"$dest\" in "
                + cases + "ping) : ;; k) input keyevent \"$data\" ;; *) exit 1 ;; esac && echo OK || echo FAILED; done";
        if (!"READY".equals(channel.begin(command))) throw new IOException("Input stream refused");
        return keys;
    }

    /** Only after inactivity: a failed ping (unlike an unconfirmed key) is safe to retry. */
    boolean alive() {
        try { return "OK".equals(channel.exchange("ping 0")); }
        catch (IOException e) { return false; }
    }

    void press(String button, String androidCode) throws IOException {
        String line = requests.get(button);
        String result = channel.exchange(line == null ? "k " + androidCode : line);
        refused = line != null && "FAILED".equals(result);
        if (!"OK".equals(result)) throw new Adb.Unconfirmed(new IOException("Remote write failed"));
    }
}
