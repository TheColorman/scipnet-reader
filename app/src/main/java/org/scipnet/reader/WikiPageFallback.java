package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.io.IOException;
import java.io.InputStream;

/** Extracts an article without importing the surrounding Wiki site or following its links. */
final class WikiPageFallback {
    record Article(String title, String creator, String html) {}

    static Article fetch(String slug) throws IOException {
        try (WikiDataSource source = WikiDataSource.openWikiPage(slug);
                InputStream body = source.body()) {
            Document page = Jsoup.parse(body, null, WikiDataSource.WIKI + slug);
            WikiDataSource.checkInterrupted();
            return extract(page);
        }
    }

    static Article extract(Document page) throws IOException {
        Element content = page.selectFirst("#main-content > div#page-content");
        if (content == null || (!content.hasText() && content.childrenSize() == 0)) {
            throw new IOException("SCP Wiki returned no article content");
        }
        Element title = page.selectFirst("#main-content > #page-title");
        String creator = creditedAuthor(content);
        if (creator != null) {
            // The popover requires Wiki chrome. Drop it only when the reader can
            // show the credited author itself; otherwise preserve the source markup.
            content.select("ul.creditRate:has(#u-credit-view)").remove();
        }
        // Keep the content wrapper and relative links for the existing isolated renderer.
        page.outputSettings().prettyPrint(false);
        return new Article(title == null ? null : title.text(), creator, content.outerHtml());
    }

    private static String creditedAuthor(Element content) {
        String creator = null;
        for (Element label : content.select("#u-credit-view .credit strong")) {
            if (!"Author:".equals(label.text())) {
                continue;
            }
            // Only use an explicit single Wikidot user on the Author line, not theme or asset credits.
            if (creator != null || !(nextNonBlank(label) instanceof Element user)
                    || !user.is("span.printuser")
                    || !(nextNonBlank(user) instanceof Element end) || !end.normalName().equals("br")) {
                return null;
            }
            creator = user.text();
        }
        return creator;
    }

    private static Node nextNonBlank(Node node) {
        Node next = node.nextSibling();
        while (next instanceof TextNode text && text.isBlank()) {
            next = next.nextSibling();
        }
        return next;
    }
}
