package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.representations.ICopyable;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URL;
import java.net.spi.URLStreamHandlerProvider;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;

class InjectionUtilitiesTest {
    @Test
    void copiesPrivateNonNullFieldsInAnOpenedPackage() {
        var target = new CopyFixture("previous", "retain");
        var source = new CopyFixture("replacement", null);

        assertSame(target, target.updateNonNullField(source));
        assertEquals("replacement", target.changed());
        assertEquals("retain", target.unchanged());
        assertFalse(target.asMap(CopyFixture.class.getDeclaredFields()).containsKey("STATIC_VALUE"));
    }

    @Test
    void fieldMapDoesNotChangeReflectiveAccess() {
        var target = new CopyFixture("old", "keep");
        var fields = target.asMap(CopyFixture.class.getDeclaredFields());

        assertFalse(fields.get("changed").canAccess(target));
    }

    @Test
    void failedFieldWriteDoesNotPrintAStackTrace() {
        var target = new CopyRecord("original");
        var stderr = new ByteArrayOutputStream();
        PrintStream previous = System.err;
        try (var capture = new PrintStream(stderr)) {
            System.setErr(capture);
            assertSame(target, target.updateNonNullField(new CopyRecord("replacement")));
        } finally {
            System.setErr(previous);
        }
        assertEquals("original", target.value());
        assertFalse(stderr.toString().contains("IllegalAccessException"));
    }

    @Test
    void jrtConnectionReadsMetadataFromTheRuntimeImage() throws Exception {
        var handler = ServiceLoader.load(URLStreamHandlerProvider.class).stream()
                .filter(provider -> "com.guicedee.guicedinjection".equals(provider.type().getModule().getName()))
                .findFirst().orElseThrow().get().createURLStreamHandler("jrt");
        var connection = URL.of(URI.create("jar:jrt:/java.base!/java/lang/Object.class"), handler).openConnection();
        connection.connect();
        try (var input = connection.getInputStream()) {
            int size = input.readAllBytes().length;
            assertTrue(size > 0);
            assertEquals(size, connection.getContentLength());
            assertEquals(size, connection.getContentLengthLong());
            assertEquals(connection.getLastModified(), connection.getDate());
        }
    }

    private record CopyRecord(String value) implements ICopyable<CopyRecord> {}
}

final class CopyFixture implements ICopyable<CopyFixture> {
    static final String STATIC_VALUE = "static";
    private String changed;
    private String unchanged;

    CopyFixture(String changed, String unchanged) {
        this.changed = changed;
        this.unchanged = unchanged;
    }

    String changed() {
        return changed;
    }

    String unchanged() {
        return unchanged;
    }
}
