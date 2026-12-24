package app.homepad;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.json.*;

/** Line-delimited requests from vendors.py. Only the simulator's endpoints are reachable. */
public final class VendorHarness implements TvWire {
    private final Map<String, String> prefs = new ConcurrentHashMap<>();
    private final Set<Integer> ports = ConcurrentHashMap.newKeySet();
    private volatile boolean offline;
    private int wakes;

    private void check(String host, int port) throws IOException {
        if (!"127.0.0.1".equals(host) || !ports.contains(port))
            throw new AssertionError("Unexpected destination: " + host + ":" + port);
        if (offline) throw new ConnectException("Simulator offline");
    }

    public Socket socket() {
        return new Socket(Proxy.NO_PROXY) {
            @Override public void connect(SocketAddress target, int timeout) throws IOException {
                InetSocketAddress addr = (InetSocketAddress) target;
                check(addr.getHostString(), addr.getPort());
                super.connect(target, timeout);
            }
        };
    }

    public URLConnection open(URL url) throws IOException {
        check(url.getHost(), url.getPort());
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        conn.setInstanceFollowRedirects(false);
        return conn;
    }

    public void multicast(DatagramSocket s) throws IOException { throw new IOException("No discovery"); }
    public void use(DatagramSocket s) { wakes++; }
    public boolean home() { return true; }
    public String get(String key) { return prefs.get(key); }
    public void put(String key, String value) {
        if (value == null) prefs.remove(key);
        else prefs.put(key, value);
    }
    public void log(String what, Throwable error) { System.err.println(what + ": " + error); }

    private void run() throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        Tvs tvs = new Tvs(this, new JSONArray());
        for (String line; (line = input.readLine()) != null;) {
            JSONObject request = new JSONObject(line);
            JSONObject result = new JSONObject();
            offline = request.optBoolean("offline");
            if (request.has("load")) {
                tvs.close();
                JSONObject room = request.getJSONObject("load");
                if (!"127.0.0.1".equals(room.getString("ip"))) throw new AssertionError();
                JSONObject endpoints = room.getJSONObject("ports");
                for (Iterator<?> i = endpoints.keys(); i.hasNext();)
                    ports.add(endpoints.getInt(i.next().toString()));
                tvs = new Tvs(this, new JSONArray().put(room));
            } else {
                try {
                    result = tvs.call(request.getString("path"), request, 8000);
                } catch (Tvs.Said refused) {
                    result.put("refused", refused.getMessage());
                }
            }
            System.out.println(result.put("wakes", wakes));
        }
        tvs.close();
    }

    public static void main(String[] args) {
        try {
            new VendorHarness().run();
            System.exit(0); // The app owns long-lived worker threads.
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }
}
