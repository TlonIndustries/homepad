package app.homepad;

import java.io.IOException;
import java.net.*;

/** What the TV code needs from the phone: a way onto the home Wi-Fi and a place to keep pairings. */
interface TvWire {
    /** An unconnected socket that uses Wi-Fi even when the phone prefers mobile data. */
    Socket socket() throws IOException;
    default Socket socket(String address) throws IOException { return socket(); }
    URLConnection open(URL u) throws IOException;
    void use(DatagramSocket s) throws IOException;
    default void multicast(DatagramSocket s) throws IOException { use(s); }
    /** Directed broadcast on the link containing this TV, if available. */
    default InetAddress broadcast(InetAddress tv) throws IOException { return null; }
    boolean home();
    /** The household link is narrower than just having Wi-Fi. */
    default boolean homeLink() { return home(); }
    default String appLabel(String pkg) { return ""; }
    String get(String key);
    void put(String key, String value); // null = forget
    void log(String what, Throwable e);
}
