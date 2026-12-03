package com.ai.code.review.context;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ArchiveExtractor}: extraction of GitLab-style tar.gz archives
 * with Zip-Slip protection and explicit byte/entry limits.
 */
class ArchiveExtractorTest {

    private final ArchiveExtractor extractor = new ArchiveExtractor();

    @TempDir
    Path destination;

    @Test
    void extractsGitLabArchiveWithSingleNestedRoot() throws Exception {
        byte[] archive = tarGz(
                dir("proj"),
                file("proj/pom.xml", "<project/>"),
                file("proj/src/Main.java", "class Main {}"));

        Path root = extractor.extractArchive(archive, destination, 1024 * 1024, 100);

        assertEquals(destination.resolve("proj"), root);
        assertEquals("<project/>", Files.readString(root.resolve("pom.xml")));
        assertEquals("class Main {}", Files.readString(root.resolve("src/Main.java")));
    }

    @Test
    void extractsArchiveWithoutNestedRoot() throws Exception {
        byte[] archive = tarGz(
                file("pom.xml", "<project/>"),
                file("src/Main.java", "class Main {}"));

        Path root = extractor.extractArchive(archive, destination, 1024 * 1024, 100);

        assertEquals(destination, root);
        assertEquals("<project/>", Files.readString(root.resolve("pom.xml")));
    }

    @Test
    void rejectsEmptyByteArray() {
        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(new byte[0], destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsArchiveWithNoEntries() throws Exception {
        byte[] archive = tarGz();

        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsParentTraversalEntry() throws Exception {
        byte[] archive = tarGz(file("../evil.txt", "boom"));

        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsAbsolutePathEntry() throws Exception {
        byte[] archive = tarGz(absoluteFile("/etc/evil.txt", "boom"));

        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsSymbolicLinkEntry() throws Exception {
        byte[] archive = tarGz(symlink("link", "pom.xml"));

        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsHardLinkEntry() throws Exception {
        byte[] archive = tarGz(hardlink("link", "pom.xml"));

        assertThrows(IllegalArgumentException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 100));
    }

    @Test
    void rejectsTooManyEntries() throws Exception {
        byte[] archive = tarGz(
                file("a.txt", "a"),
                file("b.txt", "b"),
                file("c.txt", "c"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> extractor.extractArchive(archive, destination, 1024 * 1024, 2));
        assertTrue(ex.getMessage().contains("entry"));
    }

    @Test
    void rejectsOversizedTotal() throws Exception {
        byte[] archive = tarGz(file("big.txt", "1234567890"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> extractor.extractArchive(archive, destination, 5, 100));
        assertTrue(ex.getMessage().contains("size"));
    }

    private static byte[] tarGz(Spec... specs) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bos);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Spec spec : specs) {
                TarArchiveEntry entry;
                if (spec.directory()) {
                    entry = new TarArchiveEntry(spec.name() + "/");
                } else if (spec.linkFlag() != null) {
                    entry = new TarArchiveEntry(spec.name(), spec.linkFlag());
                    if (spec.linkName() != null) {
                        entry.setLinkName(spec.linkName());
                    }
                } else if (spec.preserveLeadingSlash()) {
                    entry = new TarArchiveEntry(spec.name(), true);
                } else {
                    entry = new TarArchiveEntry(spec.name());
                }
                if (spec.content() != null) {
                    entry.setSize(spec.content().length);
                }
                tar.putArchiveEntry(entry);
                if (spec.content() != null) {
                    tar.write(spec.content());
                }
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        return bos.toByteArray();
    }

    private record Spec(String name, byte[] content, boolean directory,
                        Byte linkFlag, String linkName, boolean preserveLeadingSlash) {}

    private static Spec dir(String name) {
        return new Spec(name, null, true, null, null, false);
    }

    private static Spec file(String name, String content) {
        return new Spec(name, content.getBytes(StandardCharsets.UTF_8), false, null, null, false);
    }

    private static Spec absoluteFile(String name, String content) {
        return new Spec(name, content.getBytes(StandardCharsets.UTF_8), false, null, null, true);
    }

    private static Spec symlink(String name, String target) {
        return new Spec(name, null, false, TarConstants.LF_SYMLINK, target, false);
    }

    private static Spec hardlink(String name, String target) {
        return new Spec(name, null, false, TarConstants.LF_LINK, target, false);
    }
}
