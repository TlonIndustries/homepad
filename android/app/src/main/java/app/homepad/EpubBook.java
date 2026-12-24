package app.homepad;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

/** Reads the package at open time and only the requested spine document and its local artwork. */
final class EpubBook implements AutoCloseable {
    private static final int MIB = 1024 * 1024;
    private static final int MAX_ITEMS = 10_000;
    private static final int MAX_TEXT = 800;
    private final ZipFile zip;
    private final List<String> sections = new ArrayList<>();
    private final String title;

    static final class Row {
        final String text;
        final int heading;
        final byte[] image;
        final String alt;

        private Row(String text, int heading, byte[] image, String alt) {
            this.text = text;
            this.heading = heading;
            this.image = image;
            this.alt = alt;
        }
    }

    EpubBook(File file) throws IOException {
        checkArchive(file);
        zip = new ZipFile(file);
        try {
            if (zip.size() > 16_384) throw new IOException("Too many EPUB files.");
            Container container = new Container();
            parse("META-INF/container.xml", 64 * 1024, container);
            if (container.path == null) throw new IOException("Missing EPUB package.");
            PackageInfo info = new PackageInfo(container.path);
            parse(container.path, MIB, info);
            for (String id : info.spine) {
                String path = info.manifest.get(id);
                if (path != null) sections.add(path);
            }
            if (sections.isEmpty()) throw new IOException("No readable EPUB sections.");
            String name = label(info.title.toString());
            if (name.isEmpty()) name = clean(file.getName().replaceFirst("(?i)\\.epub$", ""));
            title = name.isEmpty() ? "Untitled" : name;
        } catch (IOException | RuntimeException e) {
            zip.close();
            throw e;
        }
    }

    String title() { return title; }
    int count() { return sections.size(); }

    List<Row> chapter(int index) throws IOException {
        if (index < 0 || index >= count()) throw new IOException("No such EPUB section.");
        Chapter chapter = new Chapter(sections.get(index));
        parse(chapter.path, 2 * MIB, chapter);
        return chapter.rows;
    }

    @Override public void close() throws IOException { zip.close(); }

