package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WikiHubRouteTest {
    private static final String AFTERLIFE = "foundation-tales/tag/-scp,-goi-format,-hub,afterlife";

    @Test
    public void servesFiltersAndPaginationWithoutAcceptingArbitraryWikiPaths() {
        assertTrue(WikiHubRoute.isTalesListing(AFTERLIFE));
        assertTrue(WikiHubRoute.isTalesListing(AFTERLIFE + "/p/2"));
        assertTrue(WikiHubRoute.isTalesListing("foundation-tales/p/733"));
        assertTrue(WikiHubRoute.isTalesListing("foundation-tales/tag/-scp,-goi-format,-hub,_genreless"));
        assertTrue(WikiHubRoute.isTalesListing("foundation-tales/tag/-scp,-goi-format,-hub,s%26c-plastics"));
        for (String invalid : List.of("foundation-tales", "foundation-tales/tag/",
                "foundation-tales/tag/afterlife,,tale", AFTERLIFE + "/edit/true",
                AFTERLIFE + "/p/0", AFTERLIFE + "/p/2?x=3", "../" + AFTERLIFE,
                "foundation-tales/tag/afterlife%2fp%2f2", "scp-hub/tag/afterlife")) {
            assertFalse(invalid, WikiHubRoute.isTalesListing(invalid));
        }
    }

    @Test
    public void routesTalesLinksAndFragmentsInsideTheReader() {
        WikiDocument doc = new WikiDocument("foundation-tales", WikiDataSource.WIKI + "foundation-tales", """
                <a id="filter" href="/%s">Afterlife</a>
                <a id="next" href="https://scpwiki.com/%s/p/2#results">Next</a>
                <a id="outside" href="https://example.com/%s">Other site</a>
                <a id="edit" href="/%s/edit/true">Edit</a>
                <a id="query" href="/%s?x=3">Query</a>
                """.formatted(AFTERLIFE, AFTERLIFE, AFTERLIFE, AFTERLIFE, AFTERLIFE), 0);

        assertEquals(new WikiDocument.Link(WikiDocument.Action.ARTICLE, AFTERLIFE, doc.referer, null),
                link(doc, "filter"));
        assertEquals(new WikiDocument.Link(WikiDocument.Action.ARTICLE, AFTERLIFE + "/p/2", doc.referer, "results"),
                link(doc, "next"));
        for (String id : List.of("outside", "edit", "query")) {
            assertEquals(WikiDocument.Action.EXTERNAL, link(doc, id).action());
        }
    }

    private static WikiDocument.Link link(WikiDocument doc, String id) {
        String href = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8)).getElementById(id).attr("href");
        return doc.link(doc.localPath(href));
    }
}
