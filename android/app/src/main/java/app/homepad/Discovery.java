package app.homepad;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** TV advertisements on the selected local link. No address ranges or remote registration. */
final class Discovery {
    private final TvWire w;
    Discovery(TvWire wire) { w = wire; }

    boolean local(String ip) {
        if (!ip.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
        try {
            InetAddress address = InetAddress.getByName(ip);
            if (!address.isSiteLocalAddress() || !ip.equals(address.getHostAddress())) return false;
            InetAddress broadcast = w.broadcast(address);
            return broadcast != null && !broadcast.equals(address);
        } catch (IOException e) { return false; }
    }

    static final class Reply {
        final Set<URL> locations = new LinkedHashSet<>();
        boolean lg, samsung, fire, video;
        void accept(String ip, String packet) {
            String text = DeviceInfo.canonical(packet);
            if (!text.startsWith("http/1.1 200")) return;
            lg |= text.contains("webos") || text.contains("lgsmarttv") || text.contains("lgelectronics-com:service");
            samsung |= text.contains("samsungtv") || text.contains("samsung.com:device:maintv");
            fire |= text.contains("firetv") || text.contains(":60000/dd.xml");
            video |= lg || samsung || fire || text.contains("dial-multiscreen") || text.contains("mediarenderer")
                    || text.contains("roku:ecp") || text.contains("smarttv") || text.contains(":tvdevice:");
            for (String line : packet.split("\\r?\\n")) {
                if (!line.regionMatches(true, 0, "location:", 0, 9) || locations.size() >= 8) continue;
                try {
                    URL url = new URI(line.substring(9).trim()).toURL();
                    if (ip.equals(url.getHost()) && url.getUserInfo() == null && "http".equals(url.getProtocol())
                            && url.getRef() == null && url.getPort() <= 65535) locations.add(url);
                } catch (IllegalArgumentException | IOException | URISyntaxException ignored) {}
            }
        }
    }

    Map<String, Reply> advertised() {
        Map<String, Reply> replies = new LinkedHashMap<>();
        if (!w.homeLink()) return replies;
        try (DatagramSocket s = new DatagramSocket()) {
            w.multicast(s);
            s.setSoTimeout(220);
            for (int n = 0; n < 2; n++) {
                for (String st : new String[]{"urn:dial-multiscreen-org:service:dial:1", "ssdp:all",
                        "urn:schemas-upnp-org:device:MediaRenderer:1", "urn:lge-com:service:webos-second-screen:1"}) {
                    byte[] q = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: "
                            + st + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    s.send(new DatagramPacket(q, q.length, InetAddress.getByName("239.255.255.250"), 1900));
                }
                long end = System.nanoTime() + 1_400_000_000L;
                while (System.nanoTime() < end && replies.size() < 96) {
                    DatagramPacket p = new DatagramPacket(new byte[4096], 4096);
                    try { s.receive(p); } catch (SocketTimeoutException e) { continue; }
                    String ip = p.getAddress().getHostAddress();
                    if (!replies.containsKey(ip) && !local(ip)) continue;
                    replies.computeIfAbsent(ip, x -> new Reply()).accept(ip,
                            new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII));
                }
            }
        } catch (IOException e) { w.log("TV discovery", e); }
        replies.values().removeIf(r -> !r.video);
        return replies;
    }

    /** Select the adapter identity, never one of the many per-service UPnP IDs. */
    static JSONObject device(String ip, String type, String id, String name, String brand, String model) throws JSONException {
        if (id.isEmpty()) return null;
        return new JSONObject().put("ip", ip).put("type", type).put("identity", type + ":" + id)
                .put("name", name.isEmpty() ? brand + " " + model : name)
                .put("brand", brand).put("model", model).put("adbOff", false);
    }

    private JSONObject samsung(String ip) throws IOException, JSONException {
        JSONObject d = new JSONObject(DeviceInfo.read(w, new URL("http", ip, 8001, "/api/v2/"))).getJSONObject("device");
        String mac = DeviceInfo.canonical(d.optString("wifiMac"));
        if (!mac.matches("[0-9a-f]{2}(:[0-9a-f]{2}){5}") || mac.equals("00:00:00:00:00:00")) return null;
        JSONObject found = device(ip, "samsung", mac, d.optString("name"), "Samsung",
                d.optString("modelName", d.optString("model", "Smart TV"))).put("mac", mac);
        // Capture the renderer identity while this address is verified by MAC.
        // Subsequent registration needn't wait for another slow REST response.
        try {
            String renderer = DeviceInfo.canonical(DeviceInfo.description(w,new URL("http",ip,9197,"/dmr")).optString("UDN"));
            if (renderer.startsWith("uuid:") && renderer.length()>10)
                found.put("rendererUdn",renderer).put("reportsPower",!d.optString("PowerState").isEmpty());
        } catch (IOException ignored) { /* no alternate identity on this model */ }
        return found;
    }

