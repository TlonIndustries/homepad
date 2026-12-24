package app.homepad;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class LocalHttpTest {
    private static final URI ENDPOINT = URI.create("http://10.42.0.3/control");

    private static class FakeConnection extends HttpURLConnection {
        final ByteArrayOutputStream request = new ByteArrayOutputStream();
        byte[] data = "<response/>".getBytes(StandardCharsets.UTF_8);
        boolean closed;

        FakeConnection(int status) throws IOException {
            super(ENDPOINT.toURL());
            responseCode = status;
        }

        @Override public void connect() { fail("Real connections are not allowed."); }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { closed = true; }
        @Override public int getResponseCode() { return responseCode; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(data); }
        @Override public OutputStream getOutputStream() { return request; }
    }

    @Test public void neverFollowsRedirectsForDescriptionOrControl() throws Exception {
        for (int code : new int[]{301, 302, 303, 307, 308}) {
            FakeConnection connection = new FakeConnection(code);
            LocalHttp http = new LocalHttp(url -> connection);
            assertThrows(IOException.class, () -> http.get(ENDPOINT));
            assertFalse(connection.getInstanceFollowRedirects());
            assertThrows(IOException.class, () -> http.post(ENDPOINT, "action", "body"));
            assertFalse(connection.getInstanceFollowRedirects());
            assertTrue(connection.closed);
        }
    }

    @Test public void soapActionIsQuotedAndBodyUsesUtf8() throws Exception {
        FakeConnection connection = new FakeConnection(200);
        LocalHttp http = new LocalHttp(url -> connection);
        assertEquals("<response/>", http.post(ENDPOINT, "service#Play", "<request/>").body());
        assertEquals("POST", connection.getRequestMethod());
        assertEquals("\"service#Play\"", connection.getRequestProperty("SOAPACTION"));
        assertEquals("text/xml; charset=\"utf-8\"", connection.getRequestProperty("Content-Type"));
        assertEquals("<request/>", connection.request.toString("UTF-8"));
        assertTrue(connection.getConnectTimeout() > 0);
        assertTrue(connection.getReadTimeout() > 0);
        assertTrue(connection.closed);
    }

    @Test public void limitsResponseSizeEvenWithoutContentLength() throws Exception {
        FakeConnection connection = new FakeConnection(200);
        connection.data = new byte[256 * 1024 + 1];
        assertThrows(IOException.class, () -> new LocalHttp(url -> connection).get(ENDPOINT));
        assertTrue(connection.closed);
    }
}
