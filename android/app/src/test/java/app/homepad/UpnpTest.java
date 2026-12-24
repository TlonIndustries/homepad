package app.homepad;

import org.junit.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static app.homepad.Upnp.Command.*;
import static org.junit.Assert.*;

public class UpnpTest {
    private static final String HOST = "http://10.42.0.3:1234";
    private static final Ssdp.Advertisement AD = new Ssdp.Advertisement("uuid:fixture",
            URI.create(HOST + "/device/info.xml"));
    private static final String AV = "urn:schemas-upnp-org:service:AVTransport:2";
    private static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";
    private static final String PLAYBACK = "<service><serviceType>" + AV + "</serviceType>"
            + "<controlURL>av</controlURL></service>";
    private static final String DEVICE = "<root xmlns='urn:schemas-upnp-org:device-1-0'><device>"
            + "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</deviceType>"
            + "<friendlyName>Fixture &amp; Co.</friendlyName><UDN>uuid:fixture</UDN>"
            + "<serviceList>" + PLAYBACK + "<service><serviceType>" + RC + "</serviceType>"
            + "<controlURL>/audio</controlURL></service></serviceList></device></root>";

    private static final class FakeTv implements Upnp.Http {
        String descriptor = DEVICE;
        String volume = "42";
        final List<String> actions = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        String fault;
        int reads;

        @Override public String get(URI url) {
            assertEquals(AD.location(), url);
            reads++;
            return descriptor;
        }

        @Override public Upnp.Response post(URI url, String action, String body) {
            assertEquals(HOST + (action.startsWith(AV) ? "/device/av" : "/audio"), url.toString());
            assertTrue(body.contains("<InstanceID>0</InstanceID>"));
            actions.add(action);
            bodies.add(body);
            String tag = action.split("#")[1] + "Response";
            String data = tag.equals("GetVolumeResponse") ? "<CurrentVolume>" + volume + "</CurrentVolume>" : "";
            String reply = "<s:Envelope xmlns:s='http://schemas.xmlsoap.org/soap/envelope/'><s:Body>"
                    + (fault != null ? fault : "<u:" + tag + " xmlns:u='" + action.split("#")[0] + "'>"
                    + data + "</u:" + tag + ">") + "</s:Body></s:Envelope>";
            return new Upnp.Response(fault == null ? 200 : 500, reply);
        }
    }

    private final FakeTv fake = new FakeTv();
    private final Upnp remote = new Upnp(fake);

    @Test public void descriptionDoesNotSendCommands() throws Exception {
        Upnp.Renderer tv = remote.describe(AD);
        assertEquals("Fixture & Co.", tv.name());
        assertEquals(HOST + "/device/av", tv.playback().url().toString());
        assertEquals(HOST + "/audio", tv.volume().url().toString());
        assertTrue(fake.actions.isEmpty());
    }

    @Test public void resolvesRelativePathsAgainstSameDeviceUrlBase() throws Exception {
        fake.descriptor = DEVICE.replace("<device>", "<URLBase>" + HOST + "/base/</URLBase><device>");
        assertEquals(HOST + "/base/av", remote.describe(AD).playback().url().toString());
    }

    @Test public void sendsOnlyTheRequestedPlaybackActionAtTheAdvertisedVersion() throws Exception {
        remote.send(AD, PLAY);
        remote.send(AD, PAUSE);
        remote.send(AD, STOP);
        assertEquals(List.of(AV + "#Play", AV + "#Pause", AV + "#Stop"), fake.actions);
        assertTrue(fake.bodies.get(0).contains("<Speed>1</Speed>"));
        assertFalse(fake.bodies.get(1).contains("<Speed>"));
        assertEquals(3, fake.reads);
    }

    @Test public void changesVolumeOneUnitRelativeToAFreshReading() throws Exception {
        assertEquals("Volume set to 43", remote.send(AD, RAISE));
        fake.volume = "9";
        assertEquals("Volume set to 8", remote.send(AD, LOWER));
        assertEquals(List.of(RC + "#GetVolume", RC + "#SetVolume", RC + "#GetVolume", RC + "#SetVolume"),
                fake.actions);
        for (String body : fake.bodies) assertTrue(body.contains("<Channel>Master</Channel>"));
        assertTrue(fake.bodies.get(1).contains("<DesiredVolume>43</DesiredVolume>"));
        assertTrue(fake.bodies.get(3).contains("<DesiredVolume>8</DesiredVolume>"));
    }

    @Test public void neverWritesOutOfRangeOrUnparseableVolume() throws Exception {
        fake.volume = "100";
        remote.send(AD, RAISE);
        fake.volume = "0";
        remote.send(AD, LOWER);
        for (String bad : new String[]{"101", "-1", "", "abc"}) {
            fake.volume = bad;
            assertThrows(IOException.class, () -> remote.send(AD, LOWER));
        }
        assertFalse(fake.actions.contains(RC + "#SetVolume"));
    }

    @Test public void doesNotUseUnavailableServicesOrStaleAddresses() throws Exception {
        fake.descriptor = DEVICE.replace(PLAYBACK, "");
        assertNull(remote.describe(AD).playback());
        assertThrows(IOException.class, () -> remote.send(AD, PLAY));
        fake.descriptor = DEVICE.replace("uuid:fixture", "uuid:other");
        assertThrows(IOException.class, () -> remote.send(AD, RAISE));
        assertTrue(fake.actions.isEmpty());
    }

    @Test public void rejectsUnsafeDescriptorsBeforeAnyPost() {
        for (String bad : new String[]{
                DEVICE.replace(">/audio<", ">http://10.42.0.4/control<"),
                DEVICE.replace(">av<", ">//other.invalid/<"),
                DEVICE.replace("<device>", "<URLBase>http://other.invalid/</URLBase><device>"),
                "<!DOCTYPE root [<!ENTITY field SYSTEM 'file:///unused'>]>" + DEVICE,
                DEVICE.replace("MediaRenderer", "MediaServer")}) {
            fake.descriptor = bad;
            assertThrows(IOException.class, () -> remote.send(AD, PLAY));
        }
        assertTrue(fake.actions.isEmpty());
    }

    @Test public void soapErrorsAndWrongRepliesAreNotSuccess() {
        fake.fault = "<s:Fault><detail><UPnPError><errorCode>701</errorCode></UPnPError></detail></s:Fault>";
        IOException fault = assertThrows(IOException.class, () -> remote.send(AD, PLAY));
        assertTrue(fault.getMessage().contains("701"));
        fake.fault = "<PlayResponse/>";
        assertThrows(IOException.class, () -> remote.send(AD, PLAY));
    }
}
