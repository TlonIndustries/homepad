package app.homepad;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class WifiRemote {
    final Network network;
    final LinkAddress link;
    private final Upnp upnp;

    static WifiRemote current(ConnectivityManager manager) throws IOException {
        Network network = manager.getActiveNetwork();
        NetworkCapabilities caps = manager.getNetworkCapabilities(network);
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            LinkProperties properties = manager.getLinkProperties(network);
            if (properties != null) {
                for (LinkAddress address : properties.getLinkAddresses()) {
                    if (address.getAddress() instanceof Inet4Address && address.getAddress().isSiteLocalAddress())
                        return new WifiRemote(network, address);
                }
            }
        }
        throw new IOException("Connect to your home Wi-Fi without a VPN and try again.");
    }

    private WifiRemote(Network network, LinkAddress link) {
        this.network = network;
        this.link = link;
        upnp = new Upnp(new LocalHttp(this::open));
    }

    private HttpURLConnection open(URI url) throws IOException {
        Ssdp.checkPeer(link.getAddress().getHostAddress(), link.getPrefixLength(), url.getHost());
        return (HttpURLConnection) network.openConnection(url.toURL(), Proxy.NO_PROXY);
    }

    boolean sameLink(WifiRemote other) {
        return network.equals(other.network) && link.equals(other.link);
    }

    String send(ConnectivityManager manager, Upnp.Renderer selected, Upnp.Command action) throws IOException {
        return send(manager, selected, action, () -> true);
    }

    String send(ConnectivityManager manager, Upnp.Renderer selected, Upnp.Command action,
                BooleanSupplier stillSelected) throws IOException {
        WifiRemote active = current(manager);
        if (!sameLink(active))
            throw new IOException("Wi-Fi changed. Find the TV again.");
        // A widget room change can land during description lookup or between GetVolume and SetVolume.
        return new Upnp(new LocalHttp(url -> {
            if (!stillSelected.getAsBoolean()) throw new IOException("Remote request expired.");
            return open(url);
        })).send(selected.ad(), action);
    }

    private List<Ssdp.Advertisement> search() throws IOException {
        Map<String, Ssdp.Advertisement> replies = new LinkedHashMap<>();
        InetAddress local = link.getAddress();
        try (MulticastSocket socket = new MulticastSocket(null)) {
            socket.bind(new InetSocketAddress(local, 0));
            network.bindSocket(socket);
            socket.setNetworkInterface(NetworkInterface.getByInetAddress(local));
            socket.setTimeToLive(2);
            socket.setSoTimeout(250);
            byte[] query = Ssdp.SEARCH.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(query, query.length, InetAddress.getByName(Ssdp.GROUP), Ssdp.PORT));
            byte[] data = new byte[8192];
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2400);
            while (System.nanoTime() < until && replies.size() < 12 && !Thread.currentThread().isInterrupted()) {
                DatagramPacket response = new DatagramPacket(data, data.length);
                try {
                    socket.receive(response);
                } catch (SocketTimeoutException timeout) {
                    continue;
                }
                if (response.getLength() == data.length) continue;
                String packet = new String(data, 0, response.getLength(), StandardCharsets.US_ASCII);
                try {
                    Ssdp.Advertisement ad = Ssdp.parse(packet, response.getAddress().getHostAddress(),
                            local.getHostAddress(), link.getPrefixLength());
                    replies.putIfAbsent(ad.id(), ad);
                } catch (IOException ignored) {
                    // Ignore unrelated, malformed and off-link responses.
                }
            }
        }
        return new ArrayList<>(replies.values());
    }

    record Results(List<Upnp.Renderer> devices, int skipped) {}

    Results discover() throws IOException, InterruptedException {
        List<Callable<Upnp.Renderer>> tasks = new ArrayList<>();
        for (Ssdp.Advertisement ad : search()) tasks.add(() -> upnp.describe(ad));
        List<Upnp.Renderer> devices = new ArrayList<>();
        ExecutorService reads = Executors.newFixedThreadPool(4);
        try {
            for (Future<Upnp.Renderer> result : reads.invokeAll(tasks, 5, TimeUnit.SECONDS)) {
                if (!result.isCancelled()) {
                    try {
                        devices.add(result.get());
                    } catch (ExecutionException ignored) {
                        // One incompatible descriptor must not hide other devices.
                    }
                }
            }
        } finally {
            reads.shutdownNow();
        }
        return new Results(devices, tasks.size() - devices.size());
    }
}
