package app.homepad;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class EpubBookTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String CONTAINER = """
            <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
              <rootfiles><rootfile full-path="Book/package.opf"
                media-type="application/oebps-package+xml"/></rootfiles>
            </container>""";
    private static final String PACKAGE = """
            <package version="3.0" xmlns="http://www.idpf.org/2007/opf">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title> The   Sea &amp; the Sky </dc:title>
              </metadata>
              <manifest>
                <item id="last" media-type="application/xhtml+xml" href="Text/end.xhtml"/>
                <item id="note" media-type="application/xhtml+xml" href="Text/note.xhtml"/>
                <item id="first" media-type="application/xhtml+xml" href="./Text/part%201.xhtml#intro"/>
                <item id="art" media-type="image/png" href="Art/red+blue%20sky.png"/>
              </manifest>
              <spine>
                <itemref idref="first"/>
                <itemref idref="note" linear="no"/>
                <itemref idref="last" linear="yes"/>
              </spine>
            </package>""";

    private static String page(String body) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN"
                  "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>Not part of the chapter</title></head>
                <body>""" + body + "</body></html>";
    }

    private static void write(ZipOutputStream zip, String path, byte[] data) throws IOException {
        ZipEntry entry = new ZipEntry(path);
        if (path.equals("mimetype")) {
            CRC32 crc = new CRC32();
            crc.update(data);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCrc(crc.getValue());
        }
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private File fixture(String opf, String first, String last, byte[] picture) throws IOException {
        File file = temp.newFile("Sea Stories.EPUB");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            zip.setComment("Generated EPUB fixture");
            write(zip, "mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            write(zip, "META-INF/container.xml", CONTAINER.getBytes(StandardCharsets.UTF_8));
            write(zip, "Book/package.opf", opf.getBytes(StandardCharsets.UTF_8));
            write(zip, "Book/Text/part 1.xhtml", first.getBytes(StandardCharsets.UTF_8));
            write(zip, "Book/Text/end.xhtml", last.getBytes(StandardCharsets.UTF_8));
            if (picture != null) write(zip, "Book/Art/red+blue sky.png", picture);
        }
        return file;
    }

    private static byte[] artwork() {
        // A generated two-pixel RGB PNG: red, then blue.
        return Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjd"
                + "AAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==");
    }

    @Test public void followsLinearSpineAndPreservesMixedTextAndArtwork() throws Exception {
        byte[] png = artwork();
        String first = page("""
                <section><h2>Part <i>One</i></h2>
                <p>A&nbsp;<strong>blue</strong> sky&mdash;then
                <img src="../Art/red+blue%20sky.png?size=small#top" alt="Red &amp; blue"/> sunset.</p>
                <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
                  <title>Decoration</title><image xlink:href="../Art/red+blue%20sky.png"/>
                </svg><p>Next<br/>line</p></section>""");
        try (EpubBook book = new EpubBook(fixture(PACKAGE, first, page("<p>End</p>"), png))) {
            assertEquals("The Sea & the Sky", book.title());
            assertEquals(2, book.count());
            assertEquals("End", book.chapter(1).get(0).text);
            List<EpubBook.Row> rows = book.chapter(0);
            assertEquals(7, rows.size());
            assertEquals("Part One", rows.get(0).text);
            assertEquals(2, rows.get(0).heading);
            assertEquals("A blue sky—then", rows.get(1).text);
            assertEquals(0, rows.get(1).heading);
            assertNull(rows.get(1).image);
            assertEquals("", rows.get(1).alt);
            assertEquals("", rows.get(2).text);
            assertEquals("Red & blue", rows.get(2).alt);
            assertArrayEquals(png, rows.get(2).image);
            assertEquals("sunset.", rows.get(3).text);
            assertArrayEquals(png, rows.get(4).image);
            assertEquals("", rows.get(4).alt);
            assertEquals("Next", rows.get(5).text);
            assertEquals("line", rows.get(6).text);
        }
    }

    @Test public void opensWithoutInflatingOversizeChapterAndFallsBackToFilename() throws Exception {
        String opf = PACKAGE.replaceAll("<dc:title>.*?</dc:title>", "");
        String large = page("<p>" + "x".repeat(3 * 1024 * 1024) + "</p>");
        try (EpubBook book = new EpubBook(fixture(opf, page("<p>Safe</p>"), large, null))) {
            assertEquals("Sea Stories", book.title());
            assertEquals("Safe", book.chapter(0).get(0).text);
            assertThrows(IOException.class, () -> book.chapter(1));
            assertThrows(IOException.class, () -> book.chapter(-1));
            assertThrows(IOException.class, () -> book.chapter(2));
        }
    }

    @Test public void ignoresActiveContentAndNonLocalOrNonRasterArtwork() throws Exception {
        String first = page("""
                <script>no()</script><style>bad</style><iframe>outside</iframe>
                <p hidden="hidden">hidden</p><object>ignored</object>
                <p>Read <a href="javascript:void(0)">this</a>.</p>
                <img src="https://example.invalid/a.png"/><img src="file:///tmp/a.png"/>
                <img src="//example.invalid/a.png"/><img src="data:image/png;base64,AA=="/>
                <img src="../../../Book/Art/red+blue%20sky.png"/>
                <img src="../Art/red+blue%20sky.png" alt="Illustration"/>""");
        byte[] fake = "<svg><script>no()</script></svg>".getBytes(StandardCharsets.UTF_8);
        try (EpubBook book = new EpubBook(fixture(PACKAGE, first, page(""), fake))) {
            List<EpubBook.Row> rows = book.chapter(0);
            assertEquals(2, rows.size());
            assertEquals("Read this.", rows.get(0).text);
            assertEquals("Illustration", rows.get(1).text);
            assertNull(rows.get(1).image);
        }
    }

    @Test public void refusesEntityDeclarationsAndDeepNestingOnDemand() throws Exception {
        String first = "<!DOCTYPE html [<!ENTITY unsafe SYSTEM 'file:///unused'>]>"
                + "<html><body>&unsafe;</body></html>";
        String last = page("<div>".repeat(150) + "text" + "</div>".repeat(150));
        try (EpubBook book = new EpubBook(fixture(PACKAGE, first, last, null))) {
            assertThrows(IOException.class, () -> book.chapter(0));
            assertThrows(IOException.class, () -> book.chapter(1));
        }
    }

    @Test public void oversizedImageFallsBackToAltWithoutLosingText() throws Exception {
        String first = page("<p>Look: <img src='../Art/red+blue%20sky.png' alt='Clouds'/>.</p>");
        byte[] png = java.util.Arrays.copyOf(artwork(), 8 * 1024 * 1024 + 1);
        try (EpubBook book = new EpubBook(fixture(PACKAGE, first, page(""), png))) {
            List<EpubBook.Row> rows = book.chapter(0);
            assertEquals(1, rows.size());
            assertEquals("Look: Clouds.", rows.get(0).text);
        }
    }

    @Test public void rejectsInvalidArchiveBeforeOpeningPackage() throws Exception {
        File file = temp.newFile("incomplete.epub");
        assertThrows(IOException.class, () -> new EpubBook(file));
    }

    @Test public void splitsLongTextAtWordsAndKeepsSurrogatePairsTogether() throws Exception {
        String sentence = "bright blue sky ".repeat(300).trim();
        String unbroken = "a".repeat(799) + "🌊".repeat(900);
        String first = page("<h6>" + sentence + "</h6><p>" + unbroken + "</p>");
        try (EpubBook book = new EpubBook(fixture(PACKAGE, first, page(""), null))) {
            StringBuilder heading = new StringBuilder();
            StringBuilder text = new StringBuilder();
            for (EpubBook.Row row : book.chapter(0)) {
                assertTrue(row.text.length() <= 800);
                assertFalse(Character.isHighSurrogate(row.text.charAt(row.text.length() - 1)));
                if (row.heading == 6) heading.append(row.text).append(' ');
                else text.append(row.text);
            }
            assertEquals(sentence, heading.toString().trim());
            assertEquals(unbroken, text.toString());
        }
    }

    @Test public void rejectsBooksWithNoLinearReadingOrder() throws Exception {
        String opf = PACKAGE.replace("<itemref idref=\"first\"/>", "")
                .replace("linear=\"yes\"", "linear=\"no\"");
        File file = fixture(opf, page(""), page(""), null);
        assertThrows(IOException.class, () -> new EpubBook(file));
    }
}
