package app.homepad;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class TvHubTest {
    private static final class Advertisements implements TvWire {
        final HashMap<Integer,String> replies = new HashMap<>();
        public Socket socket() throws IOException { throw new ConnectException("Not enabled"); }
        public URLConnection open(URL url) throws IOException {
            String body = replies.get(url.getPort());
            if (body == null) throw new IOException("Unexpected request");
            return new HttpURLConnection(url) {
                public void connect() {}
                public void disconnect() {}
                public boolean usingProxy() { return false; }
                public int getResponseCode() { return 200; }
                public InputStream getInputStream() {
                    return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                }
            };
        }
        public void use(DatagramSocket s) { throw new AssertionError(); }
        public boolean home() { return true; }
        public String get(String key) { return null; }
        public void put(String key,String value) { throw new AssertionError("Discovery mutated a pairing"); }
        public void log(String message,Throwable e) { throw new AssertionError(e); }
    }

    @Test public void advertisedFireDevicesWithTheSameNameStaySeparateAcrossAddressChanges() {
        Advertisements wire = new Advertisements();
        Discovery discovery = new Discovery(wire);
        Discovery.Reply reply = new Discovery.Reply();
        String host = "192.0.2.202";
        reply.accept(host, "HTTP/1.1 200 OK\r\nLOCATION: http://"+host+":60000/dd.xml\r\n");
        assertTrue(reply.fire);
        String xml = "<root><device><deviceType>urn:example:device:tvdevice:1</deviceType>"
                + "<friendlyName>Amber</friendlyName><UDN>uuid:demo-a</UDN></device></root>";
        wire.replies.put(60000,xml);
        TvHub.Device first = TvHub.device(discovery.identify(host,reply,""));
        assertTrue(first.adbOff());
        assertEquals("fire",TvHub.kind(first.id()));
        assertEquals(first.id(),TvHub.device(discovery.identify("192.0.2.203",reply,"")).id());
        wire.replies.put(60000,xml.replace("demo-a","demo-b"));
        assertNotEquals(first.id(),TvHub.device(discovery.identify(host,reply,"")).id());
        assertNull(discovery.identify(host,new Discovery.Reply(),""));
    }

    @Test public void discoveryPinsTheSamsungRendererOnlyWithAnIdentifiedDevice() {
        Advertisements wire = new Advertisements();
        Discovery discovery = new Discovery(wire);
        Discovery.Reply reply = new Discovery.Reply();
        String host = "192.0.2.201";
        reply.accept(host,"HTTP/1.1 200 OK\r\nST: SamsungTV\r\n");
        wire.replies.put(9197,"<root><device><UDN>uuid:demo-panel</UDN></device></root>");
        wire.replies.put(8001,"{\"device\":{\"name\":\"Amber\"}}");
        assertNull(discovery.identify(host,reply,""));
        wire.replies.put(8001,"{\"device\":{\"name\":\"Amber\",\"wifiMac\":\"02:ab:ac:ad:ae:af\",\"PowerState\":\"on\"}}");
        JSONObject found = discovery.identify(host,reply,"");
        assertEquals("uuid:demo-panel",found.optString("rendererUdn"));
        assertTrue(found.optBoolean("reportsPower"));
        assertEquals("samsung",TvHub.device(found).kind());
    }

    @Test public void partialPlaybackAndRefusalAreUnambiguous() throws Exception {
        JSONObject media = new JSONObject().put("playing",true);
        JSONObject state = new JSONObject().put("state","on").put("show","Orbit").put("np",media);
        assertEquals(new TvHub.Status("on","Orbit · Playing","",false), TvHub.describe(state));
        media.put("playing",false).put("title","Comets");
        assertEquals(new TvHub.Status("on","Orbit · Paused","Comets",false),TvHub.describe(state));
        assertEquals("Needs pairing",TvHub.describe(state.put("state","pair")).title());
        assertEquals("Pairing refused",TvHub.describe(state.put("rePair",true)).title());
        assertEquals("TV not found",TvHub.describe(state.put("state","missing")).title());
    }

    @Test public void firstLaunchOverPreviousPreferencesPreservesRendererBooksShortcutsAndWidgets() {
        Context c = RuntimeEnvironment.getApplication();
        String id = "uuid:demo-speaker";
        String book = "31d6880d-2c69-4498-9855-a4c1263101de";
        c.getSharedPreferences("rooms",0).edit().putString(id,"Atrium").putString("selected",id).apply();
        c.getSharedPreferences("widget",0).edit().putString("generation","before").apply();
        c.getSharedPreferences("shortcuts",0).edit().putString("order","example.reader/.Shelf").apply();
        c.getSharedPreferences("books",0).edit().putString("title:"+book,"The Orchard").putInt("size:"+book,8)
                .putInt("section:"+book,3).putInt("row:"+book,43).putString("open:17",book)
                .putInt("page:17",2).putInt("offset:17",31).putBoolean("night:17",true).apply();
        c.getSharedPreferences("updates",0).edit().putBoolean("asked",true)
                .putLong("checked",System.currentTimeMillis()).apply();
        try (var activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertNotNull(activity.get());
            RemoteWidget.Room room = RemoteWidget.Room.current(c);
            assertEquals(new RemoteWidget.Room(id,"Atrium","before"),room);
            assertFalse(TvHub.vendor(id));
            Intent previous = new Intent("PLAY").setData(Uri.parse("homepad://remote/before")).putExtra("room",id);
            assertEquals(Upnp.Command.PLAY,RemotePress.command(previous,0,room));
            assertEquals("example.reader/.Shelf",c.getSharedPreferences("shortcuts",0).getString("order",null));
            Books books = new Books(c);
            assertEquals("The Orchard",books.title(book));
            assertEquals(new Books.Place(book,3,43),books.resume(book));
            assertEquals(new Books.Place(book,2,31),books.displayed(17));
            assertTrue(books.night(17));
        }
    }

    @Test public void forgetOnlyClearsTheChosenPairing() {
        Context c = RuntimeEnvironment.getApplication();
        for (String id : new String[]{"fire:one","fire:two"})
            c.getSharedPreferences("tv_"+id,0).edit().putString("device","demo").apply();
        TvHub hub = new TvHub(c);
        hub.forget("fire:one");
        assertTrue(c.getSharedPreferences("tv_fire:one",0).getAll().isEmpty());
        assertTrue(c.getSharedPreferences("tv_fire:two",0).contains("device"));
        assertThrows(IOException.class,()->hub.send("fire:two","left",()->false));
    }
}
