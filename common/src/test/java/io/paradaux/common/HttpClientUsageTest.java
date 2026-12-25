package io.paradaux.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Production code builds its HTTP clients through {@link Http}, which always sets a
 * connect timeout (ADT-299). This scans every module's {@code src/main/java} for a
 * direct {@code HttpClient.newHttpClient()} call.
 */
class HttpClientUsageTest {

    private static final Set<String> SKIPPED = Set.of(
            ".git",
            ".gradle",
            ".claude",
            ".context",
            "build",
            "node_modules",
            ".next",
            "out",
            "realty",
            "hibernia-framework");

    @Test
    void noModuleCallsNewHttpClientInProductionSource() throws IOException {
        Path root = Path.of("..").toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(root.resolve("common")), "expected the repository root at " + root);

        List<String> offenders = new ArrayList<>();
        int scanned = scan(root, offenders);

        assertTrue(scanned > 100, "scanned only " + scanned + " production files under " + root);
        assertEquals(List.of(), offenders, "use io.paradaux.common.Http.client() instead");
    }

    @Test
    void theScanSeesAnOffendingCall() {
        assertTrue(containsDirectCall("var c = java.net.http.HttpClient.newHttpClient();"));
        assertTrue(containsDirectCall("HttpClient  .  newHttpClient ( )"));
        assertFalse(containsDirectCall("HttpClient.newBuilder().connectTimeout(d).build()"));
    }

    private static boolean containsDirectCall(String source) {
        return source.matches("(?s).*\\bHttpClient\\s*\\.\\s*newHttpClient\\s*\\(.*");
    }

    private static int scan(Path root, List<String> offenders) throws IOException {
        int[] scanned = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return SKIPPED.contains(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE
                        : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String path = root.relativize(file).toString().replace('\\', '/');
                if (path.endsWith(".java") && path.contains("src/main/java/")) {
                    scanned[0]++;
                    if (containsDirectCall(Files.readString(file))) offenders.add(path);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return scanned[0];
    }
}
