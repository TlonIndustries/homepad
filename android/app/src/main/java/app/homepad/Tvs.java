package app.homepad;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.regex.*;
import org.json.*;

/**
 * Controls the TVs straight from this phone. Nothing else in the house has to be on.
 * Samsung: websocket 8002 and REST 8001. Fire TV: ADB 5555. LG: webOS websocket 3001.
 */
final class Tvs {
    static class Said extends Exception { Said(String m) { super(m); } }

    static final String[] APPS = {"Netflix", "Crunchyroll", "HBO Max", "YouTube", "Disney+"};
    private static final Map<String, String[]> SAMSUNG = new HashMap<>(), FIRE = new HashMap<>();
    private static final Map<String, String[]> KEYS = new HashMap<>(); // our name -> Samsung, Fire TV, LG
    static {
        app("Netflix", "3201907018807 11101200001", "com.netflix.ninja");
        app("Crunchyroll", "3202302030097", "com.crunchyroll.crunchyroid");
        app("HBO Max", "3202301029760 3201601007230", "com.wbd.stream com.hbo.hbonow");
        app("YouTube", "111299001912", "com.amazon.firetv.youtube com.google.android.youtube.tv");
        app("Disney+", "3201901017640", "com.disney.disneyplus");
        String[] k = {"up KEY_UP 19 UP", "down KEY_DOWN 20 DOWN", "left KEY_LEFT 21 LEFT", "right KEY_RIGHT 22 RIGHT", "ok KEY_ENTER 23 ENTER", "back KEY_RETURN 4 BACK", "home KEY_HOME 3 HOME", "input KEY_SOURCE 178 INPUT_HUB", "menu KEY_MENU 82 MENU",
            "volup KEY_VOLUP 24 VOLUMEUP", "voldn KEY_VOLDOWN 25 VOLUMEDOWN", "mute KEY_MUTE 164 MUTE", "play KEY_PLAY 126 PLAY", "pause KEY_PAUSE 127 PAUSE"};
        for (String x : k) { String[] p = x.split(" "); KEYS.put(p[0], new String[]{p[1], p[2], p[3]}); }
    }
    private static void app(String n, String s, String f) { SAMSUNG.put(n, s.split(" ")); FIRE.put(n, f.split(" ")); }

    static String fireShortcut(String pkg) {
        for (String app : APPS) for (String id : FIRE.get(app)) if (id.equals(pkg)) return app;
        return null;
    }


