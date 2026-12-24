package app.homepad;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.*;
import org.w3c.dom.*;
import org.xml.sax.InputSource;

/** Read-only device descriptions. Never register or send a pairing key to identify a TV. */
final class DeviceInfo {
    static String canonical(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    static String read(TvWire w, URL url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) w.open(url);
        h.setInstanceFollowRedirects(false);
        h.setUseCaches(false);
        h.setConnectTimeout(1100);
        h.setReadTimeout(url.getPort()==8001 ? 11000 : 1400);
        return body(h);
    }

    static String body(HttpURLConnection h) throws IOException {
        try {
            if (h.getResponseCode() == 404) throw new FileNotFoundException();
            if (h.getResponseCode() != 200) throw new IOException("No device description");
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                for (int n; (n = in.read(b)) != -1;) {
                    if (out.size() + n > 128 * 1024) throw new IOException("Oversized description");
                    out.write(b, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally { h.disconnect(); }
    }

    static JSONObject description(TvWire w, URL url) throws IOException {
        String xml = read(w, url);
        if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) throw new IOException("Invalid description");
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setExpandEntityReferences(false);
            Document document = f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
            Element device = (Element) document.getElementsByTagNameNS("*", "device").item(0);
            if (device == null) throw new IOException("No device");
            JSONObject info = new JSONObject();
            for (Node n = device.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() != Node.ELEMENT_NODE) continue;
                String key = n.getLocalName();
                if ("UDN".equals(key) || "deviceType".equals(key) || "friendlyName".equals(key)
                        || "manufacturer".equals(key) || "modelName".equals(key))
                    info.put(key, n.getTextContent().trim());
            }
            return info;
        } catch (Exception e) { throw new IOException("Invalid device description", e); }
    }

    static String fireId(TvWire w, String ip, int port) throws IOException {
        String id = canonical(description(w, new URL("http", ip, port, "/dd.xml")).optString("UDN"));
        if (!id.startsWith("uuid:") || id.length() < 6) throw new IOException("Missing Fire TV identity");
        return id;
    }

    static JSONObject hello(Ws ws) throws IOException, JSONException {
        ws.send(new JSONObject().put("id", "hello").put("type", "hello").put("payload", new JSONObject()).toString());
        JSONObject reply = new JSONObject(ws.read(2500));
        JSONObject data = reply.getJSONObject("payload");
        if (!"hello".equals(reply.optString("type")) || canonical(data.optString("deviceUUID")).isEmpty())
            throw new IOException("Missing webOS identity");
        return data;
    }

    static String lgId(TvWire w, String ip, int port) throws IOException, JSONException {
        try (Ws ws = new Ws(w.socket(ip), ip, port, "/", true, 1500)) {
            return canonical(hello(ws).optString("deviceUUID"));
        }
    }
}
