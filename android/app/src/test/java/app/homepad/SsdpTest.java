package app.homepad;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

public class SsdpTest {
    private static final String LOCAL = "10.42.0.2";
    private static final String PEER = "10.42.0.3";
    private static final String LOCATION = "http://" + PEER + ":1234/device/info.xml";
    private static final String REPLY = "HTTP/1.1 200 OK\r\n"
            + "sT: " + Ssdp.RENDERER + "1\r\n"
            + "USN: uuid:fixture::" + Ssdp.RENDERER + "1\r\n"
            + "Location: " + LOCATION + "\r\n\r\n";

    @Test public void discoveryIsRendererSpecific() throws Exception {
        assertTrue(Ssdp.SEARCH.startsWith("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n"));
        assertTrue(Ssdp.SEARCH.endsWith("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"));
        Ssdp.Advertisement ad = Ssdp.parse(REPLY, PEER, LOCAL, 24);
        assertEquals("uuid:fixture", ad.id());
        assertEquals(LOCATION, ad.location().toString());
    }

    @Test public void rejectsDifferentServicesAndAmbiguousReplies() {
        for (String bad : new String[] {
                REPLY.replace("MediaRenderer", "MediaServer"), REPLY.replace("200", "302"),
                REPLY.replace("USN:", "OTHER:"), REPLY.replace("::", "--"),
                REPLY.replace("sT:", "Location: " + LOCATION + "\r\nST:")}) {
            assertThrows(IOException.class, () -> Ssdp.parse(bad, PEER, LOCAL, 24));
        }
    }

    @Test public void restrictsUnicastToOtherPrivateHostsOnLink() throws Exception {
        Ssdp.checkPeer("172.31.1.1", 16, "172.31.9.2");
        Ssdp.checkPeer("192.168.1.1", 23, "192.168.0.2");
        for (String other : new String[]{LOCAL, "10.42.0.0", "10.42.0.255", "10.42.1.2",
                "127.0.0.1", "169.254.1.1", "10.042.0.3", "invalid", "::1", "239.255.255.250"}) {
            assertThrows(IOException.class, () -> Ssdp.checkPeer(LOCAL, 24, other));
        }
        assertThrows(IOException.class, () -> Ssdp.checkPeer("192.0.2.1", 24, "192.0.2.2"));
        assertThrows(IOException.class, () -> Ssdp.checkPeer("172.32.0.1", 24, "172.32.0.2"));
    }

    @Test public void rejectsOtherHostsAndNonHttpLocations() {
        for (String bad : new String[]{"http://10.42.0.4/tv", "http://example.invalid",
                "http://user@" + PEER, "http://" + PEER + "@other.invalid", "file:///tv",
                "http://[::1]/", "/relative", "http://" + PEER + ":65536", "http://" + PEER + ":0",
                "http://" + PEER + "/#frag", "http://" + PEER + "\\@other.invalid", "//other.invalid"}) {
            assertThrows(IOException.class, () -> Ssdp.parse(REPLY.replace(LOCATION, bad), PEER, LOCAL, 24));
        }
    }
}
