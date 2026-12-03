package com.ai.code.review.context;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Extracts a GitLab source archive ({@code tar.gz}) into a destination directory.
 *
 * The archive is untrusted input: symbolic/hard links and any entry that would
 * resolve outside the destination are rejected, and byte/entry limits fail
 * explicitly rather than truncating.
 */
public class ArchiveExtractor {

    public Path extractArchive(byte[] archive, Path destination, long maxBytes, int maxEntries) {
        if (archive == null || archive.length == 0) {
            throw new IllegalArgumentException("Archive is empty");
        }
        Path normalizedDestination = destination.toAbsolutePath().normalize();
        try {
            Files.createDirectories(normalizedDestination);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create extraction directory: " + destination, e);
        }

        long totalBytes = 0;
        int entryCount = 0;
        try (GzipCompressorInputStream gz = new GzipCompressorInputStream(new ByteArrayInputStream(archive));
             TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new IllegalStateException(
                            "Archive entry count exceeds limit of " + maxEntries);
                }
                totalBytes = extractEntry(tar, entry, normalizedDestination, totalBytes, maxBytes);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to extract archive: " + e.getMessage(), e);
        }

        if (entryCount == 0) {
            throw new IllegalArgumentException("Archive contains no entries");
        }
        return extractedRoot(destination);
    }

    private long extractEntry(TarArchiveInputStream tar, TarArchiveEntry entry, Path destination,
                              long totalBytes, long maxBytes) throws IOException {
        String name = entry.getName();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Archive entry has no name");
        }
        if (entry.isSymbolicLink() || entry.isLink()) {
            throw new IllegalArgumentException("Archive contains a link entry: " + name);
        }
        Path target = destination.resolve(name).normalize();
        if (!target.startsWith(destination)) {
            throw new IllegalArgumentException("Archive entry escapes destination: " + name);
        }

        if (entry.isDirectory()) {
            Files.createDirectories(target);
            return totalBytes;
        }
        if (!entry.isFile()) {
            throw new IllegalArgumentException("Unsupported archive entry type: " + name);
        }

        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        long written = totalBytes;
        try (OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = tar.read(buffer)) != -1) {
                written += read;
                if (written > maxBytes) {
                    throw new IllegalStateException(
                            "Archive exceeds maximum size of " + maxBytes + " bytes");
                }
                out.write(buffer, 0, read);
            }
        }
        return written;
    }

    private Path extractedRoot(Path destination) {
        try (Stream<Path> children = Files.list(destination)) {
            List<Path> entries = children.toList();
            if (entries.size() == 1 && Files.isDirectory(entries.get(0))) {
                return entries.get(0);
            }
            return destination;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to inspect extracted archive: " + e.getMessage(), e);
        }
    }
}