    // ZipFile allocates its directory index before size() can be checked. Bound the ordinary
    // ZIP end record first, including the case where a ZIP comment follows it (no ZIP64).
    private static void checkArchive(File file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long size = in.length();
            if (size > 256L * MIB) throw new IOException("EPUB file is too large.");
            int record = 22;
            byte[] tail = new byte[(int) Math.min(size, record + 65535)];
            in.seek(size - tail.length);
            in.readFully(tail);
            ByteBuffer fields = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
            for (int pos = tail.length - record; pos >= 0; pos--) {
                if (fields.getInt(pos) != 0x06054b50
                        || pos + record + fields.getChar(pos + 20) != tail.length) continue;
                int directorySize = fields.getInt(pos + 12);
                if (fields.getChar(pos + 10) > 16_384 || directorySize < 0 || directorySize > 4 * MIB)
                    throw new IOException("EPUB directory is too large.");
                return;
            }
            throw new IOException("Missing EPUB directory.");
        }
    }

    // Read exactly the advertised (capped) size, even if a deflated entry claims a false size.
    private byte[] read(String path, int limit) throws IOException {
        ZipEntry entry = zip.getEntry(path);
        if (entry == null || entry.isDirectory()) throw new IOException("Missing EPUB resource.");
        long size = entry.getSize();
        if (size < 0 || size > limit) throw new IOException("EPUB resource is too large.");
        byte[] bytes = new byte[(int) size];
        try (InputStream in = zip.getInputStream(entry)) {
            for (int pos = 0; pos < bytes.length;) {
                int n = in.read(bytes, pos, bytes.length - pos);
                if (n <= 0) throw new IOException("Truncated EPUB resource.");
                pos += n;
            }
            if (in.read() != -1) throw new IOException("Invalid EPUB resource size.");
        }
        return bytes;
    }

    // Resolve decoded path segments inside the ZIP only. No filesystem paths or URL handlers.
    private static String resolve(String base, String href) {
        if (href.isEmpty() || href.length() > 1024) return null;
        String path;
        try {
            URI ref = new URI(href.replace(" ", "%20"));
            if (ref.isAbsolute() || ref.getRawAuthority() != null) return null;
            path = ref.getPath();
        } catch (URISyntaxException e) {
            return null;
        }
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains("\0"))
            return null;
        ArrayDeque<String> parts = new ArrayDeque<>();
        String full = base.substring(0, base.lastIndexOf('/') + 1) + path;
        for (String part : full.split("/")) {
            if (part.equals("..")) {
                if (parts.isEmpty()) return null;
                parts.removeLast();
            } else if (!part.isEmpty() && !part.equals(".")) {
                parts.add(part);
            }
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    private void parse(String path, int limit, Handler handler) throws IOException {
        byte[] data = read(path, limit);
        Charset encoding = StandardCharsets.UTF_8;
        if (data.length >= 2) {
            if (data[0] == (byte) 0xff || data[0] == (byte) 0xfe) encoding = StandardCharsets.UTF_16;
            else if (data[0] == 0) encoding = StandardCharsets.UTF_16BE;
            else if (data[1] == 0) encoding = StandardCharsets.UTF_16LE;
        }
        String xml = new String(data, encoding);
        if (xml.startsWith("\uFEFF")) xml = xml.substring(1);
        // EPUB 2 often names an external XHTML DTD. Discard simple declarations; never
        // parse a subset, fetch a DTD or allow the XML declaration to switch encodings.
        if (xml.contains("<!DOCTYPE")) xml = xml.replaceFirst("<!DOCTYPE\\s[^<>\\[]*>", "");
        if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY"))
            throw new IOException("Unsupported EPUB declarations.");
        xml = xml.replace("&nbsp;", "\u00a0").replace("&mdash;", "—").replace("&ndash;", "–")
                .replace("&lsquo;", "‘").replace("&rsquo;", "’").replace("&ldquo;", "“")
                .replace("&rdquo;", "”").replace("&hellip;", "…").replace("&copy;", "©");
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.newSAXParser().parse(new InputSource(new StringReader(xml)), handler);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Unreadable EPUB document.", e);
        }
    }

    private static String clean(String text) {
        return text.replaceAll("[\\s\\u00a0]+", " ").trim();
    }

    private static String label(String value) {
        if (value.length() <= MAX_TEXT) return clean(value);
        int end = Character.isHighSurrogate(value.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT;
        return clean(value.substring(0, end));
    }

    private abstract static class Handler extends DefaultHandler {
        int depth;
        private int elements;

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("External entities are disabled.");
        }

        @Override public void startElement(String uri, String name, String qName, Attributes attrs)
                throws SAXException {
            if (++depth > 128 || ++elements > 100_000) throw new SAXException("EPUB markup too complex.");
            open(name, attrs);
        }

        @Override public void endElement(String uri, String name, String qName) throws SAXException {
            end(name);
            depth--;
        }

        abstract void open(String name, Attributes attrs) throws SAXException;
        void end(String name) throws SAXException {}
    }

    private static String attr(Attributes attrs, String name) {
        String value = attrs.getValue("", name);
        return value == null ? "" : value;
    }

    private static final class Container extends Handler {
        String path;

        @Override void open(String name, Attributes attrs) {
            if (path == null && name.equals("rootfile"))
                path = resolve("", attr(attrs, "full-path"));
        }
    }

    private static final class PackageInfo extends Handler {
        final String path;
        final Map<String, String> manifest = new HashMap<>();
        final List<String> spine = new ArrayList<>();
        final StringBuilder title = new StringBuilder();
        String group = "";
        boolean inTitle;

        PackageInfo(String path) { this.path = path; }

        @Override void open(String name, Attributes attrs) throws SAXException {
            if (depth == 1 && !name.equals("package")) throw new SAXException("Invalid EPUB package.");
            if (depth == 2) group = name;
            if (depth != 3) return;
            if (group.equals("metadata") && name.equals("title") && title.length() == 0) {
                inTitle = true;
            } else if (group.equals("manifest") && name.equals("item")) {
                String type = attr(attrs, "media-type");
                if (!type.isEmpty() && !type.equals("application/xhtml+xml")
                        && !type.equals("text/html") && !type.equals("image/svg+xml")) return;
                String id = attr(attrs, "id");
                String target = resolve(path, attr(attrs, "href"));
                if (!id.isEmpty() && target != null) manifest.put(id, target);
            } else if (group.equals("spine") && name.equals("itemref")
                    && !"no".equalsIgnoreCase(attr(attrs, "linear"))) {
                spine.add(attr(attrs, "idref"));
            }
            if (manifest.size() > MAX_ITEMS || spine.size() > MAX_ITEMS)
                throw new SAXException("Too many EPUB sections.");
        }

        @Override void end(String name) {
            if (depth == 3) inTitle = false;
        }

        @Override public void characters(char[] ch, int start, int length) {
            if (inTitle) title.append(ch, start, Math.min(length, MAX_TEXT + 1 - title.length()));
        }
    }

    private final class Chapter extends Handler {
        final String path;
        final List<Row> rows = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        final Map<String, byte[]> images = new HashMap<>();
        int bodyDepth, skipDepth, heading, imageCount;
        int imageBudget = 16 * MIB;

        Chapter(String path) { this.path = path; }

        @Override void open(String name, Attributes attrs) throws SAXException {
            if (skipDepth != 0) return;
            if ((depth <= 2 && name.equals("body")) || (depth == 1 && name.equals("svg")))
                bodyDepth = depth;
            if (bodyDepth == 0) return;
            if (attrs.getValue("", "hidden") != null || "true".equals(attr(attrs, "aria-hidden"))
                    || switch (name) {
                        case "script", "style", "iframe", "object", "embed", "template", "audio",
                                "video", "canvas", "title", "desc", "defs", "foreignObject" -> true;
                        default -> false;
                    }) {
                skipDepth = depth;
                return;
            }
            if (block(name)) flush();
            if (isHeading(name)) heading = name.charAt(1) - '0';
            if (name.equals("img") || name.equals("image")) {
                String src = attr(attrs, name.equals("img") ? "src" : "href");
                if (src.isEmpty()) src = attrs.getValue("http://www.w3.org/1999/xlink", "href");
                String alt = label(attr(attrs, "alt"));
                byte[] image = src == null ? null : image(src);
                if (image != null) {
                    flush();
                    add(new Row("", 0, image, alt));
                } else {
                    text.append(alt);
                }
            }
        }

        @Override void end(String name) throws SAXException {
            if (skipDepth != 0) {
                if (depth == skipDepth) skipDepth = 0;
            } else if (bodyDepth != 0) {
                if (block(name) || depth == bodyDepth) flush();
                if (isHeading(name)) heading = 0;
            }
            if (depth == bodyDepth) bodyDepth = 0;
        }

        @Override public void characters(char[] ch, int start, int length) {
            if (bodyDepth != 0 && skipDepth == 0) text.append(ch, start, length);
        }

        private byte[] image(String src) {
            if (++imageCount > 128) return null;
            String target = resolve(path, src);
            if (target == null || sections.contains(target)) return null;
            if (images.containsKey(target)) return images.get(target);
            byte[] bytes = null;
            try {
                byte[] data = read(target, Math.min(8 * MIB, imageBudget));
                imageBudget -= data.length;
                if (isRaster(data)) bytes = data;
            } catch (IOException ignored) {
                // Missing or oversized illustrations shouldn't hide the surrounding prose.
            }
            images.put(target, bytes);
            return bytes;
        }

        private void add(Row row) throws SAXException {
            if (rows.size() >= MAX_ITEMS) throw new SAXException("Too many EPUB rows.");
            rows.add(row);
        }

        private void flush() throws SAXException {
            if (text.length() == 0) return;
            String value = clean(text.toString());
            text.setLength(0);
            for (int start = 0; start < value.length();) {
                int end = Math.min(start + MAX_TEXT, value.length());
                if (end < value.length()) {
                    int space = end;
                    while (space > start + MAX_TEXT / 2 && value.charAt(space) != ' ') space--;
                    if (space > start + MAX_TEXT / 2) end = space;
                    else if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
                }
                add(new Row(value.substring(start, end), heading, null, ""));
                start = end;
                if (start < value.length() && value.charAt(start) == ' ') start++;
            }
        }
    }

    private static boolean isHeading(String name) {
        return name.length() == 2 && name.charAt(0) == 'h'
                && name.charAt(1) >= '1' && name.charAt(1) <= '6';
    }

    private static boolean block(String name) {
        return switch (name) {
            case "p", "div", "br", "hr", "section", "article", "main", "header", "footer",
                    "aside", "blockquote", "pre", "li", "dt", "dd", "tr", "td", "th", "figure",
                    "figcaption", "address", "nav" -> true;
            default -> isHeading(name);
        };
    }

    private static boolean isRaster(byte[] data) {
        if (data.length < 12) return false;
        String prefix = new String(data, 0, 12, StandardCharsets.ISO_8859_1);
        return prefix.startsWith("\u0089PNG\r\n\u001a\n") || prefix.startsWith("\u00ff\u00d8\u00ff")
                || prefix.startsWith("GIF87a") || prefix.startsWith("GIF89a")
                || (prefix.startsWith("RIFF") && prefix.endsWith("WEBP")) || prefix.startsWith("BM");
    }
}
