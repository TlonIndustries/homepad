package app.homepad;

import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Only accept literal, on-link IPv4 addresses. Never resolve names in received data. */
final class Ssdp {
    static final String RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:";
    static final String GROUP = "239.255.255.250";
    static final int PORT = 1900;
    static final String SEARCH = "M-SEARCH * HTTP/1.1\r\n"
            + "HOST: " + GROUP + ":" + PORT + "\r\n"
            + "MAN: \"ssdp:discover\"\r\n"
            + "MX: 2\r\nST: " + RENDERER + "1\r\n\r\n";

    record Advertisement(String id, URI location) {}

    private static int ipv4(String host) throws IOException {
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) throw new IOException("Expected a Wi-Fi address.");
        int value = 0;
        for (String part : octets) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255)
                throw new IOException("Invalid Wi-Fi address.");
            value = (value << 8) | Integer.parseInt(part);
        }
        return value;
    }

    static void checkPeer(String local, int prefix, String sender) throws IOException {
        int own = ipv4(local);
        int peer = ipv4(sender);
        int mask = -1 << (32 - prefix);
        boolean privateIp = (peer >>> 24) == 10 || (peer >>> 20) == 0xac1 || (peer >>> 16) == 0xc0a8;
        if (!privateIp || prefix < 1 || prefix > 30 || own == peer
                || (peer & mask) != (own & mask) || (peer & ~mask) == 0 || (peer & ~mask) == ~mask)
            throw new IOException("Device is not on this home Wi-Fi network.");
    }

    static URI endpoint(URI base, String value, String sender) throws IOException {
        try {
            if (value.isEmpty() || value.startsWith("//")) throw new IllegalArgumentException();
            URI uri = base == null ? URI.create(value) : base.resolve(value);
            int port = uri.getPort();
            String authority = sender + (port < 0 ? "" : ":" + port);
            if ("http".equalsIgnoreCase(uri.getScheme()) && authority.equals(uri.getRawAuthority())
                    && sender.equals(uri.getHost()) && port != 0 && port <= 65535
                    && uri.getRawFragment() == null && !uri.getRawPath().startsWith("//"))
                return uri;
        } catch (IllegalArgumentException ignored) {
            // Treat malformed and off-device links the same.
        }
        throw new IOException("The renderer advertised an unsupported address.");
    }

    static Advertisement parse(String packet, String sender, String local, int prefix) throws IOException {
        checkPeer(local, prefix, sender);
        String[] lines = packet.split("\\r?\\n");
        if (lines.length == 0 || !lines[0].matches("HTTP/1\\.[01] 200( .*)?"))
            throw new IOException("Not a discovery response.");
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length && !lines[i].isEmpty(); i++) {
            int colon = lines[i].indexOf(':');
            if (colon < 1) throw new IOException("Invalid discovery response.");
            String key = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (headers.put(key, lines[i].substring(colon + 1).trim()) != null)
                throw new IOException("Repeated discovery header.");
        }
        String type = headers.getOrDefault("st", "");
        String usn = headers.getOrDefault("usn", "");
        if (!type.startsWith(RENDERER) || !type.substring(RENDERER.length()).matches("[1-9]\\d*")
                || !usn.endsWith("::" + type))
            throw new IOException("Not a media renderer.");
        String id = usn.substring(0, usn.length() - type.length() - 2);
        if (!id.matches("uuid:[a-zA-Z0-9._:-]{1,160}")) throw new IOException("Invalid device ID.");
        return new Advertisement(id, endpoint(null, headers.getOrDefault("location", ""), sender));
    }
}
