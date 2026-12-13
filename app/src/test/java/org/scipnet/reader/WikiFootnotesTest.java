package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class WikiFootnotesTest {
    @Test
    public void footerBacklinkReturnsToReference() {
        WikiDocument doc = new WikiDocument("example", "https://scpwiki.com/example", """
                <div id="page-content"><a id="footnoteref-1" href="javascript:;">1</a>
                <div class="footnote-footer" id="footnote-1">
                <a href="javascript:;">1</a>. Text</div></div>
                """, 0);
        Document article = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8));
        assertEquals("#footnoteref-1", article.selectFirst(".footnote-footer a").attr("href"));
    }

    @Test
    public void footnotesAreLocalSanitizedAndKeepLinks() {
        WikiDocument doc = new WikiDocument("scp-5000", "https://scpwiki.com/scp-5000", """
                <div id="page-content">
                <sup><a id="footnoteref-1" href="javascript:;" onclick="scroll()">1</a></sup>
                <a href="#footnote-1">again</a><a href="#footnote-missing">missing</a>
                <div class="footnote-footer" id="footnote-1">
                <b>Important</b> <a href="/scp-173">article</a>
                <a href="https://example.com/">external</a>
                <script>alert(1)</script><img src="https://evil.example/x" onerror="evil()">
                </div></div>
                """, 0);
        Document article = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8));
        Element reference = article.getElementById("footnoteref-1");
        WikiDocument.Link action = doc.link(doc.localPath(reference.attr("href")));
        assertEquals(WikiDocument.Action.FOOTNOTE, action.action());
        assertFalse(reference.hasAttr("onclick"));
        assertEquals("#footnote-missing", article.selectFirst("a:containsOwn(missing)").attr("href"));
        WikiDocument.Link second = doc.link(doc.localPath(article.selectFirst("a:containsOwn(again)").attr("href")));
        assertEquals(action.destination(), second.destination());
        Document note = Jsoup.parse(new String(doc.footnote(action.destination()), StandardCharsets.UTF_8));
        assertEquals("Important", note.selectFirst("b").text());
        assertEquals(WikiDocument.Action.ARTICLE,
                doc.link(doc.localPath(note.selectFirst("a:containsOwn(article)").attr("href"))).action());
        assertEquals(WikiDocument.Action.EXTERNAL,
                doc.link(doc.localPath(note.selectFirst("a:containsOwn(external)").attr("href"))).action());
        assertTrue(note.select("script, [onerror]").isEmpty());
        assertNull(doc.footnote("/footnote/999"));
        assertTrue(doc.csp(true).contains("script-src 'none'"));
    }

    @Test
    public void nonFootnoteTargetsRemainOrdinaryAnchors() {
        WikiDocument doc = new WikiDocument("scp-1", "https://scpwiki.com/scp-1", """
                <div id="page-content"><a href="#footnote-1">link</a>
                <div id="footnote-1">not a footnote</div></div>
                """, 0);
        assertEquals("#footnote-1", Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8))
                .selectFirst("a:containsOwn(link)").attr("href"));
    }

    @Test
    public void noteFragmentsAndValidatedDataImagesSurviveCleaning() {
        WikiDocument doc = new WikiDocument("scp-1", "https://scpwiki.com/scp-1", """
                <div id="page-content"><a href="#footnote-1">note</a>
                <div id="elsewhere">article target</div>
                <div class="footnote-footer" id="footnote-1">
                <a href="#inside">inside link</a><b id="inside">target</b>
                <a href="#elsewhere">article fragment</a>
                <img alt="safe" src="data:image/png;base64,aGVsbG8=">
                <img alt="unsafe" src="data:image/svg+xml;base64,PHN2Zz4=">
                </div></div>
                """, 0);
        Document article = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8));
        WikiDocument.Link action = doc.link(doc.localPath(article.selectFirst("a:containsOwn(note)").attr("href")));
        assertEquals("footnote-1", doc.footnoteId(action.destination()));
        assertEquals(action.destination(), doc.footnotePath("footnote-1"));
        assertNull(doc.footnotePath("unknown"));
        Document note = Jsoup.parse(new String(doc.footnote(action.destination()), StandardCharsets.UTF_8));
        assertEquals(doc.origin + action.destination() + "#inside", note.selectFirst("a:containsOwn(inside link)").attr("href"));
        assertNotNull(note.getElementById("inside"));
        WikiDocument.Link target = doc.link(doc.localPath(note.selectFirst("a:containsOwn(article fragment)").attr("href")));
        assertEquals(WikiDocument.Action.ARTICLE, target.action());
        assertEquals("scp-1", target.destination());
        assertEquals("elsewhere", target.fragment());
        assertEquals("data:image/png;base64,aGVsbG8=", note.selectFirst("img[alt=safe]").attr("src"));
        assertFalse(note.selectFirst("img[alt=unsafe]").hasAttr("src"));
    }

    @Test
    public void swipeRequiresDownwardPullStartingAtTop() {
        FootnoteSwipe swipe = new FootnoteSwipe(80);
        swipe.start(0, 0, true);
        assertFalse(swipe.move(3, 40, true));
        assertTrue(swipe.move(4, 81, true));
        swipe.start(0, 0, false);
        assertFalse(swipe.move(0, 100, true));
        swipe.start(0, 0, true);
        assertFalse(swipe.move(0, -100, true));
        assertFalse(swipe.move(0, 100, false));
        swipe.start(0, 0, true);
        assertFalse(swipe.move(100, 40, true));
        assertFalse(swipe.move(100, 200, true));
        swipe.start(0, 0, true);
        swipe.cancel();
        assertFalse(swipe.move(0, 100, true));
    }
}
