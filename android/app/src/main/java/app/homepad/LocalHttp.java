package app.homepad;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Connections are supplied by the selected Wi-Fi network, not the default HTTP client. */
final class LocalHttp implements Upnp.Http {
    interface Connector {
        HttpURLConnection open(URI endpoint) throws IOException;
    }

    private final Connector connector;

    LocalHttp(Connector connector) {
        this.connector = connector;
    }

    @Override public String get(URI url) throws IOException {
        return request(url, null, null).body();
    }

    @Override public Upnp.Response post(URI url, String action, String body) throws IOException {
        return request(url, action, body);
    }

    private Upnp.Response request(URI url, String action, String body) throws IOException {
        HttpURLConnection connection = connector.open(url);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(1600);
            connection.setReadTimeout(2200);
            if (action != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                connection.setRequestProperty("SOAPACTION", "\"" + action + "\"");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream stream = connection.getOutputStream()) {
                    stream.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            boolean fault = status == 500 && action != null;
            if (!fault && status != 200) throw new IOException("TV returned HTTP " + status + ".");
            try (InputStream stream = fault ? connection.getErrorStream() : connection.getInputStream()) {
                if (stream == null) throw new IOException("Empty response from the TV.");
                ByteArrayOutputStream result = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                for (int count; (count = stream.read(chunk)) != -1; ) {
                    if (result.size() + count > 256 * 1024 || System.nanoTime() > deadline
                            || Thread.currentThread().isInterrupted())
                        throw new IOException("Response too large or slow.");
                    result.write(chunk, 0, count);
                }
                return new Upnp.Response(status, new String(result.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }
}
