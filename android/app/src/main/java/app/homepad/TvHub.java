package app.homepad;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One live adapter per user-approved TV, shared between the activity and widget. */
final class TvHub {
    record Device(String id, String kind, String name, String host, boolean adbOff) {}
    record Status(String state, String title, String detail, boolean powerChoice) {}
    private record Candidate(Device device, JSONObject descriptor, WifiRemote wifi) {}
    private record Session(Wire wire, Tvs adapter, JSONObject descriptor) {}

    private static TvHub instance;
    private final Context context;
    private final ConnectivityManager manager;
    private final SharedPreferences rooms;
    private final Map<String,Session> sessions = new HashMap<>();
    private final Map<String,Status> latest = new HashMap<>();
    private Map<String,Candidate> choices = Collections.emptyMap();

    static synchronized TvHub get(Context context) {
        if (instance == null) instance = new TvHub(context.getApplicationContext());
        return instance;
    }

    TvHub(Context context) {
        this.context = context;
        manager = context.getSystemService(ConnectivityManager.class);
        rooms = context.getSharedPreferences("rooms",Context.MODE_PRIVATE);
    }

    static String kind(String id) {
        if (id == null) return "";
        int colon = id.indexOf(':');
        if (colon < 0) return "";
        String type = id.substring(0,colon);
        return switch (type) {
            case "samsung", "lg", "fire" -> type;
            default -> "";
        };
    }

    static boolean vendor(String id) { return !kind(id).isEmpty(); }

    static String guide(String kind) {
        return switch (kind) {
            case "fire" -> "On Fire TV, open Settings → My Fire TV (or Device & Software) → Developer Options. "
                    + "If hidden, open About and press Select on the device name seven times. Turn on ADB Debugging. "
                    + "This grants developer access, not just remote buttons. Only approve your own device on trusted Wi-Fi. "
                    + "Choose Allow on the TV when you pair.";
            case "samsung" -> "Choose Allow on the TV. If blocked, check Settings → General → External Device Manager → Device Connection Manager → Device List.";
            case "lg" -> "Enable mobile TV control in webOS settings, then approve the connection on the TV.";
            default -> "Connect to the same Wi-Fi as the TV.";
        };
    }

    // The existing room and widget stores contain only user labels and opaque IDs.
    // Keep addresses and credentials out of PendingIntents and backups.
    private SharedPreferences store(String id) {
        return context.getSharedPreferences("tv_" + id,Context.MODE_PRIVATE);
    }

    static Device device(JSONObject found) {
        String type = found.optString("type");
        String identity = found.optString("identity");
        String id = type + ":" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        if (!vendor(id) || !identity.startsWith(type+":") || identity.length() <= type.length()+1) return null;
        String label = FireNow.clean(found.optString("name"));
        if (label.isEmpty()) label = found.optString("brand");
        return new Device(id,type,label,found.optString("ip"),found.optBoolean("adbOff"));
    }

    List<Device> discover() throws IOException {
        WifiRemote wifi = WifiRemote.current(manager);
        Wire wire = new Wire(wifi,null);
        Map<String,String> known = new HashMap<>();
        for (String id : rooms.getAll().keySet()) if (vendor(id)) {
            String host = store(id).getString("ip_"+id,"");
            if (!host.isEmpty()) known.put(host,kind(id));
        }
        Map<String,JSONObject> results;
        try { results = new Discovery(wire).find("",known); }
        catch (Tvs.Said e) { throw new IOException(e.getMessage()); }
        wire.check();
        List<Device> devices = new ArrayList<>();
        Map<String,Candidate> next = new HashMap<>();
        synchronized (this) {
            for (JSONObject found : results.values()) {
                Device device = device(found);
                if (device == null) continue;
                devices.add(device);
                next.put(device.id(),new Candidate(device,found,wifi));
                if (rooms.contains(device.id())) {
                    SharedPreferences storage = store(device.id());
                    if (!device.host().equals(storage.getString("ip_"+device.id(),""))) {
                        discard(device.id());
                        storage.edit().putString("ip_"+device.id(),device.host()).apply();
                    }
                }
            }
            choices = next;
        }
        return devices;
    }

    synchronized Status cached(String id) { return latest.get(id); }

    synchronized void networkChanged() {
        for (String id : new ArrayList<>(sessions.keySet())) discard(id);
        choices = Collections.emptyMap();
    }

