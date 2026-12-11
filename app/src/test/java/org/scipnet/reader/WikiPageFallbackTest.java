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
