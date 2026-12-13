package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.junit.Test;

import java.net.URI;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.*;
import static org.scipnet.reader.WikiAssetCache.Kind;

public class WikiAudioTest {
    private static final String PAGE = "https://scpwiki.com/example";
    private static final String AUDIO = "https://scp-wiki.wdfiles.com/local--files/example/voice.mp3";

    @Test public void rebuildsPlayersAndRejectsUnsafeSourcesAndAttributes() {
        WikiDocument doc = new WikiDocument("example", PAGE, """
                <audio src="%s" autoplay loop onplay="evil()" controlslist="nodownload"></audio>
                <audio><source src="https://evil.example/x.mp3"><source src="/local--files/example/tone.ogg"></audio>
                <audio src="https://evil.example/file"></audio>
                """.formatted(AUDIO), 0);
        var parsed = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8));
        var players = parsed.select("audio");
        assertEquals(2, players.size());
        assertTrue(players.get(0).hasAttr("controls"));
        assertFalse(players.get(0).hasAttr("autoplay"));
        assertFalse(players.get(0).hasAttr("onplay"));
        assertEquals(Kind.AUDIO, doc.resource(doc.localPath(players.get(0).attr("src"))).kind());
        assertEquals(1, players.get(1).select("source").size());
        assertEquals(2, parsed.select("[data-scipnet-audio-fallback][hidden]").size());
        assertTrue(doc.csp(false).contains("media-src " + doc.origin + "/audio/"));
        assertTrue(doc.csp(true).contains("sandbox;"));
    }

    @Test public void redirectedEmbedResolvesRelativeAudioWithoutScripts() {
        WikiDocument doc = new WikiDocument("example", PAGE, "", 0);
        URI redirected = URI.create("https://scp-wiki.wdfiles.com/local--html/example/widget");
        assertEquals(redirected, WikiAssetCache.approved(redirected, Kind.EMBED));
        String html = new String(doc.rewriteEmbed("""
                <script>evil()</script><audio controls preload="metadata">
                <source src="../../local--files/example/voice.mp3"></audio>
                """, redirected, 1), StandardCharsets.UTF_8);
        var parsed = Jsoup.parse(html);
        assertTrue(parsed.select("script").isEmpty());
        var source = parsed.selectFirst("audio[controls] source");
        assertNotNull(source);
        assertEquals(URI.create(AUDIO), doc.resource(doc.localPath(source.attr("src"))).url());
        assertTrue(parsed.text().contains("Open original embed in browser"));
        assertTrue(parsed.select("a[href]").isEmpty());
    }

    @Test public void authorizesOnlyWikiMediaAndValidatesMime() {
        for (String url : List.of(AUDIO, "https://cdn.scpwiki.com/files/example/audio.ogg",
                "https://scp-wiki-cdn.nyc3.cdn.digitaloceanspaces.com/files/example/audio.ogg")) {
            assertNotNull(WikiAssetCache.approved(URI.create(url), Kind.AUDIO));
        }
        for (String url : List.of("https://evil.example/local--files/example/a.mp3",
                "https://scpwiki.com/other/a.mp3", "https://scpwiki.com/local--files/%2e%2e/a.mp3")) {
            assertNull(WikiAssetCache.approved(URI.create(url), Kind.AUDIO));
        }
        assertEquals("audio/mpeg", WikiAssetCache.mime(Kind.AUDIO, URI.create(AUDIO), "audio/mpeg; charset=utf-8"));
        assertNull(WikiAssetCache.mime(Kind.AUDIO, URI.create(AUDIO), "text/html"));
        assertNull(WikiAssetCache.mime(Kind.AUDIO, URI.create(AUDIO), "application/octet-stream"));
    }

    @Test public void selectsRangesAndIgnoresUnsupportedRequests() {
        assertEquals(new WikiAudioRange.Range(10, 19), WikiAudioRange.select("bytes=10-19", null, 100).range());
        assertEquals(new WikiAudioRange.Range(90, 99), WikiAudioRange.select("bytes=-10", null, 100).range());
        assertEquals(new WikiAudioRange.Range(90, 99), WikiAudioRange.select("bytes=90-", null, 100).range());
        assertEquals(new WikiAudioRange.Range(0, 99), WikiAudioRange.select("bytes=-999", null, 100).range());
        for (String range : List.of("bytes=100-", "bytes=-0")) {
            assertEquals(WikiAudioRange.Status.UNSATISFIABLE, WikiAudioRange.select(range, null, 100).status());
        }
        for (String range : List.of("bytes=4-3", "bytes=1-2,4-5",
                "bytes=999999999999999999999-", "items=0-1")) {
            assertEquals(WikiAudioRange.Status.IGNORE, WikiAudioRange.select(range, null, 100).status());
        }
        assertEquals(WikiAudioRange.Status.IGNORE, WikiAudioRange.select("bytes=10-", "\"etag\"", 100).status());
        assertFalse(WikiAudioRange.select("bytes=-10", null, 100).explicitStart());
    }

    @Test public void webViewSkipPrefixDoesNotAlterReads() throws Exception {
        byte[] body = {4, 5, 6};
        var untouched = WikiAudioRange.webViewPrefix(new ByteArrayInputStream(body), 10);
        assertEquals(13, untouched.available());
        assertEquals(4, untouched.read());
        var skipped = WikiAudioRange.webViewPrefix(new ByteArrayInputStream(body), 10);
        assertEquals(4, skipped.skip(4));
        assertEquals(6, skipped.skip(6));
        assertEquals(4, skipped.read());
        assertEquals(5, skipped.read());
    }
}