    private void discard(String id) {
        Session session = sessions.remove(id);
        latest.remove(id);
        if (session != null) {
            session.wire().active = false;
            session.adapter().close();
        }
    }

    synchronized void forget(String id) {
        if (!vendor(id)) return;
        discard(id);
        store(id).edit().clear().apply();
    }

    private synchronized Session session(String id, Candidate candidate, String label) throws IOException {
        if (!vendor(id)) throw new IOException("Select a TV first.");
        WifiRemote wifi = WifiRemote.current(manager);
        Session active = sessions.get(id);
        if (candidate == null) {
            if (!rooms.contains(id)) throw new IOException("This room is no longer saved.");
            if (active != null && wifi.sameLink(active.wire().wifi)) return active;
        } else if (rooms.contains(id) || !wifi.sameLink(candidate.wifi())) {
            throw new IOException("Search again before pairing.");
        }
        discard(id);
        SharedPreferences storage = store(id);
        Wire wire = new Wire(wifi,storage);
        try {
            JSONObject room;
            if (candidate == null) {
                room = new JSONObject(storage.getString("device",""));
            } else {
                storage.edit().clear().apply();
                JSONObject d = candidate.descriptor();
                room = new JSONObject().put("id",id).put("type",kind(id)).put("name",label);
                for (String field : new String[]{"ip","mac","udn","rendererUdn","reportsPower"})
                    if (d.has(field)) room.put(field,d.get(field));
            }
            if (!id.equals(room.getString("id")) || !kind(id).equals(room.getString("type")))
                throw new JSONException("Invalid device");
            Session next = new Session(wire,new Tvs(wire,new JSONArray().put(room)),room);
            sessions.put(id,next);
            return next;
        } catch (JSONException e) { throw new IOException("Find this TV again to restore its connection."); }
    }

    Status pair(Device device, String roomName) throws IOException {
        Candidate found;
        synchronized (this) { found = choices.get(device.id()); }
        if (found == null || !device.equals(found.device())) throw new IOException("Search for the TV again.");
        if (device.adbOff()) throw new IOException("Enable ADB Debugging, then search again.");
        Session session = session(device.id(),found,roomName);
        try { return approve(device.id(),session); }
        catch (IOException e) {
            synchronized (this) {
                if (sessions.get(device.id()) == session) forget(device.id());
            }
            throw e;
        }
    }

    Status pairAgain(String id) throws IOException {
        return approve(id,session(id,null,null));
    }

    private Status approve(String id, Session session) throws IOException {
        request(session,"room/"+id+"/pair",new JSONObject(),75000,()->true);
        synchronized (this) {
            if (sessions.get(id)!=session) throw new IOException("Connection changed. Pair again.");
            SharedPreferences storage = store(id);
            storage.edit().putString("device",session.descriptor().toString())
                    .putString("ip_"+id,storage.getString("ip_"+id,session.descriptor().optString("ip"))).apply();
            Status paired = new Status("on","Paired","Connected to the TV.",
                    kind(id).equals("samsung"));
            latest.put(id,paired);
            return paired;
        }
    }

    private JSONObject request(Session session,String path,JSONObject data,int timeout,BooleanSupplier current)
            throws IOException {
        try { return session.adapter().call(path,data,timeout,current); }
        catch (SocketTimeoutException e) { throw new IOException("TV is slow to respond. Check the screen before retrying."); }
        catch (Tvs.Said e) { throw new IOException(e.getMessage()); }
    }

    Status status(String id, boolean reconnect) throws IOException {
        Session session = session(id,null,null);
        // The activity already spaces its polls. Opening a room or returning to
        // Wi-Fi must not inherit an earlier offline check's retry delay.
        JSONObject data = new JSONObject();
        if (!reconnect) {
            try { data.put("refresh",true); }
            catch (JSONException e) { throw new IOException("Cannot check this TV.",e); }
        }
        JSONObject value = request(session,reconnect ? "room/"+id+"/reconnect" : "state",
                data,reconnect ? 30000 : 6000,()->true);
        if (!reconnect) {
            JSONObject devices = value.optJSONObject("tv");
            value = devices == null ? null : devices.optJSONObject(id);
        }
        if (value == null) throw new IOException("TV not found. Check Wi-Fi and reconnect.");
        Status result = describe(value);
        synchronized (this) {
            if (sessions.get(id) != session) throw new IOException("Connection changed. Reconnect.");
            latest.put(id,result);
        }
        if ("on".equals(result.state()) && kind(id).equals("fire")) session.adapter().warm(id);
        return result;
    }

