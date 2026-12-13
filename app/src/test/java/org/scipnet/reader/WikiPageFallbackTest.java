package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WikiPageFallbackTest {
    @Test
    public void recognizesArtistAndAuthorPageTagsRatherThanWordsInTheStory() throws Exception {
        for (String tag : java.util.List.of("author", "artist", "tale")) {
            var article = WikiPageFallback.extract(Jsoup.parse("""
                    <div id="main-content"><div id="page-title">Title</div>
                    <div id="page-content"><p>The artist is an author.</p></div>
                    <div class="page-tags"><span><a href="/system:page-tags/tag/%s">%s</a></span></div>
                    </div>
                    """.formatted(tag, tag)));
            assertEquals(!"tale".equals(tag), article.profile());
        }
    }

    @Test
    public void preservesAuthorAndTranslatorCreditsOnTranslatedPages() throws Exception {
        var article = extract("""
                <p><strong>Author:</strong> <span class="printuser">Original author</span>
                (<a href="https://scp-jp.wikidot.com/author:original">SCP-JP Author Page</a>)<br>
                <strong>Translator:</strong> <span class="printuser">Translator name</span></p>
                """);

        assertEquals("Original author", article.creator());
        assertTrue(article.html().contains("Translator name"));
    }

    @Test
    public void removesWikiOnlyControlsOnlyWhenTheSingleAuthorIsClear() throws Exception {
        var single = extract("""
                <p><strong>Author:</strong> <span class="printuser">One</span><br></p>
                """);
        var multiple = extract("""
                <p><strong>Author:</strong> <span class="printuser">One</span>
                and <span class="printuser">Two</span><br></p>
                """);

        assertEquals("One", single.creator());
        assertFalse(single.html().contains("u-credit-view"));
        assertNull(multiple.creator());
        assertTrue(multiple.html().contains("u-credit-view"));
    }

    @Test
    public void preservesAuthoredHeadStylesAndContentWithoutWikiChromeOrScripts() throws Exception {
        var article = WikiPageFallback.extract(Jsoup.parse("""
                <html><head><style>.first { color: red }</style>
                <link rel="preload stylesheet" href="/local--code/component:test/1">
                <link rel="alternate stylesheet" href="/optional.css" title="Alternate">
                <script>bad()</script><style>.second { color: blue }</style></head>
                <body><div id="header">Chrome</div><div id="main-content">
                <div id="page-title">Title</div><div id="page-content">
                <img src="/local--files/example/image.png"><a href="/another">Next</a>
                </div></div></body></html>
                """));
        var html = Jsoup.parse(article.html());
        var styles = html.head().select("style, link");
        assertEquals(3, styles.size());
        assertTrue(styles.get(0).data().contains(".first"));
        assertEquals("/local--code/component:test/1", styles.get(1).attr("href"));
        assertEquals("stylesheet", styles.get(1).attr("rel"));
        assertTrue(styles.get(2).data().contains(".second"));
        assertEquals("/local--files/example/image.png", html.selectFirst("img").attr("src"));
        assertEquals("/another", html.selectFirst("#page-content a").attr("href"));
        assertTrue(html.select("script, #header").isEmpty());
        var rendered = new WikiDocument("example", "https://scp-wiki.wikidot.com/example",
                article.html(), 0);
        var safe = Jsoup.parse(new String(rendered.html, java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(safe.head().select("style").stream().anyMatch(style -> style.data().contains(".first")));
        assertTrue(safe.head().select("style").stream().anyMatch(style -> style.data().contains(".second")));
        assertTrue(safe.head().select("link").stream()
                .anyMatch(link -> link.attr("href").startsWith(rendered.origin + "/")));
    }

    @Test
    public void everyApiSnapshotIsEligibleForCanonicalUpgrade() {
        for (String slug : java.util.List.of("scp-2521", "scp-049", "any-tale", "scp-front-jp")) {
            assertTrue(new WikiRepository.Page(slug, "", "", "", "body", false, false)
                    .hasIncompleteSnapshot());
            assertFalse(new WikiRepository.Page(slug, "", "", "", "body", false, true)
                    .hasIncompleteSnapshot());
        }
    }

    private static WikiPageFallback.Article extract(String credits) throws Exception {
        return WikiPageFallback.extract(Jsoup.parse("""
                <div id="main-content"><div id="page-title">Title</div>
                <div id="page-content"><p>Body</p>
                  <ul class="creditRate"><li><div id="u-credit-view">
                    <div class="credit">%s</div>
                  </div></li></ul>
                </div></div>
                """.formatted(credits)));
    }
}