    private final TvWire w;
    private final Discovery discovery;
    private final Map<String,Tv> tv = new LinkedHashMap<>();
    private static final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tv-link"); t.setDaemon(true); return t;
    });
    private static final ScheduledExecutorService idle = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "remote-idle"); t.setDaemon(true); return t;
    });

    Tvs(TvWire wire, JSONArray rooms) throws JSONException {
        w = wire;
        discovery = new Discovery(wire);
        for (int i=0; i<rooms.length(); i++) {
            JSONObject room = rooms.getJSONObject(i);
            Tv adapter = switch (room.getString("type")) {
                case "samsung" -> new Samsung(room);
                case "lg" -> new Lg(room);
                case "fire" -> new Fire(room);
                default -> throw new JSONException("Unknown TV type");
            };
            tv.put(adapter.id,adapter);
        }
    }

    JSONObject call(String path, JSONObject data, int wait) throws Said, SocketTimeoutException {
        return call(path,data,wait,()->true);
    }

    private final ThreadLocal<BooleanSupplier> selected = new ThreadLocal<>();
    private void checkTap() throws Said {
        BooleanSupplier guard = selected.get();
        if (Thread.currentThread().isInterrupted() || guard != null && !guard.getAsBoolean())
            throw new Said("Remote request expired.");
    }

    JSONObject call(String path, JSONObject data, int wait, BooleanSupplier current) throws Said, SocketTimeoutException {
        if (!w.homeLink()) throw new Said("Join the TV’s Wi-Fi network and try again.");
        Future<JSONObject> request = pool.submit(() -> {
            selected.set(current);
            try { checkTap(); return run(path,data); }
            finally { selected.remove(); }
        });
        try { return request.get(wait,TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) { request.cancel(true); throw new SocketTimeoutException(); }
        catch (InterruptedException e) {
            request.cancel(true);
            Thread.currentThread().interrupt();
            throw new Said("TV request interrupted.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Said failure) throw failure;
            throw new Said("TV unavailable. Check power and Wi-Fi.");
        }
    }

    private JSONObject run(String path, JSONObject data) throws Said, JSONException {
        if (path.equals("state")) {
            JSONObject all = new JSONObject();
            for (Tv t : tv.values()) {
                if (data.optBoolean("refresh")) t.requestCheck();
                all.put(t.id,t.status(false));
            }
            return new JSONObject().put("tv",all).put("ok",true);
        }
        String[] parts = path.split("/");
        if (parts.length != 3 || !parts[0].equals("room")) throw new Said("Unknown request.");
        Tv t = tv.get(parts[1]);
        if (t == null || t.retired) throw new Said("Room no longer saved.");
        switch (parts[2]) {
            case "reconnect": return t.reconnect().put("ok",true);
            case "pair":
                try { t.pair(); } finally { t.invalidate(); }
                break;
            case "power":
                if (t instanceof Samsung s) s.power(data.getBoolean("on"),data.optBoolean("screenChecked"));
                else t.power(data.getBoolean("on"));
                break;
            case "alreadyOn":
                if (t instanceof Samsung s) s.alreadyOn();
                break;
            case "key":
                String button = data.getString("key");
                if (!KEYS.containsKey(button)) throw new Said("Unknown button.");
                t.key(button);
                break;
            default: throw new Said("Unknown request.");
        }
        return new JSONObject().put("ok",true);
    }

    void close() {
        for (Tv t : tv.values()) {
            t.retired = true;
            pool.execute(() -> {
                t.lock.lock();
                try { t.disconnect(); } finally { t.lock.unlock(); }
            });
        }
    }

    /** Prime only the selected, already-approved Fire TV. Never prompt from a background refresh. */
    void warm(String id) {
        Tv t = tv.get(id);
        if (t instanceof Fire && !t.denied && !t.token().isEmpty() && w.homeLink()) pool.execute(((Fire)t)::prepare);
    }

    // ---------------------------------------------------------------- one TV

    static final class Denied extends Said {
        Denied(String message) { super(message); }
    }
    interface Registration {
        String open(String key) throws IOException, JSONException, Said;
    }

    abstract class Tv {
        final JSONObject r;
        final String id;
        final ReentrantLock lock = new ReentrantLock(true);
        private JSONObject cache;
        private Future<?> look;
        volatile long at;
        volatile long quietUntil;
        volatile boolean retired;
        private long holdTill;
        private String hold;
        private int missed;
        private volatile long looked;
        private int failures;
        private long retryAt;
        volatile boolean denied;
        Tv(JSONObject r) throws JSONException {
            this.r = r;
            id = r.getString("id");

            String configured = DeviceInfo.canonical(r.optString("udn"));
            if (!configured.isEmpty()) remember(configured);
        }

        String identity() { return DeviceInfo.canonical(w.get("identity_" + id)); }
        void remember(String identity) { w.put("identity_" + id, identity); }

        abstract JSONObject ask() throws IOException, JSONException, Said;
        JSONObject ask(boolean manual) throws IOException, JSONException, Said { return ask(); }
        abstract void key(String k) throws Said;
        abstract void power(boolean on) throws Said;
        abstract void pair() throws Said;
        abstract boolean mine(String ip);
        abstract void disconnect();

        String name() { String n = w.get("name_" + id); return n == null ? r.optString("name") : n; }
        String ip() { String x = w.get("ip_" + id); return x == null ? r.optString("ip") : x; }
        int port(int p) { JSONObject o = r.optJSONObject("ports"); return o == null ? p : o.optInt("" + p, p); }
        String token() { String t = w.get("tok_" + id); return t == null ? "" : t; }
        void token(String t) { w.put("tok_" + id, t); denied = false; }
        Ws channel(int port, String path, String credential) throws IOException, Said {
            String pin = credential.isEmpty() ? null : w.get("peer_"+id);
            if (!credential.isEmpty() && pin == null) throw new Denied(pairHelp());
            try {
                return new Ws(w.socket(ip()),ip(),port,path,true,4000,pin);
            } catch (javax.net.ssl.SSLHandshakeException e) {
                if (pin != null && e.getCause() instanceof java.security.cert.CertificateException)
                    throw new Denied("TV identity changed. Check the TV and choose Pair again.");
                throw e;
            }
        }
        Said silent() { return new Said("No answer from " + name() + ". Check that the TV is on."); }

        // The empty credential is an explicit request to show a prompt. It is
        // never a fallback. Commit a replacement only after the TV confirms it.
        void register(boolean pairing, Registration registration) throws IOException, JSONException, Said {
            if (pairing) {
                String key = registration.open("");
                if (key.isEmpty()) throw new Said(name()+" did not confirm a new pairing. Try again.");
                token(key);
                return;
            }
            if (denied) throw new Denied(pairHelp());

            String key = token();
            if (key.isEmpty()) throw new Denied(pairHelp());
            try {
                String confirmed = registration.open(key);
                if (!confirmed.isEmpty() && !key.equals(confirmed)) token(confirmed);
            } catch (Denied e) {
                denied = true;
                at = 0;
                throw new Denied(pairHelp());
            }
        }

        String pairHelp() {
            if (token().isEmpty()) return "Found "+name()+". Tap Pair to allow this phone.";
            return name()+" did not allow HomePad. " + (this instanceof Samsung
                    ? "On the TV, open Settings → General → External Device Manager → Device Connection Manager → Device List. Allow or delete HomePad, then choose Pair again."
                    : "Choose Pair again and approve it on the TV.");
        }

        synchronized void invalidate() {
            retryAt = at = holdTill = quietUntil = 0;
            failures = missed = 0;
            cache = null;
        }

        synchronized void requestCheck() {
            failures = 0;
            retryAt = at = 0;
        }

        private JSONObject describe(JSONObject s) throws JSONException {
            String state = s.optString("state"), connection = "attention", message;
            switch (state) {
                case "on": connection = "connected"; message = name()+" connected."; break;
                case "asleep": connection = "connected"; message = name()+" connected. Press Wake up to use it."; break;
                case "pair": message = pairHelp(); s.put("rePair",!token().isEmpty()); break;
                case "adb": message = "Turn on ADB Debugging under My Fire TV → Developer Options, then reconnect."; break;
                case "busy": connection = "reconnecting"; message = "TV is slow to respond, retrying. Check home Wi-Fi if this continues."; break;
                case "wait": connection = "reconnecting"; message = "Checking "+name()+"…"; break;
                case "off":
                    if (s.optBoolean("powerChoice")) {
                        connection = s.optBoolean("remoteConnected") ? "connected" : "attention";
                        message = "Last command: off. Check the screen, then choose Power.";
                    } else message = name()+" is off or unavailable. Check power and home Wi-Fi, then reconnect.";
                    break;
                default: message = name()+" not found. Check power and home Wi-Fi, then reconnect.";
            }
            return s.put("connection",connection).put("message",message);
        }

        JSONObject reconnect() throws JSONException, Said {
            if (!lock.tryLock()) {
                try { if (!lock.tryLock(4,TimeUnit.SECONDS)) return describe(st("busy")); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return describe(st("busy")); }
            }
            try {
                if (retired) throw new Said("That room is gone.");
                disconnect();
                invalidate();
                denied = false;
                // ask() verifies the peer. Don't fetch the same slow Samsung
                // status twice or mistake a busy TV for a changed address.
                String previous = ip();
                check(true);
                if ("missing".equals(cache.optString("state")) && (this instanceof Samsung || !identity().isEmpty())) {
                    synchronized (near0) { asked = 0; }
                    find(true);
                    if (!previous.equals(ip())) check(true);
                }
                synchronized (this) { return describe(new JSONObject(cache.toString())); }
            } finally { lock.unlock(); }
        }

        JSONObject status(boolean fresh) throws JSONException {
            Future<?> f = null;
            boolean first;
            synchronized (this) {
                first = cache == null;
                long now = System.currentTimeMillis();
                if (fresh || first || (now >= quietUntil && (at == 0 || now >= retryAt && now - at > 1600))) {
                    if (look == null || look.isDone()) look = pool.submit(this::look);
                    f = look;
                }
            }
            // a TV that is switched off takes seconds to not answer: don't make the screen wait for it
            if (f != null) try { f.get(fresh ? 7000 : first ? 1800 : 900, TimeUnit.MILLISECONDS); } catch (InterruptedException | ExecutionException | TimeoutException ignored) { }
            JSONObject s;
            synchronized (this) {
                s = cache == null ? st("wait") : new JSONObject(cache.toString());
                if (this instanceof Samsung && f != null && !f.isDone() && !s.optBoolean("powerChoice") &&
                        !"on".equals(s.optString("state"))) s = st("busy");
                if (System.currentTimeMillis() < holdTill && (s.getString("state").equals("on") || s.getString("state").equals("off"))) s.put("state", hold); // TVs report late after a power press
            }
            if (!s.getString("state").equals("on")) { s.remove("np"); s.remove("app"); s.remove("show"); }
            return describe(s);
        }

        private void look() {
            lock.lock();
            try { if (!retired) check(false); }
            finally { lock.unlock(); }
        }

        private void check(boolean manual) {
            long begun = System.currentTimeMillis();
            JSONObject s = null;
            try { s = ask(manual); }
            catch (Denied e) { s = st("pair"); }
            catch (SocketTimeoutException e) { s = st("busy"); }
            catch (IOException e) { /* no answer */ }
            catch (Said e) { s = st("busy"); }
            catch (JSONException | RuntimeException e) { w.log("look " + id, e); s = st("busy"); }
            synchronized (this) {
                // A transient missing window or Wi-Fi reply must not erase a good
                // picture. Never keep it over a real source, pause, sleep or pairing change.
                boolean gap = s == null || "missing".equals(s.optString("state")) ||
                        ("on".equals(s.optString("state")) && !s.has("app") && !s.has("show") && !s.has("np"));
                if (!gap) missed = 0;
                if (manual || !gap || ++missed > 1 || cache == null || !"on".equals(cache.optString("state")))
                    cache = s == null ? st(manual ? "missing" : "off") : s;
                String state = cache.optString("state");
                if ("on".equals(state) || "asleep".equals(state)) { failures = 0; retryAt = 0; }
                else {
                    // A reachable set in standby may have been turned on with its
                    // own remote. Check sooner than a refused or missing device.
                    int cap = state.equals("off") || state.equals("busy") ? 2 : 5;
                    retryAt = System.currentTimeMillis() + (2000L << Math.min(cap,failures++));
                }
                at = begun;
            }
            if (s == null && !manual) find();
        }

        synchronized void expect(boolean on) { holdTill = System.currentTimeMillis() + 9000; hold = on ? "on" : "off"; at = 0; }
        synchronized void clearExpectation() { holdTill = 0; at = 0; }

        /** The router may give a TV a new address: ask the network who is there and pick this one out. */
        void find() { find(false); }

        void find(boolean command) {
            synchronized (this) {
                if (!command && System.currentTimeMillis() - looked < 25_000) return;
                looked = System.currentTimeMillis();
            }
            lock.lock();
            try {
                if (retired) return;
                String original = r.optString("ip");
                if (!original.isEmpty() && !original.equals(ip()) && mine(original)) {
                    disconnect();
                    w.put("ip_" + id, original);
                    at = 0;
                    return;
                }
                CompletionService<String> done = new ExecutorCompletionService<>(pool);
                List<Future<String>> pending = new ArrayList<>();
                for (String x : around()) {
                    if (x.equals(ip()) || x.equals(original)) continue;
                    pending.add(done.submit(() -> mine(x) ? x : null));
                    if (pending.size() == 16) break;
                }
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                try {
                    for (int i = 0; i < pending.size(); i++) {
                        Future<String> next = done.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                        if (next == null) break;
                        String x = next.get();
                        if (x != null) { disconnect(); w.put("ip_" + id, x); at = 0; return; }
                    }
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                catch (ExecutionException e) { w.log("match " + id, e); }
                finally { for (Future<?> probe : pending) probe.cancel(true); }
            } finally { lock.unlock(); }
        }

        void wake() throws Said {
            checkTap();
            if (retired) throw new Said("That room is gone.");
            if (!r.optString("mac").matches("(?i)[0-9a-f]{1,2}(:[0-9a-f]{1,2}){5}"))
                throw new Said(name() + " didn’t provide a wake address. Turn it on with its own remote.");
            byte[] p = new byte[102];
            Arrays.fill(p, 0, 6, (byte) 0xff);
            String[] m = r.optString("mac").split(":");
            for (int i = 6; i < 102; i++) p[i] = (byte) Integer.parseInt(m[i % 6], 16);
            try (DatagramSocket s = new DatagramSocket()) {
                w.use(s);
                s.setBroadcast(true);
                InetAddress target = InetAddress.getByName(ip());
                Set<InetAddress> destinations = new LinkedHashSet<>();
                if (!target.isLoopbackAddress()) {
                    InetAddress local = w.broadcast(target);
                    if (local == null) throw new IOException("Not on this network");
                    destinations.add(local);
                }
                destinations.add(target);
                IOException last = null;
                boolean sent = false;
                for (int n = 0; n < 3; n++) {
                    for (InetAddress to : destinations) for (int port : new int[]{9, 7}) {
                        try { s.send(new DatagramPacket(p, p.length, to, port)); sent = true; }
                        catch (IOException e) { last = e; }
                    }
                    if (n < 2) nap(250);
                }
                if (!sent && last != null) throw last;
            } catch (IOException | SecurityException e) {
                w.log("wake", e);
                throw new Said("Couldn’t send wake. Check Wi-Fi.");
            }
        }
    }

    // Use the actual prefix, not an assumed /24. Never target an unrelated interface.
    static InetAddress broadcast(InetAddress local, int prefix, InetAddress tv) throws UnknownHostException {
        if (!(local instanceof Inet4Address) || !(tv instanceof Inet4Address) || prefix < 1 || prefix > 30) return null;
        byte[] a = local.getAddress(), b = tv.getAddress();
        for (int i = 0; i < 4; i++) {
            int mask = (0xff << Math.min(8, Math.max(0, (i+1)*8 - prefix))) & 0xff;
            if (((a[i] ^ b[i]) & mask) != 0) return null;
            a[i] |= (byte) ~mask;
        }
        return InetAddress.getByAddress(a);
    }

    private static JSONObject st(String s) { try { return new JSONObject().put("state", s); } catch (JSONException e) { throw new IllegalStateException(e); } }
    private static void nap(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    private boolean isOpen(String ip, int port) {
        try (Socket s = w.socket(ip)) { s.connect(new InetSocketAddress(ip, port), 2500); return true; } catch (IOException e) { return false; }
    }

    private final Object near0 = new Object();
    private long asked;
    private Set<String> near = new LinkedHashSet<>();

    /** Addresses of everything that says it can show video. */
    private Set<String> around() { synchronized (near0) { return search(); } }

    private Set<String> search() {
        if (System.currentTimeMillis() - asked < 20_000) return near;
        asked = System.currentTimeMillis();
        return near = new LinkedHashSet<>(discovery.advertised().keySet());
    }

    // ---------------------------------------------------------------- Samsung

    private final class Samsung extends Tv {
        private Ws ws;
        private long used;
        private volatile String visibleApp;
        private Future<?> listing;
        private volatile long listed;
        private volatile long nextListing;
        private final Object rest = new Object();
        private Future<?> reading;
        private record Report(String address, long time, JSONObject data) {}
        private volatile Report report;
        Samsung(JSONObject r) throws JSONException { super(r); }
        @Override void disconnect() {
            if (ws != null) ws.close();
            ws = null;
            listed = 0;
            nextListing = 0;
            visibleApp = null;
        }


        private HttpURLConnection http(String ip, String path, int read) throws IOException {
            HttpURLConnection h = (HttpURLConnection) w.open(new URL("http://" + ip + ":" + port(8001) + "/api/v2/" + path));
            h.setInstanceFollowRedirects(false);
            h.setRequestProperty("Connection","close");
            h.setConnectTimeout(2500); h.setReadTimeout(read);
            return h;
        }

        private JSONObject info(String ip) throws IOException, JSONException {
            synchronized (rest) { return new JSONObject(DeviceInfo.body(http(ip, "", 11000))).getJSONObject("device"); }
        }

        // Older Tizen sets can keep answering on 9197 while /api/v2/ stalls.
        // Only trust a renderer pinned to this room, never a brand or model match.
        private String rendererId(String address) {
            try {
                JSONObject d = DeviceInfo.description(w,new URL("http",address,port(9197),"/dmr"));
                String uid = DeviceInfo.canonical(d.optString("UDN"));
                return uid.startsWith("uuid:") && uid.length()>10 ? uid : "";
            } catch (IOException e) { return ""; }
        }

        private boolean rendererMatches(String address) {
            String uid = r.optString("rendererUdn",w.get("renderer_"+id));
            return uid != null && !uid.isEmpty() && uid.equals(rendererId(address));
        }

        private JSONObject verified(String address) throws IOException, JSONException {
            if (rendererMatches(address)) return new JSONObject();
            return verifiedInfo(address);
        }

        private JSONObject verifiedInfo(String address) throws IOException, JSONException {
            JSONObject d = info(address);
            if (other(d)) throw new IOException("Different Samsung");
            if (mac(r).isEmpty() && !address.equals(r.optString("ip"))) throw new IOException("Unknown Samsung");
            if (!mac(r).isEmpty() && !d.has("PowerState") && !r.has("rendererUdn") && w.get("renderer_"+id)==null) {
                String uid = rendererId(address);
                if (!uid.isEmpty()) w.put("renderer_"+id,uid);
            }
            return d;
        }

        // A renderer authenticates the destination, not the screen state. Read the
        // optional report off the key/pairing path. Never use a cached report to toggle.
        private JSONObject displayInfo(String address) {
            if (reading == null || reading.isDone()) {
                reading = pool.submit(() -> {
                    try {
                        JSONObject data = verifiedInfo(address);
                        if (!retired && address.equals(ip()))
                            report = new Report(address,System.nanoTime(),data);
                    } catch (IOException | JSONException unavailable) { report = null; }
                });
            }
            Report last = report;
            return last != null && address.equals(last.address())
                    && System.nanoTime()-last.time() < TimeUnit.SECONDS.toNanos(15)
                    ? last.data() : new JSONObject();
        }

        private String powerReading(JSONObject d) {
            // Tizen can keep REST, GetMute and even the paired remote alive in
            // standby. None of those is evidence that the screen is lit.
            String value = d.optString("PowerState").toLowerCase(Locale.ROOT);
            if (value.equals("on") || value.equals("standby") || value.equals("off")) return value;
            return "unknown";
        }

        // Signed last command, not a measurement. Keep it across widget/app
        // restarts and a room rename or re-add. Never authorize a toggle from it.
        private String powerKey() { return "panel_" + id; }
        private long lastPower() {
            String value = w.get(powerKey());
            if (value == null) return 0;
            try { return Long.parseLong(value); } catch (NumberFormatException e) { return 0; }
        }
        private boolean lastOff() {
            long stamp = lastPower();
            return stamp < 0 && System.currentTimeMillis() + stamp < TimeUnit.HOURS.toMillis(12);
        }

        /** True when that address is known to be another of our TVs: the router can swap addresses between two Samsungs. */
        private boolean other(JSONObject d) {
            String m = d.optString("wifiMac").toLowerCase(Locale.ROOT);
            if (!mac(r).isEmpty()) return !m.equals(mac(r));
            for (Tv t : tv.values()) if (t != this && !m.isEmpty() && m.equals(mac(t.r))) return true;
            return false;
        }

        @Override boolean mine(String ip) {
            try { verified(ip); return true; } catch (IOException | JSONException e) { return false; }
        }

        // Metadata is optional. Don't let a slow app service block the remote
        // or send seven simultaneous HTTP requests to older televisions.
        private String foreground() {
            long now = System.currentTimeMillis();
            if ((listing == null || listing.isDone()) && now >= nextListing) {
                String address = ip();
                listed = now;
                nextListing = now + 6000;
                listing = pool.submit(() -> {
                    for (String app : APPS) for (String i : SAMSUNG.get(app)) {
                        if (retired || now != listed || !address.equals(ip())) return;
                        try {
                            JSONObject d;
                            synchronized (rest) {
                                d = new JSONObject(DeviceInfo.body(http(address,"applications/"+i,1800)));
                            }
                            if (d.optBoolean("visible")) {
                                if (now == listed) visibleApp = app;
                                return;
                            }
                        } catch (FileNotFoundException ignored) { }
                        catch (IOException | JSONException e) {
                            if (now == listed) nextListing = System.currentTimeMillis()+30000;
                            return;
                        }
                    }
                    if (now == listed) visibleApp = null;
                });
            }
            return visibleApp;
        }

        @Override JSONObject ask() throws IOException, JSONException, Said { return ask(false); }

        @Override JSONObject ask(boolean manual) throws IOException, JSONException, Said {
            JSONObject d;
            try { d = verified(ip()); }
            catch (SocketTimeoutException slow) {
                return lastOff() ? st("off").put("powerChoice",true) : st("busy");
            }
            if (d.length()==0 && r.optBoolean("reportsPower")) d = displayInfo(ip());
            String power = powerReading(d);
            boolean choice = power.equals("unknown");
            if (choice && lastOff()) {
                if (manual) try { link(3500,true); }
                catch (Denied e) { throw e; }
                catch (Said e) { return st("busy").put("powerChoice",true); }
                return st("off").put("powerChoice",true).put("remoteConnected",ws != null && ws.open);
            }
            if (!choice && !power.equals("on")) {
                disconnect();
                return st("off");
            }
            try { link(3500,true); }
            catch (Denied e) { throw e; }
            catch (Said e) { return choice ? st("busy").put("powerChoice",true) : st("busy"); }
            JSONObject s = st("on").put("app",foreground());
            if (choice) s.put("powerChoice",true);
            if (!s.has("app")) {
                String source = FireNow.clean(d.optString("currentAppName"));
                if (source.isEmpty()) source = FireNow.clean(d.optString("currentInput"));
                if (!source.isEmpty()) s.put("show",source);
            }
            return s;
        }

        /** Opens the remote-control channel. Without a pairing the TV asks its viewers to allow this phone. */
        private void link(int wait, boolean verified) throws Said {
            if (retired) throw new Said("That room is gone.");
            if (ws != null && ws.open && System.currentTimeMillis() - used < 15_000) return;
            if (!verified) confirm();
            if (ws != null) ws.close();
            ws = null;
            try { register(false, key -> connect(key,wait)); }
            catch (IOException | JSONException e) { throw silent(); }
        }

        private void confirm() throws Said {
            try { verified(ip()); }
            catch (SocketTimeoutException e) { throw new Said("TV is slow to respond, retrying."); }
            catch (IOException | JSONException e) { throw silent(); }
        }

        private String connect(String t, int wait) throws Said {
            Ws n = null;
            boolean up = false;
            String accepted = t;
            try {
                n = channel(port(8002), "/api/v2/channels/samsung.remote.control?name=" + URLEncoder.encode(Base64.getEncoder().encodeToString("HomePad".getBytes(StandardCharsets.UTF_8)), "UTF-8") + (t.isEmpty() ? "" : "&token=" + URLEncoder.encode(t, "UTF-8")), t);
                up = true;
                for (long end = System.currentTimeMillis() + wait; ; ) {
                    JSONObject d = new JSONObject(n.read((int) Math.max(1, end - System.currentTimeMillis())));
                    String e = d.optString("event");
                    if (e.equals("ms.channel.connect")) {
                        JSONObject x = d.optJSONObject("data");
                        String k = x == null ? "" : x.optString("token");
                        if (!k.isEmpty()) accepted = k;
                        else if (t.isEmpty()) accepted = n.peerKey.equals(w.get("peer_"+id)) && !token().isEmpty() ? token() : "none";
                        break;
                    }
                    if (e.equals("ms.channel.unauthorized")) throw new Denied(name()+" did not allow HomePad. Choose Allow on the TV.");
                    if (e.equals("ms.channel.timeOut")) throw new Said(name()+" is busy. Try Reconnect.");
                }
                if (t.isEmpty()) w.put("peer_"+id,n.peerKey);
                Ws mine = ws = n;
                used = System.currentTimeMillis();
                pool.submit(() -> { try { while (true) mine.read(0); } catch (IOException ignored) { } });
                n = null;
                return accepted;
            } catch (SocketTimeoutException e) {
                // During boot the socket may open before the remote service is ready.
                // A timeout is not a refusal; keep the saved pairing.
                if (up && wait < 20_000) throw new Said(name() + " is still connecting. Try again.");
                throw up ? new Said(name() + " got no answer. Try pairing again and choose Allow on the TV.") : silent();
            } catch (IOException | JSONException e) { throw up ? new Said(name() + " closed the connection. Try again.") : silent();
            } finally { if (n != null) n.close(); }
        }

        @Override void pair() throws Said {
            lock.lock();
            try {
                if (retired) throw silent();
                confirm();
                disconnect();
                register(true,key -> connect(key,45_000));
            } catch (IOException | JSONException e) { throw silent(); }
            finally { lock.unlock(); }
        }

        private void send(String method, JSONObject p) throws Said {
            lock.lock();
            try {
                link(6000,false);
                checkTap();
                ws.send(new JSONObject().put("method", method).put("params", p).toString());
                used = System.currentTimeMillis();
            } catch (IOException | JSONException e) {
                disconnect();
                throw new Said(name() + " didn’t confirm that press. Check the TV before trying again.");
            } finally { lock.unlock(); }
        }

        private void send(JSONObject p) throws Said { send("ms.remote.control", p); }

        private void raw(String k) throws Said {
            try { send(new JSONObject().put("Cmd", "Click").put("DataOfCmd", k).put("Option", "false").put("TypeOfRemote", "SendRemoteKey")); } catch (JSONException e) { throw silent(); }
        }

        @Override void key(String k) throws Said { raw(KEYS.get(k)[0]); }

        private String powerState() throws Said {
            try {
                JSONObject d = verified(ip());
                if (d.length()==0 && r.optBoolean("reportsPower")) {
                    try { d = verifiedInfo(ip()); }
                    catch (IOException | JSONException unavailable) { return "unknown"; }
                }
                return powerReading(d);
            } catch (IOException | JSONException e) { return null; }
        }

        // Unlike ordinary keys a failed write of KEY_POWER must never be replayed:
        // a lost acknowledgment can mean the TV already acted on it.
        private void toggleOnce() throws Said {
            try {
                checkTap();
                JSONObject params = new JSONObject().put("Cmd","Click").put("DataOfCmd","KEY_POWER")
                        .put("Option","false").put("TypeOfRemote","SendRemoteKey");
                ws.send(new JSONObject().put("method","ms.remote.control").put("params",params).toString());
            } catch (IOException | JSONException e) {
                throw new Said("Power not confirmed. Check the screen before trying again.");
            } finally { disconnect(); }
        }

        private void wakeOnly() throws Said {
            disconnect();
            wake();
            alreadyOn();
        }

        void alreadyOn() {
            lock.lock();
            try {
                w.put(powerKey(),null);
                clearExpectation();
            } finally { lock.unlock(); }
        }

        @Override void power(boolean on) throws Said { power(on,false); }

        void power(boolean on, boolean screenChecked) throws Said {
            lock.lock();
            try {
                if (retired) throw silent();
                String now = powerState();
                if (on && now == null && (screenChecked || lastOff() || r.has("rendererUdn") || w.get("renderer_"+id)!=null)) {
                    if (isOpen(ip(),port(8002))) throw new Said("Couldn't verify "+name()+". Check Wi-Fi and retry.");
                    wakeOnly();
                    return;
                }
                if ("unknown".equals(now)) {
                    if (!screenChecked) {
                        if (on && !isOpen(ip(),port(8002))) { wakeOnly(); return; }
                        throw new Said("Check the screen, then choose Power in "+name()+".");
                    }
                    long age = System.currentTimeMillis() - Math.abs(lastPower());
                    if (age >= 0 && age < 3500) throw new Said("Power was just sent. Check the screen first.");
                    // Use a fresh verified channel; a socket kept from before
                    // standby may accept a local write that never reaches the TV.
                    disconnect();
                    try { link(4000,true); }
                    catch (Denied e) { throw e; }
                    catch (Said e) {
                        if (!on || isOpen(ip(),port(8002))) throw e;
                        wakeOnly();
                        return;
                    }
                    // Suppress a second tap even if the write failed mid-frame.
                    try { toggleOnce(); }
                    catch (Said e) {
                        w.put(powerKey(),Long.toString(System.currentTimeMillis()));
                        throw e;
                    }
                    w.put(powerKey(),Long.toString(on ? System.currentTimeMillis() : -System.currentTimeMillis()));
                    expect(on);
                    return;
                }
                if (!on) {
                    if (now == null) throw silent();
                    if ("on".equals(now)) { link(6000,true); toggleOnce(); }
                    expect(false);
                    return;
                }
                if (!"on".equals(now)) {
                    if (ws != null) ws.close();
                    ws = null;
                    boolean toggle = "standby".equalsIgnoreCase(now) && !token().isEmpty();
                    if (r.optString("mac").isEmpty() && toggle) {
                        link(6000,true); toggleOnce();
                        toggle = false;
                    } else wake();
                    // A sleeping set can answer "standby" during boot. An immediate
                    // power toggle after Wake-on-LAN can put it right back to sleep.
                    long start = System.nanoTime();
                    while (System.nanoTime() - start < 12_000_000_000L) {
                        nap(550);
                        now = powerState();
                        if ("on".equals(now)) break;
                        if (toggle && "standby".equalsIgnoreCase(now) && System.nanoTime() - start > 3_000_000_000L) {
                            toggle = false;
                            link(6000,true); toggleOnce();
                        }
                    }
                    if (!"on".equals(now)) {
                        clearExpectation();
                        throw new Said(name() + " didn't turn on. Check Power On with Mobile.");
                    }
                }
                expect(true);
            } finally { lock.unlock(); }
        }

    }

    private static String mac(JSONObject r) {
        StringBuilder b = new StringBuilder();
        for (String x : r.optString("mac").toLowerCase(Locale.ROOT).split(":")) b.append(b.length() > 0 ? ":" : "").append(x.length() == 1 ? "0" + x : x);
        return b.toString();
    }

    // ---------------------------------------------------------------- Fire TV

    private final class Fire extends Tv {
        @Override void disconnect() {
            drop();
            presses.lock();
            try { closeKeys(); } finally { presses.unlock(); }
        }
        private Adb adb;
        private final Map<String,String> labels = new HashMap<>();
        private long used;
        private String connected;
        // Keep slow status/metadata reads completely off the button connection.
        private final ReentrantLock presses = new ReentrantLock(true);
        private Adb control;
        private FireKeys fast;
        private String target;
        private long lastKey;
        private ScheduledFuture<?> expiry;
        Fire(JSONObject r) throws JSONException {
            super(r);
        }

        @Override boolean mine(String ip) {
            String expected = identity();
            if (expected.isEmpty()) return false;
            try { return expected.equals(DeviceInfo.fireId(w, ip, port(60000))); }
            catch (IOException e) { return false; }
        }

        private String verify(String address) throws IOException {
            String found = DeviceInfo.fireId(w, address, port(60000));
            String expected = identity();
            if (expected.isEmpty() ? !address.equals(r.optString("ip")) : !expected.equals(found))
                throw new IOException("Different Fire TV");
            return found;
        }

        private void closeKeys() {
            if (expiry != null) expiry.cancel(false);
            if (control != null) control.close();
            control = null;
            fast = null;
        }

        private void keepKeys() {
            lastKey = System.nanoTime();
            if (expiry != null) expiry.cancel(false);
            long stamp = lastKey;
            expiry = idle.schedule(() -> {
                presses.lock();
                try { if (lastKey == stamp) closeKeys(); } finally { presses.unlock(); }
            }, 110, TimeUnit.SECONDS);
        }

        private Adb connectKeys(String address) throws IOException {
            try { verify(address); } catch (IOException e) { throw new MissingFire(e); }
            try { return new Adb(w.socket(address), address, port(5555), Adb.key(w,id), false, 5000); }
            catch (java.security.GeneralSecurityException e) { throw new IOException(e); }
        }

        private String fallbackMode() {
            return "android:" + identity() + ":" + System.currentTimeMillis()/86_400_000L;
        }

        private void ensureKeys() throws IOException {
            if (retired || denied || token().isEmpty()) throw new Adb.NotAllowed();
            long inactive = System.nanoTime() - lastKey;
            if (control != null && control.open && ip().equals(target) && inactive < TimeUnit.SECONDS.toNanos(105)) {
                if (fast == null || inactive < TimeUnit.SECONDS.toNanos(8)) return;
                if (fast.alive()) { keepKeys(); return; }
            }
            closeKeys();
            target = ip();
            control = connectKeys(target);
            String pref = "inputMode_" + id, previous = w.get(pref);
            String disabled = fallbackMode();
            if (!disabled.equals(previous)) {
                try { fast = FireKeys.open(control); }
                catch (IOException notReady) {
                    // No key has been sent yet. Don't put a second stream on a failed shell.
                    closeKeys();
                    control = connectKeys(target);
                }
                // Retry capability discovery another day: a sleeping Bluetooth remote may return.
                String mode = fast == null ? disabled : "events:" + identity();
                if (!mode.equals(previous)) w.put(pref, mode);
            }
            keepKeys();
        }

        private void prepare() {
            if (!presses.tryLock()) return;
            try {
                if (!retired && !token().isEmpty()) ensureKeys();
            } catch (IOException e) { closeKeys(); }
            finally { presses.unlock(); }
        }

        private void press(String button, String code) throws Said {
            for (int n = 0; ; n++) {
                boolean search;
                presses.lock();
                try {
                    quietUntil = System.currentTimeMillis() + 700;
                    ensureKeys();
                    checkTap();
                    if (fast != null) fast.press(button, code);
                    else control.shell("input keyevent " + code, 5000, true);
                    keepKeys();
                    return;
                } catch (Adb.Unconfirmed e) {
                    if (fast != null && fast.refused()) w.put("inputMode_" + id, fallbackMode());
                    closeKeys();
                    throw new Said(name() + " didn’t confirm that press. Check the TV before trying again.");
                } catch (Adb.NotAllowed e) {
                    closeKeys();
                    if (!retired) { denied = true; at = 0; }
                    throw new Said("Pair " + name() + " first.");
                } catch (IOException e) {
                    closeKeys();
                    if (n != 0) throw reason(e);
                    search = e instanceof MissingFire || e instanceof ConnectException;
                } finally {
                    quietUntil = System.currentTimeMillis() + 700;
                    presses.unlock();
                }
                if (search) find(true); // never take the status lock while holding the press lock
            }
        }

        private void drop() {
            if (adb != null) adb.close();
            adb = null;
            connected = null;
        }

        private boolean reusable() {
            return adb != null && adb.open && ip().equals(connected) && System.currentTimeMillis() - used < 30_000;
        }

        private Adb link(boolean ask) throws IOException {
            if (retired) throw new IOException("Room removed");
            if (!ask && reusable()) return adb;
            drop();
            String address = ip();
            String actual;
            try { actual = verify(address); }
            catch (IOException e) { throw new MissingFire(e); }
            try {
                java.security.KeyPair key = Adb.key(w, id);
                adb = new Adb(w.socket(address), address, port(5555), key, ask, 45_000);
                if (ask && !actual.equals(verify(address))) throw new IOException("TV changed during pairing");
            } catch (java.security.GeneralSecurityException e) { throw new IOException(e); }
            catch (IOException e) { drop(); throw e; }
            connected = address;
            remember(actual);
            used = System.currentTimeMillis();
            return adb;
        }

        @Override JSONObject ask() throws JSONException {
            lock.lock();
            try {
                for (int n = 0; n < 2; n++) {
                    String before = ip();
                    try {
                        // The room's local key is the approval, not the legacy
                        // "adb" marker. A silent OPEN never sends a new public key.
                        if (denied || (token().isEmpty() && w.get("adbkey_"+id)==null)) {
                            try { verify(before); }
                            catch (IOException e) { throw new MissingFire(e); }
                            try (Socket s = w.socket(before)) { s.connect(new InetSocketAddress(before, port(5555)), 1500); }
                            return st("pair");
                        }
                        String o = link(false).shell(FireNow.STATUS, 6000);
                        used = System.currentTimeMillis();
                        if (token().isEmpty()) token("adb");
                        return FireNow.parse(o, this::appLabel);
                    } catch (Adb.NotAllowed e) {
                        drop();
                        denied = true;
                        return st("pair");
                    } catch (IOException e) {
                        drop();
                        boolean refused = e instanceof ConnectException;
                        if (n == 0 && (!refused || !token().isEmpty())) {
                            if (e instanceof MissingFire || refused) find();
                            if (!ip().equals(before) || !(e instanceof MissingFire) && !refused) continue;
                        }
                        return st(refused ? "adb" : e instanceof SocketTimeoutException ? "busy" : "missing");
                    }
                }
                return st("missing");
            } finally { lock.unlock(); }
        }

        private String appLabel(String pkg) {
            if (labels.containsKey(pkg)) return labels.get(pkg);
            if (!pkg.matches("[a-zA-Z][\\w]*(?:\\.[\\w]+)+")) return "";
            String label;
            try {
                label = FireNow.label(adb.shell("cmd package resolve-activity --user 0 -a android.intent.action.MAIN"
                        + " -c android.intent.category.LEANBACK_LAUNCHER -p " + pkg, 1500));
            } catch (IOException e) { drop(); return w.appLabel(pkg); }
            if (label.isEmpty()) label = w.appLabel(pkg);
            labels.put(pkg,label);
            return label;
        }

        @Override void pair() throws Said {
            lock.lock();
            try {
                disconnect();
                try { link(true); }
                catch (MissingFire e) { find(true); link(true); }
                token("adb");
            } catch (IOException e) {
                if (e instanceof ConnectException || e instanceof MissingFire) throw reason(e);
                throw new Said(name() + " did not allow HomePad. Try again and choose Always allow on the TV.");
            } finally { lock.unlock(); }
        }

        private Said reason(IOException e) {
            if (e instanceof ConnectException) return new Said("ADB Debugging is off on " + name() + ". Check My Fire TV → Developer Options.");
            if (e instanceof MissingFire) return new Said(name() + " not found. Check power and home Wi-Fi.");
            if (e instanceof SocketTimeoutException) return new Said(name() + " timed out. Check Wi-Fi and try again.");
            return new Said(name() + " lost the connection. Check Wi-Fi and try again.");
        }

        @Override void key(String k) throws Said { press(k, KEYS.get(k)[1]); }

        @Override void power(boolean on) throws Said { press(on ? "wake" : "sleep", on ? "224" : "223"); expect(on); }

    }

    private static final class MissingFire extends IOException {
        MissingFire(IOException cause) { super(cause); }
    }

    // ---------------------------------------------------------------- LG

    private final class Lg extends Tv {
        @Override void disconnect() { drop(); }
        private Ws ws, pad;
        private long used;
        private int next;
        private Map<String, CompletableFuture<JSONObject>> open;
        private Map<String, String> apps, inputs;
        Lg(JSONObject r) throws JSONException {
            super(r);
            if (identity().isEmpty()) w.put("ip_" + id, null);
        }

        @Override boolean mine(String ip) {
            String expected = identity();
            if (expected.isEmpty()) return false;
            try { return expected.equals(DeviceInfo.lgId(w, ip, port(3001))); }
            catch (IOException | JSONException e) { return false; }
        }

        private void drop() { if (ws != null) ws.close(); if (pad != null) pad.close(); ws = pad = null; }

        private JSONObject say(Ws s, JSONObject m, int wait) throws IOException, JSONException { s.send(m.toString()); return new JSONObject(s.read(wait)); }

        private void link(boolean pairing) throws IOException, JSONException, Said {
            if (retired) throw new Said("That room is gone.");
            if (!pairing && ws != null && ws.open && System.currentTimeMillis() - used < 15_000) return;
            drop();
            register(pairing,this::connect);
        }

        private String connect(String key) throws IOException, JSONException, Said {
            Ws n = channel(port(3001),"/",key);
            boolean ok = false;
            String accepted;
            try {
                String actual = DeviceInfo.canonical(DeviceInfo.hello(n).getString("deviceUUID"));
                String expected = identity();
                if (expected.isEmpty() ? !ip().equals(r.optString("ip")) : !expected.equals(actual))
                    throw new IOException("Different webOS TV");
                say(n, new JSONObject().put("id", "sys").put("type", "request").put("uri", "ssap://system/getSystemInfo").put("payload", new JSONObject()), 6000); // newer TVs want this before pairing
                JSONObject a = say(n,LgHello.message(key),6000);
                if (a.optString("type").equals("response")) {
                    if (!key.isEmpty()) throw new Denied(pairHelp());
                    a = new JSONObject(n.read(45_000));
                }
                if (!a.optString("type").equals("registered")) {
                    if (key.isEmpty()) throw new Said(name() + " did not allow HomePad. Try pairing again and accept on its screen.");
                    if (a.optString("error").matches(".*40[13].*")) throw new Denied(pairHelp());
                    throw new Said(name()+" is busy. Try Reconnect.");
                }
                accepted = a.getJSONObject("payload").optString("client-key",key);
                if (accepted.isEmpty()) throw new Said(name()+" did not confirm pairing. Please retry.");
                remember(actual);
                if (key.isEmpty()) w.put("peer_"+id,n.peerKey);
                ok = true;
            } finally { if (!ok) n.close(); }
            ws = n;
            used = System.currentTimeMillis();
            apps = inputs = null;
            // A late close on the previous connection cannot fail this one's requests.
            Map<String,CompletableFuture<JSONObject>> replies = open = new ConcurrentHashMap<>();
            pool.submit(() -> {
                try { while (true) { JSONObject m = new JSONObject(n.read(0)); CompletableFuture<JSONObject> f = replies.remove(m.optString("id")); if (f != null) f.complete(m); } }
                catch (IOException | JSONException e) { n.close(); for (CompletableFuture<JSONObject> f : replies.values()) f.completeExceptionally(new IOException("closed")); }
            });
            return accepted;
        }

        private JSONObject req(String uri, JSONObject d) throws IOException, JSONException {
            String i = "r" + next++;
            CompletableFuture<JSONObject> f = new CompletableFuture<>();
            open.put(i, f);
            ws.send(new JSONObject().put("id", i).put("type", "request").put("uri", "ssap://" + uri).put("payload", d == null ? new JSONObject() : d).toString());
            try {
                JSONObject m = f.get(5, TimeUnit.SECONDS), p = m.optJSONObject("payload");
                if (m.optString("type").equals("error") || p != null && !p.optBoolean("returnValue", true)) throw new Refused(m.optString("error"));
                used = System.currentTimeMillis();
                return p == null ? new JSONObject() : p;
            } catch (InterruptedException | ExecutionException | TimeoutException e) { drop(); throw new IOException(e); } finally { open.remove(i); }
        }

        /** Answers the TV can live without. */
        private JSONObject soft(String uri) throws IOException, JSONException { try { return req(uri, null); } catch (Refused e) { return new JSONObject(); } }

        private void lists() throws IOException, JSONException {
            if (apps != null) return;
            Map<String, String> a = new LinkedHashMap<>(), b = new HashMap<>();
            JSONArray l = soft("com.webos.applicationManager/listLaunchPoints").optJSONArray("launchPoints");
            for (int i = 0; l != null && i < l.length(); i++) a.put(l.getJSONObject(i).optString("id"), l.getJSONObject(i).optString("title"));
            JSONArray d = soft("tv/getExternalInputList").optJSONArray("devices");
            for (int i = 0; d != null && i < d.length(); i++) b.put(d.getJSONObject(i).optString("appId"), d.getJSONObject(i).optString("label"));
            inputs = b; apps = a;
        }

        @Override JSONObject ask() throws IOException, JSONException, Said {
            if (!isOpen(ip(), port(3001))) throw new IOException("no answer");
            lock.lock();
            try {
                link(false);
                JSONObject p = soft("com.webos.service.tvpower/power/getPowerState");
                String cur = soft("com.webos.applicationManager/getForegroundAppInfo").optString("appId"), how = p.optString("state"), doing = p.optString("processing").toLowerCase(Locale.ROOT);
                if (p.length() == 0 ? cur.isEmpty() : how.isEmpty() || how.equals("Power Off") || how.equals("Suspend") || how.equals("Active Standby") || doing.contains("power off") || doing.contains("suspend") || doing.contains("active standby")) return st("off");
                lists();
                String title = apps.get(cur), app = match(title);
                JSONObject s = st("on");
                if (app == null) {
                    String input = inputs.get(cur);
                    String source = input != null && !input.isEmpty() ? input : title;
                    if (source == null || source.isEmpty()) source = cur.equals("com.webos.app.home") ? "Home" : cur;
                    if (!source.isEmpty()) s.put("show", source);
                    if (input != null || cur.isEmpty()) return s;
                } else s.put("app", app);
                JSONArray m = soft("com.webos.media/getForegroundAppInfo").optJSONArray("foregroundAppInfo");
                // Match media to the foreground app. A paused background player isn't what's on screen.
                for (int i = 0; m != null && i < m.length(); i++) {
                    JSONObject item = m.optJSONObject(i);
                    if (item == null || !cur.equals(item.optString("appId"))) continue;
                    String state = item.optString("playState");
                    boolean playing = "playing".equalsIgnoreCase(state);
                    if (!playing && (!"paused".equalsIgnoreCase(state) || s.has("np"))) continue;
                    JSONObject meta = item.optJSONObject("metadata");
                    String media = meta == null ? "" : meta.optString("title").trim();
                    if (media.isEmpty() || media.equals("null")) media = item.optString("title").trim();
                    if (media.equals("null") || media.equalsIgnoreCase(title)) media = "";
                    String sub = meta == null ? "" : FireNow.clean(meta.optString("subtitle",meta.optString("artist")));
                    JSONObject np = new JSONObject().put("title", media).put("sub", sub).put("playing", playing);
                    s.put("np",np);
                    if (playing) break;
                }
                return s;
            } finally { lock.unlock(); }
        }

        private String flat(String x) { return x == null ? "" : x.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9+]", "").replace("disneyplus", "disney+"); }
        private String match(String t) { for (String n : APPS) if (flat(n).equals(flat(t))) return n; return null; }

        @Override void pair() throws Said {
            lock.lock();
            try {
                link(true);
                if (r.optString("mac").isEmpty()) learnWakeAddress();
            }
            catch (SocketTimeoutException e) { throw new Said(name() + " did not allow HomePad. Try pairing again and accept on its screen."); }
            catch (IOException | JSONException e) { throw silent(); }
            finally { lock.unlock(); }
        }

        // Only ask a registered TV, and only keep the address for its active interface.
        private void learnWakeAddress() {
            try {
                JSONObject network = soft("com.webos.service.connectionmanager/getinfo");
                for (String key : new String[]{"wired", "wifi"}) {
                    JSONObject link = network.optJSONObject(key);
                    if (link == null || !ip().equals(link.optString("ipAddress"))) continue;
                    String address = DeviceInfo.canonical(link.optString("macAddress"));
                    if (address.matches("[0-9a-f]{2}(:[0-9a-f]{2}){5}") && !"00:00:00:00:00:00".equals(address))
                        r.put("mac", address);
                }
            } catch (IOException | JSONException ignored) { /* optional on older webOS versions */ }
        }

        private void go(Step f) throws Said {
            lock.lock();
            try {
                try { link(false); }
                catch (IOException e) { drop(); find(true); link(false); }
                checkTap();
                f.go();
                used = System.currentTimeMillis();
            } catch (Refused | JSONException e) {
                throw new Said(name() + " didn't accept that. Try again.");
            } catch (IOException e) {
                drop();
                throw new Said(name() + " didn’t confirm that press. Check the TV before trying again.");
            } finally { lock.unlock(); }
        }

        @Override void key(String k) throws Said {
            go(() -> {
                if (pad == null || !pad.open) {
                    URI u = URI.create(req("com.webos.service.networkinput/getPointerInputSocket", null).getString("socketPath"));
                    boolean tls = "wss".equals(u.getScheme());

                    if ((!tls && !"ws".equals(u.getScheme())) || !ip().equals(u.getHost()) ||
                            u.getRawUserInfo()!=null || u.getRawFragment()!=null) throw new IOException("Unexpected pointer target");
                    pad = new Ws(w.socket(ip()), ip(), u.getPort()>0 ? u.getPort() : tls ? 3001 : 3000,
                            u.getRawPath() + (u.getRawQuery()==null ? "" : "?"+u.getRawQuery()), tls, 4000);
                }
                checkTap();
                pad.send("type:button\nname:" + KEYS.get(k)[2] + "\n\n");
            });
        }

        @Override void power(boolean on) throws Said {
            if (on) wake();
            else go(() -> ws.send(new JSONObject().put("id", "off").put("type", "request").put("uri", "ssap://system/turnOff").put("payload", new JSONObject()).toString())); // the TV may go before it answers
            expect(on);
        }
    }

    private interface Step { void go() throws IOException, JSONException, Said; }
    private static final class Refused extends IOException { Refused(String m) { super(m); } }
}