    static Status describe(JSONObject value) {
        String state = value.optString("state");
        boolean choice = value.optBoolean("powerChoice");
        String title = switch (state) {
            case "on" -> "Connected";
            case "off" -> choice ? "Off sent" : "Off";
            case "asleep" -> "Asleep";
            case "pair" -> value.optBoolean("rePair") ? "Pairing refused" : "Needs pairing";
            case "adb" -> "ADB Debugging off";
            case "wait" -> "Connecting…";
            case "busy" -> "TV busy";
            default -> "TV not found";
        };
        String detail = value.optString("message");
        if (state.equals("on")) {
            String source = FireNow.clean(value.optString("app",value.optString("show")));
            if (!source.isEmpty()) title = source;
            JSONObject media = value.optJSONObject("np");
            if (media != null) {
                String video = FireNow.clean(media.optString("title"));
                String playback = media.optBoolean("playing") ? "Playing" : "Paused";
                title = source.isEmpty() ? playback : source+" · "+playback;
                detail = video.isEmpty() ? "" : video;
            }
        }
        return new Status(state.equals("wait") ? "busy" : state,title,detail,choice);
    }

    Status send(String id,String action,BooleanSupplier current) throws IOException {
        if (!current.getAsBoolean()) throw new IOException("Room changed.");
        Session session = session(id,null,null);
        String verb;
        JSONObject data = new JSONObject();
        try {
            switch (action) {
                case "alreadyOn" -> verb = action;
                case "on","off","checkedOn","checkedOff" -> {
                    verb = "power";
                    data.put("on",action.equals("on") || action.equals("checkedOn"));
                    data.put("screenChecked",action.startsWith("checked"));
                }
                default -> { verb = "key"; data.put("key",action); }
            }
        } catch (JSONException e) { throw new IOException("Invalid TV control."); }
        request(session,"room/"+id+"/"+verb,data,verb.equals("key") ? 18000 : 40000,current);
        if (!current.getAsBoolean()) throw new IOException("Room changed.");
        if (!verb.equals("key")) return status(id,false);
        Status status = cached(id);
        return status != null ? status : new Status("on","Sent","",kind(id).equals("samsung"));
    }

    /** Keep all live sockets pinned to the same local link, including after a Wi-Fi change. */
    private final class Wire implements TvWire {
        private final WifiRemote wifi;
        private final SharedPreferences storage;
        private volatile boolean active = true;
        Wire(WifiRemote wifi, SharedPreferences storage) { this.wifi=wifi; this.storage=storage; }
        void check() throws IOException {
            if (!active || !wifi.sameLink(WifiRemote.current(manager))) throw new IOException("Wi-Fi changed. Reconnect.");
        }
        private void peer(String address) throws IOException {
            check();
            Ssdp.checkPeer(wifi.link.getAddress().getHostAddress(),wifi.link.getPrefixLength(),address);
        }
        public boolean home() {
            try { check(); return true; } catch (IOException e) { return false; }
        }
        public Socket socket() throws IOException { throw new IOException("A verified TV address is required."); }
        public Socket socket(String address) throws IOException {
            peer(address);
            return wifi.network.getSocketFactory().createSocket();
        }
        public URLConnection open(URL url) throws IOException {
            peer(url.getHost());
            Ssdp.endpoint(null,url.toString(),url.getHost());
            return wifi.network.openConnection(url, Proxy.NO_PROXY);
        }
        public void use(DatagramSocket socket) throws IOException { check(); wifi.network.bindSocket(socket); }
        public InetAddress broadcast(InetAddress target) throws IOException {
            peer(target.getHostAddress());
            return Tvs.broadcast(wifi.link.getAddress(),wifi.link.getPrefixLength(),target);
        }
        public String get(String key) {
            if (key.startsWith("name_")) return rooms.getString(key.substring(5),null);
            return storage == null ? null : storage.getString(key,null);
        }
        public void put(String key,String value) {
            synchronized (TvHub.this) {
                if (storage != null && active) storage.edit().putString(key,value).apply();
            }
        }
        public void log(String message,Throwable cause) { /* No device information in system logs. */ }
    }
}
