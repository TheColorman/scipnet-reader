package org.scipnet.reader;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class WikiSearchTest {
    private final List<WikiSearch.Entry> entries = List.of(
            new WikiSearch.Entry("scp-173", "The Sculpture - The Original", "Moto42"),
            new WikiSearch.Entry("scp-1730", "What Happened to Site-13?", "djkaktus"),
            new WikiSearch.Entry("scp-002", "The Living Room", "Unknown"),
            new WikiSearch.Entry("antimemetics-division-hub", "Antimemetics Division Hub", "qntm"),
            new WikiSearch.Entry("we-need-to-talk-about-fifty-five", "We Need To Talk About Fifty-Five", "qntm"),
            new WikiSearch.Entry("goi-a", "An Unusual Sculpture", "Another Author"));

    @Test
    public void numbersAcceptCommonFormatsAndRankExactFirst() throws Exception {
        for (String query : List.of("173", "SCP-173", "scp 173", "SCP173", "00173")) {
            assertEquals("scp-173", WikiSearch.find(entries, query, 200).get(0).slug());
        }
        assertEquals("scp-002", WikiSearch.find(entries, "2", 200).get(0).slug());
    }

    @Test
    public void searchesTitlesAuthorsAndMixedTerms() throws Exception {
        assertEquals("scp-173", WikiSearch.find(entries, "the sculpture", 200).get(0).slug());
        assertEquals(2, WikiSearch.find(entries, "QNTM", 200).size());
        assertEquals("we-need-to-talk-about-fifty-five",
                WikiSearch.find(entries, "qntm fifty five", 200).get(0).slug());
        assertEquals("goi-a", WikiSearch.find(entries, "another sculpture", 200).get(0).slug());
        assertTrue(WikiSearch.find(entries, "does not exist", 200).isEmpty());
        assertTrue(WikiSearch.find(entries, "  ", 200).isEmpty());
        assertTrue(WikiSearch.find(entries, "---", 200).isEmpty());
    }

    @Test
    public void unicodePunctuationAndAccentsAreNormalized() throws Exception {
        List<WikiSearch.Entry> accented = List.of(new WikiSearch.Entry("tale", "Déjà — Vu", "Zoë"));
        assertEquals(1, WikiSearch.find(accented, "deja vu zoe", 200).size());
    }

    @Test
    public void parsesRealSeriesMarkupWithoutFetchingArticles() throws Exception {
        Map<String, String> titles = WikiSearch.seriesTitles("""
                <ul>
                <li><a href="/scp-173">SCP-173</a> - The Sculpture - <strong>The Original</strong></li>
                <li><a href="https://scp-wiki.wikidot.com/scp-002">SCP-002</a> – The Living Room</li>
                <li><a href="/scp-003">SCP-003</a> - <em>Biological Motherboard</em></li>
                <li><a href="/scp-004">SCP-004</a> - [ACCESS DENIED]</li>
                <li><a href="https://evil.example/scp-173">SCP-173</a> - Incorrect</li>
                <li><a href="/other">Other hub</a> - Not an SCP</li>
                </ul>""");
        assertEquals(3, titles.size());
        assertEquals("The Sculpture - The Original", titles.get("scp-173"));
        assertEquals("Biological Motherboard", titles.get("scp-003"));
        List<WikiSearch.Entry> enriched = List.of(new WikiSearch.Entry("scp-173", titles.get("scp-173"), "Moto42"));
        assertEquals("scp-173", WikiSearch.find(enriched, "The Sculpture", 200).get(0).slug());
        assertEquals("SCP-173 — The Sculpture - The Original", enriched.get(0).label());
        assertEquals("SCP-173", new WikiSearch.Entry("scp-173", "SCP-173", "Moto42").label());
    }

    @Test
    public void recognizesSeriesWithoutMistakingArticlesForListings() {
        assertTrue(WikiSearch.isSeries("scp-series"));
        assertTrue(WikiSearch.isSeries("scp-series-10"));
        assertTrue(WikiSearch.isSeries("lost-scp-series"));
        assertFalse(WikiSearch.isSeries("scp-173"));
    }

    @Test
    public void resultsAreBoundedAndDeterministic() throws Exception {
        List<WikiSearch.Entry> many = new ArrayList<>();
        for (int i = 250; i >= 0; i--) {
            many.add(new WikiSearch.Entry(String.format("tale-%03d", i), "Shared title", "Author"));
        }
        List<WikiSearch.Entry> found = WikiSearch.find(many, "shared", 200);
        assertEquals(200, found.size());
        assertEquals("tale-000", found.get(0).slug());
        assertEquals("tale-199", found.get(199).slug());
    }

    @Test
    public void filteringHonorsCancellation() throws Exception {
        Thread.currentThread().interrupt();
        try {
            WikiSearch.find(entries, "sculpture", 200);
            fail("Expected interruption");
        } catch (InterruptedException expected) {
            // A superseded or stopped search must not consume the next query's worker.
        } finally {
            Thread.interrupted();
        }
    }
}
