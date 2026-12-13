package org.scipnet.reader;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.scipnet.reader.WikiAssetCache.Kind;

public class WikiOfflineAssetsTest {
    private static final String PAGE = "https://scpwiki.com/scp-100";
    private static final String FILES = "https://scpwiki.com/local--files/scp-100/";
    private static final String BASE =
            "https://d3g0gp89917ko0.cloudfront.net/v--1e049c54eb7c/common--theme/base/css/style.css";
    private static final String SIGMA = "https://cdn.scpwiki.com/theme/en/sigma/css/sigma.min.css";

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void pinsNestedRendererResourcesAndReusesThemWithoutTransientFiles() throws Exception {
        Path root = temporary.newFolder().toPath();
        List<Path> transientFiles = new ArrayList<>();
        transientFiles.addAll(seed(root, Kind.STYLE, BASE, BASE, "text/css", "body {}"));
        transientFiles.addAll(seed(root, Kind.STYLE, SIGMA, SIGMA, "text/css", "body {}"));
        transientFiles.addAll(seed(root, Kind.STYLE, FILES + "theme.css", FILES + "css/theme.css",
                "text/css", "@import 'nested.css';"));
        transientFiles.addAll(seed(root, Kind.STYLE, FILES + "css/nested.css", FILES + "css/nested.css",
                "text/css", "@font-face { src: url('../reader.woff2'); }"));
        transientFiles.addAll(seed(root, Kind.FONT, FILES + "reader.woff2", FILES + "reader.woff2",
                "font/woff2", "font"));
        String embed = "https://scpwiki.com/local--html/scp-100/widget";
        transientFiles.addAll(seed(root, Kind.EMBED, embed, embed, "text/html",
                "<img src='" + FILES + "picture.png'><img src='" + FILES + "embed-only.png'>"));
        transientFiles.addAll(seed(root, Kind.IMAGE, FILES + "picture.png", FILES + "picture.png",
                "image/png", "image"));
        transientFiles.addAll(seed(root, Kind.IMAGE, FILES + "embed-only.png", FILES + "embed-only.png",
                "image/png", "embed image"));
        String script = BASE.replace("theme/base/css/style.css", "javascript/jquery.min.js");
        transientFiles.addAll(seed(root, Kind.SCRIPT, script, script, "text/javascript", "var a = 1;"));

        WikiRepository.Page page = page("""
                <link rel="stylesheet" href="%stheme.css">
                <script src="%s"></script>
                <div id="page-content"><iframe src="%s"></iframe>
                  <img src="%spicture.png">
                </div>
                """.formatted(FILES, script, embed, FILES));
        WikiAssetCache cache = new WikiAssetCache(root.toFile());
        assertTrue(new WikiOfflineAssets(cache).download(page, false).assetsComplete());
        long stored = 0;
        for (Path file : transientFiles) {
            stored += Files.size(file);
            Files.delete(file);
        }
        assertEquals(stored, cache.storedBytes());

        WikiAssetCache reopened = new WikiAssetCache(root.toFile());
        assertTrue(new WikiOfflineAssets(reopened).download(page, false).assetsComplete());
        assertEquals(stored, reopened.storedBytes());
        seed(root, Kind.IMAGE, FILES + "picture.png", FILES + "picture.png", "image/png", "transient image");
        File image = reopened.load(URI.create(FILES + "picture.png"), Kind.IMAGE, URI.create(PAGE)).file();
        assertEquals("image", new String(Files.readAllBytes(image.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void pinsAudioFromArticleAndRedirectedEmbed() throws Exception {
        Path root = temporary.newFolder().toPath();
        seed(root, Kind.STYLE, BASE, BASE, "text/css", "body {}");
        seed(root, Kind.STYLE, SIGMA, SIGMA, "text/css", "body {}");
        String embed = "https://scpwiki.com/example/html/01234567-abcd";
        String redirected = "https://scp-wiki.wdfiles.com/local--html/example/widget";
        String audio = "https://scp-wiki.wdfiles.com/local--files/example/audio.mp3";
        seed(root, Kind.EMBED, embed, redirected, "text/html",
                "<audio><source src='../../local--files/example/audio.mp3'></audio>");
        List<Path> transientAudio = seed(root, Kind.AUDIO, audio, audio, "audio/mpeg", "audio");
        WikiAssetCache cache = new WikiAssetCache(root.toFile());
        assertTrue(new WikiOfflineAssets(cache).download(page("<iframe src='" + embed + "'></iframe>"), false).assetsComplete());
        for (Path path : transientAudio) Files.delete(path);
        assertEquals("audio", new String(Files.readAllBytes(new WikiAssetCache(root.toFile())
                .load(URI.create(audio), Kind.AUDIO, URI.create(PAGE)).file().toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void rejectedAudioInArticleOrEmbedMakesOfflineCopyIncomplete() throws Exception {
        Path root = temporary.newFolder().toPath();
        seed(root, Kind.STYLE, BASE, BASE, "text/css", "body {}");
        seed(root, Kind.STYLE, SIGMA, SIGMA, "text/css", "body {}");
        String embed = "https://scpwiki.com/example/html/01234567-abcd";
        seed(root, Kind.EMBED, embed, embed, "text/html",
                "<audio src='https://unapproved.example/audio.mp3'></audio>");
        WikiOfflineAssets assets = new WikiOfflineAssets(new WikiAssetCache(root.toFile()));
        assertFalse(assets.download(page("<audio src='https://unapproved.example/audio.mp3'></audio>"), false).assetsComplete());
        assertFalse(assets.download(page("<iframe src='" + embed + "'></iframe>"), false).assetsComplete());
    }

    @Test
    public void keepsOrderedRenderedArticleTargetsWhenOneAssetCannotBeSaved() throws Exception {
        Path root = temporary.newFolder().toPath();
        seed(root, Kind.STYLE, BASE, BASE, "text/css", "body {}");
        seed(root, Kind.STYLE, SIGMA, SIGMA, "text/css", "body {}");
        String broken = FILES + "broken.png";
        seed(root, Kind.IMAGE, broken, broken, "image/png", "image");
        Files.createDirectories(pinned(root).resolve(key(Kind.IMAGE, broken)));
        String good = FILES + "good.png";
        seed(root, Kind.IMAGE, good, good, "image/png", "good image");
        WikiOfflineAssets assets = new WikiOfflineAssets(new WikiAssetCache(root.toFile()));
        WikiRepository.Page page = page("""
                <a href="/discarded">Removed with Wiki chrome</a>
                <div id="page-content">
                  <img src="%s">
                  <a href="/scp-100">Self</a>
                  <a href="/scp-100#footnote-1">Self fragment</a>
                  <a href="https://scp-wiki.wikidot.com/scp-173#first">First</a>
                  <a href="http://www.scp-wiki.net/SCP-173#second">Duplicate</a>
                  <a href="/foundation-tales/tag/s%%26c-plastics/p/2#results">Listing</a>
                  <a href="https://example.com/scp-200">External host</a>
                  <a href="/system:recent-changes">System page</a>
                  <a href="/scp-174?foo=bar">Not an article URL</a>
                  <a href="%s">Image viewer</a>
                  <a href="/unlisted-english-tale">A canonical page outside the catalog</a>
                </div>
                """.formatted(broken, good));

        WikiOfflineAssets.Result result = assets.download(page, true);

        assertFalse(result.assetsComplete());
        assertEquals(List.of("scp-173", "foundation-tales/tag/s%26c-plastics/p/2", "unlisted-english-tale"),
                result.links());
        assertTrue(Files.isRegularFile(pinned(root).resolve(key(Kind.IMAGE, good)).resolve("body")));
        assertEquals(List.of(), assets.download(page, false).links());
    }

    @Test
    public void pinsCreditAssetsWithoutFollowingTheirAttributionPages() throws Exception {
        Path root = temporary.newFolder().toPath();
        seed(root, Kind.STYLE, BASE, BASE, "text/css", "body {}");
        seed(root, Kind.STYLE, SIGMA, SIGMA, "text/css", "body {}");
        String creditImage = FILES + "credit.png";
        String linkedCreditImage = FILES + "original.png";
        seed(root, Kind.IMAGE, creditImage, creditImage, "image/png", "credit image");
        seed(root, Kind.IMAGE, linkedCreditImage, linkedCreditImage, "image/png", "original image");
        WikiRepository.Page page = page("""
                <div id="page-content">
                  <p><a href="/scp-173">Related article</a></p>
                  <div class="licensebox">
                    <a href="/c-dives">Author</a>
                    <a href="/image-artist">Image artist</a>
                    <a href="%s"><img src="%s"></a>
                  </div>
                </div>
                """.formatted(linkedCreditImage, creditImage));

        WikiOfflineAssets.Result result = new WikiOfflineAssets(new WikiAssetCache(root.toFile()))
                .download(page, true);

        assertTrue(result.assetsComplete());
        assertEquals(List.of("scp-173"), result.links());
        assertTrue(Files.isRegularFile(pinned(root).resolve(key(Kind.IMAGE, creditImage)).resolve("body")));
        assertTrue(Files.isRegularFile(pinned(root).resolve(key(Kind.IMAGE, linkedCreditImage)).resolve("body")));
    }

    @Test
    public void pinnedCapCountsExistingFilesAndDoesNotEvictThem() throws Exception {
        Path root = temporary.newFolder().toPath();
        String oldUrl = FILES + "old.png";
        Path oldEntry = Files.createDirectories(pinned(root).resolve(key(Kind.IMAGE, oldUrl)));
        Path oldBody = oldEntry.resolve("body");
        long cap = 512L << 20;
        long existing = cap - 1;
        try (RandomAccessFile file = new RandomAccessFile(oldBody.toFile(), "rw")) {
            file.setLength(existing);
        }
        String newUrl = FILES + "new.png";
        seed(root, Kind.IMAGE, newUrl, newUrl, "image/png", "image");
        WikiAssetCache cache = new WikiAssetCache(root.toFile());

        assertThrows(IOException.class, () -> cache.pin(URI.create(newUrl), Kind.IMAGE, URI.create(PAGE)));
        assertEquals(existing, cache.storedBytes());
        assertEquals(existing, Files.size(oldBody));
        assertFalse(Files.exists(pinned(root).resolve(key(Kind.IMAGE, newUrl))));
    }

    @Test
    public void reportsCancellationInsteadOfAnIncompleteResult() throws Exception {
        WikiOfflineAssets assets = new WikiOfflineAssets(new WikiAssetCache(temporary.newFolder()));
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class, () -> assets.download(page(""), true));
        } finally {
            Thread.interrupted();
        }
    }

    private static WikiRepository.Page page(String html) {
        return new WikiRepository.Page("scp-100", "Test article", PAGE, "", html, false, false);
    }

    private static List<Path> seed(Path root, Kind kind, String url, String resolved, String mime, String content)
            throws Exception {
        Path directory = Files.createDirectories(root.resolve("wiki-assets-v1"));
        String key = key(kind, url);
        Path body = Files.write(directory.resolve(key + ".body"), content.getBytes(StandardCharsets.UTF_8));
        Path metadata = directory.resolve(key + ".meta");
        Properties properties = new Properties();
        properties.setProperty("url", resolved);
        properties.setProperty("mime", mime);
        try (var output = Files.newOutputStream(metadata)) {
            properties.store(output, null);
        }
        return List.of(body, metadata);
    }

    private static Path pinned(Path root) {
        return root.resolve("wiki-assets-offline-v1");
    }

    private static String key(Kind kind, String url) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((kind.name() + " " + url).getBytes(StandardCharsets.UTF_8)));
    }
}
