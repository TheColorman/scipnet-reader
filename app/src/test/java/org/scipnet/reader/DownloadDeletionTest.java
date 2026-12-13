package org.scipnet.reader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class DownloadDeletionTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void removesOnlyTheRequestedDurableArticle() throws Exception {
        Path root = temporary.getRoot().toPath();
        Path downloads = Files.createDirectories(root.resolve("downloads"));
        Path first = write(downloads.resolve("scp-001.json"), "first");
        Path second = write(downloads.resolve("scp-002.json"), "second");
        Path cache = write(root.resolve("scp-001.json"), "ordinary cache");
        Path sharedAsset = write(root.resolve("shared-asset"), "shared");

        assertEquals(11, WikiRepository.downloadStorageBytes(root));
        assertTrue(WikiRepository.deleteDownload(root, "SCP-001"));
        assertEquals(6, WikiRepository.downloadStorageBytes(root));
        assertFalse(Files.exists(first));
        assertEquals("second", read(second));
        assertEquals("ordinary cache", read(cache));
        assertEquals("shared", read(sharedAsset));
        assertFalse(WikiRepository.deleteDownload(root, "scp-001"));
    }

    @Test
    public void rejectsPathsOutsideDownloads() throws Exception {
        Path root = temporary.getRoot().toPath();
        Path other = write(root.resolve("other.json"), "keep");
        try {
            WikiRepository.deleteDownload(root, "../other");
            fail("Invalid slug accepted");
        } catch (IOException expected) {
            assertEquals("keep", read(other));
        }
    }

    private static Path write(Path path, String content) throws IOException {
        return Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
