package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class WikiThemesTest {
    private static final String PAGE = "https://scp-wiki.wikidot.com/scp-9849";
    private static final String BASE =
            "https://d3g0gp89917ko0.cloudfront.net/v--1e049c54eb7c/common--theme/base/css/style.css";
    private static final String SIGMA = "https://cdn.scpwiki.com/theme/en/sigma/css/sigma.min.css";
    private static final String BHL_ROOT = "https://cdn.scpwiki.com/theme/en/black-highlighter/css/min/";
    private static final String NORMALIZE = BHL_ROOT + "normalize.min.css";
    private static final String BHL = BHL_ROOT + "black-highlighter.min.css";
    private static final String FILES = "https://scp-wiki.wdfiles.com/local--code/";
    private static final String JAKSTYLE = FILES + "theme:jakstyle/1";
    private static final String INTERNAL_AFFAIRS = FILES + "theme:internal-affairs/1";
    private static final String BETTER_FOOTNOTES = FILES + "component:betterfootnotes/1";

    @Test
    public void restoresDependenciesForExtractedArticleThroughIsolatedResources() {
        WikiDocument document = new WikiDocument("scp-9849", PAGE,
                frame(3, JAKSTYLE.replace("theme:", "theme%3A"))
                        + frame(4, INTERNAL_AFFAIRS.replace("theme:", "theme%3A"))
                        + "<p>Article body</p>", 0);
        Document page = Jsoup.parse(new String(document.html, StandardCharsets.UTF_8));

        assertEquals(List.of(BASE, SIGMA, NORMALIZE, BHL, JAKSTYLE, BETTER_FOOTNOTES, INTERNAL_AFFAIRS),
                remoteStyles(document, page));
        assertEquals("Article body", page.select("#page-content").text());
        assertTrue(page.select("iframe").isEmpty());
    }

    @Test
    public void explicitMirrorsAndPrioritiesAreRetainedWithoutDuplicateDependencies() {
        String mirror = "https://nu-scptheme.github.io/Black-Highlighter/css/min/";
        String normalize = mirror + "normalize.min.css";
        String bhl = mirror + "black-highlighter.min.css";
        String overlay = FILES + "theme:overlay/1";
        String unrelated = FILES + "theme:other/1";
        Document source = Jsoup.parse(frame(4, INTERNAL_AFFAIRS) + frame(5, overlay)
                + frame(3, JAKSTYLE) + frame(0, unrelated)
                + frame(2, bhl) + frame(3, BHL) + frame(1, normalize)
                + frame(2, BETTER_FOOTNOTES));

        assertEquals(List.of(unrelated, normalize, bhl, BETTER_FOOTNOTES, JAKSTYLE, INTERNAL_AFFAIRS, overlay),
                collect(source));
    }

    @Test
    public void infersOnlyForRecognizedStylesRegardlessOfArticle() {
        assertEquals(List.of(NORMALIZE, BHL, JAKSTYLE, BETTER_FOOTNOTES, INTERNAL_AFFAIRS),
                collect(Jsoup.parse(frame(4, INTERNAL_AFFAIRS))));

        String similar = FILES + "theme:jakstyle-copy/1";
        assertEquals(List.of(similar), collect(Jsoup.parse(frame(3, similar)
                + frame(4, "https://example.com/local--code/theme:internal-affairs/1"))));
        assertEquals(List.of(), collect(Jsoup.parse("<p>Plain article</p>")));
    }

    private static List<String> collect(Document source) {
        return WikiThemes.collect(source, URI.create("https://scp-wiki.wikidot.com/another-article"))
                .stream().map(URI::toString).toList();
    }

    private static List<String> remoteStyles(WikiDocument document, Document page) {
        List<String> styles = new ArrayList<>();
        for (var link : page.head().select("link[rel=stylesheet]")) {
            String path = document.localPath(link.attr("href"));
            if (path.startsWith("/static/")) {
                continue;
            }
            WikiDocument.Resource resource = document.resource(path);
            assertNotNull(resource);
            assertEquals(WikiAssetCache.Kind.STYLE, resource.kind());
            styles.add(resource.url().toString());
        }
        return styles;
    }

    private static String frame(int priority, String url) {
        return "<iframe src=\"//interwiki.scpwiki.com/styleFrame.html?priority=" + priority
                + "&amp;theme=" + url + "&amp;css={$css}\"></iframe>";
    }
}
