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
    record Article(String title, String creator, String html, boolean profile) {}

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
        boolean hasTranslator = content.select("#u-credit-view .credit strong").stream()
                .anyMatch(label -> "Translator:".equals(label.text()));
        if (creator != null && !hasTranslator) {
            // The popover requires Wiki chrome. Drop it only when the reader can
            // show the credited author itself; otherwise preserve the source markup.
            content.select("ul.creditRate:has(#u-credit-view)").remove();
        }
        // The renderer sanitizes these styles and resolves their relative URLs against
        // the canonical page. Do not copy scripts or the surrounding Wiki chrome.
        page.outputSettings().prettyPrint(false);
        boolean profile = page.select("#main-content .page-tags a").stream()
                .anyMatch(tag -> "author".equals(tag.text()) || "artist".equals(tag.text()));
        Document article = Document.createShell(page.baseUri());
        article.outputSettings().prettyPrint(false);
        for (Element style : page.head().select("style, link[href][rel]")) {
            Element copy = style.clone();
            if (style.normalName().equals("link")) {
                var tokens = java.util.Arrays.asList(style.attr("rel").toLowerCase(java.util.Locale.ROOT)
                        .trim().split("\\s+"));
                // Alternate stylesheets are disabled unless selected by the user.
                // The reader has no stylesheet switcher, so don't activate them.
                if (!tokens.contains("stylesheet") || tokens.contains("alternate")) {
                    continue;
                }
                // WikiDocument accepts exactly this rel; retain other attributes.
                copy.attr("rel", "stylesheet");
            }
            article.head().appendChild(copy);
        }
        article.body().appendChild(content.clone());
        return new Article(title == null ? null : title.text(), creator, article.outerHtml(), profile);
    }

    private static String creditedAuthor(Element content) {
        String creator = null;
        for (Element label : content.select("#u-credit-view .credit strong")) {
            if (!"Author:".equals(label.text())) {
                continue;
            }
            // Only use an explicit single Wikidot user on the Author line, not theme or asset credits.
            if (creator != null || !(nextNonBlank(label) instanceof Element user)
                    || !user.is("span.printuser") || !endsCreditLine(user)) {
                return null;
            }
            creator = user.text();
        }
        return creator;
    }

    private static boolean endsCreditLine(Element user) {
        Node end = nextNonBlank(user);
        // Translations may link to the original author's profile in parentheses.
        if (end instanceof TextNode open && "(".equals(open.text().trim())
                && nextNonBlank(open) instanceof Element profile && profile.is("a[href]:not(:has(.printuser))")
                && nextNonBlank(profile) instanceof TextNode close && ")".equals(close.text().trim())) {
            end = nextNonBlank(close);
        }
        return end == null || (end instanceof Element lineBreak && lineBreak.is("br"));
    }

    private static Node nextNonBlank(Node node) {
        Node next = node.nextSibling();
        while (next instanceof TextNode text && text.isBlank()) {
            next = next.nextSibling();
        }
        return next;
    }
}
