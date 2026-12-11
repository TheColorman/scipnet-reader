package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WikiDocumentCrawlTest {
    @Test
    public void skipsCreditsAndWikiwalkButKeepsRenderedLinksAndAssets() {
        WikiDocument document = document("""
                <a href="/outside-before">Wiki navigation</a>
                <div id="page-content">
                  <div class="creditRate">
                    <div class="rate-box-with-credit-button"><a href="/credit-help">Credits</a></div>
                    <div id="u-credit-view">
                      <p>Author: <a href="/c-dives">C. Dives</a></p>
                      <div class="licensebox">
                        Citation: <a href="/citation-source">Source</a>
                        <img src="/local--files/scp-100/credit.png">
                      </div>
                    </div>
                  </div>
                  <p>See <a href="/scp-173">SCP-173</a> and
                    <a href="/ordinary-tale">a tale with an ordinary slug</a>.</p>
                  <div class="authorbox"><a href="/another-author">Author</a></div>
                  <div class="authorlink-wrapper"><a href="/wrapped-author">Author profile</a></div>
                  <p>Written by <a class="authorlink" href="/inline-author">Author</a></p>
                  <div class="image-attribution"><a href="/image-artist">Image artist</a></div>
                  <div class="image-license"><a href="/image-license-source">Image license</a></div>
                  <div class="licensebox"><a href="/citation-credit">Citation credit</a></div>
                  <div class="footer-wikiwalk-nav">
                    <p><a href="/scp-099">Previous</a> | <a href="/scp-101">Next</a></p>
                  </div>
                </div>
                <a href="/outside-after">Wiki footer</a>
                """);

        assertEquals(List.of("scp-173", "ordinary-tale"), document.articleTargets);
        assertTrue(renderedArticleLinks(document).containsAll(List.of("c-dives", "inline-author",
                "citation-source", "image-artist", "image-license-source", "citation-credit",
                "scp-099", "scp-101")));
        assertTrue(document.resources().stream().anyMatch(resource ->
                resource.url().getPath().equals("/local--files/scp-100/credit.png")));
    }

    @Test
    public void keepsBodyFootnotesTabsAndCollapsiblesIncludingUnmarkedOrdinarySlugs() {
        WikiDocument document = document("""
                <div id="page-content">
                  <p><a href="#footnote-1">1</a></p>
                  <div class="footnotes-footer">
                    <div class="footnote-footer" id="footnote-1">
                      See <a href="/footnote-tale">another account</a>.
                      <span class="authorlink"><a href="/footnote-author">Credit</a></span>
                    </div>
                  </div>
                  <div class="collapsible-block"><div class="collapsible-block-content">
                    <a href="/c-dives">An unmarked slug cannot reliably identify a profile</a>
                    <a href="/scp-173#description">Related article</a>
                  </div></div>
                  <div class="yui-content"><div class="yui-hidden">
                    <a href="/tabbed-tale">Tabbed story</a>
                  </div></div>
                  <map><area href="/mapped-tale"></map>
                  <a href="/footnote-tale#second">Duplicate</a>
                </div>
                """);

        assertEquals(List.of("footnote-tale", "c-dives", "scp-173", "tabbed-tale", "mapped-tale"),
                document.articleTargets);
        assertTrue(renderedArticleLinks(document).contains("footnote-author"));
    }

    @Test
    public void filtersSiteAndModuleHeadersInExtractedHtmlWithoutAnArticleWrapper() {
        WikiDocument document = document("""
                <header><a href="/header-link">Header</a></header>
                <div id="top-bar"><a href="/top-bar-link">Top bar</a></div>
                <div id="side-bar"><a href="/side-bar-link">Sidebar</a></div>
                <div class="module-header"><a href="/module-header-link">Module title</a></div>
                <nav><a href="/navigation-link">Navigation</a></nav>
                <p><a href="/body-tale">Story</a></p>
                <div id="footer-wikiwalk"><a href="/next-tale">Next</a></div>
                <footer><a href="/footer-link">Footer</a></footer>
                """);

        assertEquals(List.of("body-tale"), document.articleTargets);
        assertTrue(renderedArticleLinks(document).containsAll(
                List.of("header-link", "module-header-link", "navigation-link", "next-tale", "footer-link")));
    }

    private static WikiDocument document(String html) {
        return new WikiDocument("scp-100", "https://scpwiki.com/scp-100", html, 0, true);
    }

    private static List<String> renderedArticleLinks(WikiDocument document) {
        List<String> targets = new ArrayList<>();
        for (Element anchor : Jsoup.parse(new String(document.html, StandardCharsets.UTF_8))
                .select("a[href], area[href]")) {
            WikiDocument.Link link = document.link(document.localPath(anchor.attr("href")));
            if (link != null && link.action() == WikiDocument.Action.ARTICLE) {
                targets.add(link.destination());
            }
        }
        return targets;
    }
}
