package app.homepad;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

final class Upnp {
    private static final String SERVICE = "urn:schemas-upnp-org:service:";
    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String INSTANCE = "<InstanceID>0</InstanceID>";
    private static final String MASTER = "<Channel>Master</Channel>";

    record Service(String type, URI url) {}
    record Renderer(Ssdp.Advertisement ad, String name, Service playback, Service volume) {}
    record Response(int status, String body) {}
    enum Command { PLAY, PAUSE, STOP, LOWER, RAISE }

    interface Http {
        String get(URI url) throws IOException;
        Response post(URI url, String action, String body) throws IOException;
    }

    private final Http http;

    Upnp(Http http) {
        this.http = http;
    }

    private static Element xml(String text) throws IOException {
        // Parse the very same characters we inspect; do not let a declaration change encoding.
        if (text.contains("<!DOCTYPE") || text.contains("<!ENTITY"))
            throw new IOException("Unsafe XML from the renderer.");
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External references are not supported.");
            });
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            return builder.parse(new InputSource(new StringReader(text))).getDocumentElement();
        } catch (SAXException | ParserConfigurationException e) {
            throw new IOException("Unreadable XML from the renderer.", e);
        }
    }

    private static Element child(Element parent, String tag) {
        if (parent == null) return null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element element && tag.equals(element.getLocalName())) return element;
        }
        return null;
    }

    private static String text(Element parent, String tag) {
        Element field = child(parent, tag);
        if (field == null) return "";
        StringBuilder value = new StringBuilder();
        for (Node n = field.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE)
                value.append(n.getNodeValue());
        }
        return value.toString().trim();
    }

    Renderer describe(Ssdp.Advertisement ad) throws IOException {
        Element root = xml(http.get(ad.location()));
        Element device = child(root, "device");
        String type = text(device, "deviceType");
        if (!type.startsWith(Ssdp.RENDERER) || !type.substring(Ssdp.RENDERER.length()).matches("[1-9]\\d*")
                || !ad.id().equals(text(device, "UDN")))
            throw new IOException("Device changed. Find your TV again.");
        String name = text(device, "friendlyName").replaceAll("[\\p{Cntrl}\\p{Cf}]", "");
        if (name.isEmpty() || name.length() > 96) name = "Media renderer";
        String sender = ad.location().getHost();
        String urlBase = text(root, "URLBase");
        URI base = urlBase.isEmpty() ? ad.location() : Ssdp.endpoint(null, urlBase, sender);
        Element list = child(device, "serviceList");
        Service playback = null;
        Service volume = null;
        for (Node n = list == null ? null : list.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element entry) || !"service".equals(entry.getLocalName())) continue;
            String service = text(entry, "serviceType");
            if (!service.startsWith(SERVICE)) continue;
            String suffix = service.substring(SERVICE.length());
            if (!suffix.matches("(AVTransport|RenderingControl):[1-9]\\d{0,2}")) continue;
            Service control = new Service(service, Ssdp.endpoint(base, text(entry, "controlURL"), sender));
            if (suffix.startsWith("AVTransport:")) playback = control;
            else volume = control;
        }
        if (playback == null && volume == null) throw new IOException("No compatible controls advertised.");
        return new Renderer(ad, name, playback, volume);
    }

    private Element invoke(Service service, String action, String arguments) throws IOException {
        if (service == null) throw new IOException("This control is unavailable.");
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"" + SOAP + "\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + service.type() + "\">"
                + INSTANCE + arguments + "</u:" + action + "></s:Body></s:Envelope>";
        Response response = http.post(service.url(), service.type() + "#" + action, body);
        Element envelope = xml(response.body());
        Element reply = child(envelope, "Body");
        Element fault = child(reply, "Fault");
        if (fault != null) {
            String code = text(child(child(fault, "detail"), "UPnPError"), "errorCode");
            throw new IOException("TV declined " + action + (code.matches("\\d{3}") ? " (" + code + ")" : "") + ".");
        }
        Element result = child(reply, action + "Response");
        if (response.status() != 200 || !"Envelope".equals(envelope.getLocalName())
                || !SOAP.equals(envelope.getNamespaceURI()) || result == null
                || !service.type().equals(result.getNamespaceURI()))
            throw new IOException("Unexpected response from the TV.");
        return result;
    }

    String send(Ssdp.Advertisement ad, Command command) throws IOException {
        // Never reuse old control URLs. Re-check the selected device's identity and services.
        Renderer tv = describe(ad);
        switch (command) {
            case PLAY -> invoke(tv.playback(), "Play", "<Speed>1</Speed>");
            case PAUSE -> invoke(tv.playback(), "Pause", "");
            case STOP -> invoke(tv.playback(), "Stop", "");
            case LOWER, RAISE -> {
                Element result = invoke(tv.volume(), "GetVolume", MASTER);
                String value = text(result, "CurrentVolume");
                if (!value.matches("\\d{1,3}") || Integer.parseInt(value) > 100)
                    throw new IOException("Unsupported volume range.");
                int current = Integer.parseInt(value);
                int next = current + (command == Command.RAISE ? 1 : -1);
                if (next < 0 || next > 100) return "Volume limit · " + current;
                invoke(tv.volume(), "SetVolume", MASTER + "<DesiredVolume>" + next + "</DesiredVolume>");
                return "Volume set to " + next;
            }
        }
        return switch (command) {
            case PLAY -> "Play accepted";
            case PAUSE -> "Pause accepted";
            default -> "Stop accepted";
        };
    }
}