    private JSONObject fire(String ip) throws IOException, JSONException {
        JSONObject d = DeviceInfo.description(w, new URL("http", ip, 60000, "/dd.xml"));
        String id = DeviceInfo.canonical(d.optString("UDN"));
        if (!id.startsWith("uuid:") || id.length() < 6 ||
                !DeviceInfo.canonical(d.optString("deviceType")).contains(":tvdevice:")) return null;
        JSONObject result = device(ip, "fire", id, d.optString("friendlyName"), d.optString("manufacturer", "Amazon"),
                d.optString("modelName", "Fire TV")).put("udn", id);
        // A TCP connection only. Never send an ADB key or trigger a prompt during search.
        try (Socket s = w.socket(ip)) { s.connect(new InetSocketAddress(ip, 5555), 900); }
        catch (IOException e) { result.put("adbOff", true); }
        return result;
    }

    private JSONObject lg(String ip, JSONObject desc) throws IOException, JSONException {
        try (Ws ws = new Ws(w.socket(ip), ip, 3001, "/", true, 1500)) {
            JSONObject h = DeviceInfo.hello(ws);
            String id = DeviceInfo.canonical(h.optString("deviceUUID"));
            String model = h.optString("modelName", desc.optString("modelName"));
            if (model.isEmpty() || model.equalsIgnoreCase("LG TV") || model.equalsIgnoreCase("LG Smart TV")) {
                // webOS also offers system information before registration. Never send a client key.
                try {
                    ws.send(new JSONObject().put("id", "sys").put("type", "request")
                            .put("uri", "ssap://system/getSystemInfo").put("payload", new JSONObject()).toString());
                    model = new JSONObject(ws.read(1100)).getJSONObject("payload").optString("modelName", model);
                } catch (IOException | JSONException ignored) {}
            }
            return device(ip, "lg", id, h.optString("deviceName", desc.optString("friendlyName")),
                    "LG", model.isEmpty() ? "webOS TV" : model).put("udn", id);
        }
    }

    JSONObject identify(String ip, Reply r, String hint) {
        JSONObject best = new JSONObject();
        boolean manual = r == null && hint.isEmpty();
        if (r != null && !r.fire) for (URL url : r.locations) {
            try {
                JSONObject desc = DeviceInfo.description(w, url);
                String model = DeviceInfo.canonical(desc.optString("modelName") + " " + desc.optString("friendlyName"));
                String brand = DeviceInfo.canonical(desc.optString("manufacturer"));
                String kind = DeviceInfo.canonical(desc.optString("deviceType"));
                if (model.matches(".*\\b(nas|router|speaker|soundbar|printer|sonos|echo|homepod|nest mini|nest audio)\\b.*")
                        || kind.contains("mediaserver") || kind.contains("gatewaydevice")) continue;
                boolean screen = kind.contains("dial") || kind.contains(":tv") || model.contains("tv")
                        || kind.contains(":mediarenderer:") && (brand.startsWith("samsung") || brand.startsWith("lg"))
                        || model.contains("roku") || model.contains("chromecast");
                if (!screen) continue;
                if (best.length() == 0 || kind.contains("dial")) best = desc;
                if (brand.startsWith("samsung")) { r.samsung = true; break; }
                if (brand.startsWith("lg") && screen) { r.lg = true; break; }
            } catch (IOException ignored) {}
        }
        if (manual || "fire".equals(hint) || r != null && r.fire)
            try { JSONObject d = fire(ip); if (d != null) return d; } catch (IOException | JSONException ignored) {}
        if (manual || "samsung".equals(hint) || r != null && r.samsung)
            try { JSONObject d = samsung(ip); if (d != null) return d; } catch (IOException | JSONException ignored) {}
        if (manual || "lg".equals(hint) || r != null && r.lg)
            try { return lg(ip, best); } catch (IOException | JSONException ignored) {}
        if (best.length() == 0) return null;
        try {
            return device(ip, "unsupported", DeviceInfo.canonical(best.optString("UDN")), best.optString("friendlyName"),
                    best.optString("manufacturer"), best.optString("modelName", "TV"));
        } catch (JSONException e) { return null; }
    }

    static void merge(Map<String, JSONObject> devices, JSONObject device) {
        if (device == null) return;
        String id = device.optString("identity");
        JSONObject old = devices.get(id);
        if (!id.isEmpty() && (old == null || old.optBoolean("adbOff") && !device.optBoolean("adbOff")))
            devices.put(id, device);
    }

    Map<String, JSONObject> find(String manual, Map<String,String> known) throws Tvs.Said {
        if (!w.homeLink()) throw new Tvs.Said("Connect to your home Wi-Fi and search again.");
        Map<String,JSONObject> devices = new LinkedHashMap<>();
        if (!manual.isEmpty()) {
            if (!local(manual)) throw new Tvs.Said("Enter a TV’s IPv4 address on this home Wi-Fi.");
            merge(devices, identify(manual, null, ""));
            return devices;
        }
        Map<String,Reply> ads = advertised();
        Set<String> targets = new LinkedHashSet<>(ads.keySet());
        for (String ip : known.keySet()) if (local(ip)) targets.add(ip);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            CompletionService<JSONObject> done = new ExecutorCompletionService<>(pool);
            for (String ip : targets) done.submit(() -> identify(ip, ads.get(ip), known.getOrDefault(ip, "")));
            long end = System.nanoTime() + 16_000_000_000L;
            for (int i = 0; i < targets.size(); i++) {
                Future<JSONObject> f = done.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (f == null) break;
                try { merge(devices, f.get()); } catch (ExecutionException e) { w.log("TV description", e); }
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { pool.shutdownNow(); }
        return devices;
    }
}
