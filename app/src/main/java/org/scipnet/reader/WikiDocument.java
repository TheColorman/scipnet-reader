package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.DataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.scipnet.reader.WikiAssetCache.Kind;

/** Rebuilds article markup and grants individual resources and links a per-document local URL. */
final class WikiDocument {
    enum Action { ARTICLE, EXTERNAL, IMAGE, FOOTNOTE }
    record Link(Action action, String destination, URI referer, String fragment) {}
    record Resource(Kind kind, URI url, int depth) {}
    private record ResourceKey(Kind kind, URI url) {}

    private static final String BASE_STYLE =
            "https://d3g0gp89917ko0.cloudfront.net/v--1e049c54eb7c/common--theme/base/css/style.css";
    private static final String SIGMA_STYLE = "https://cdn.scpwiki.com/theme/en/sigma/css/sigma.min.css";
    private static final int MAX_ARTICLE_CHARS = 4 << 20;
    private static final int MAX_RESOURCES = 512;
    private static final int MAX_LINKS = 8192;
    private static final int MAX_DEPTH = 10;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9_-]*(?::[a-z0-9][a-z0-9_-]*)?");
    private static final Pattern SRCSET_DESCRIPTOR = Pattern.compile("(?:[1-9][0-9]*w|[0-9]*(?:\\.[0-9]+)?x)");
    private static final Pattern DATA_ASSET = Pattern.compile(
            "(?i)data:(image/(?:png|jpeg|gif|webp|avif|bmp)|font/(?:woff2?|ttf|otf)|application/font-woff)"
                    + ";base64,[a-z0-9+/=\\r\\n]+");
    private static final Set<String> SCRIPT_TYPES = Set.of(
            "", "text/javascript", "application/javascript", "module", "application/json", "application/ld+json");
    private static final Set<String> STRIP_ATTRIBUTES = Set.of(
            "target", "ping", "download", "attributionsrc", "srcdoc", "autofocus", "nonce",
            "formaction", "formtarget", "action", "manifest", "background", "allow", "allowfullscreen");
    // These are article-adjacent credits and navigation, not recursive reading targets.
    // Do not exclude footnotes, collapsibles, or tabs: they can contain the article itself.
    private static final String NON_ARTICLE_LINKS = String.join(", ",
            ".creditRate", ".creditModule", "#u-credit-view", ".u-credit-view",
            "#u-credit-view-button", ".licensebox", ".license-box",
            ".authorbox", ".author-box", ".authorlink-wrapper", ".authorlink", ".author-link", ".printuser",
            ".image-license", ".image-attribution",
            "#footer-wikiwalk", ".footer-wikiwalk", ".footer-wikiwalk-nav",
            "header", "nav", "footer", "#header", "#top-bar", "#side-bar",
            "#page-title", "#breadcrumbs", "#footer", "#license-area",
            "#page-options-container", ".page-tags", ".page-rate-widget-box", ".module-header");

    final String origin = "https://r-" + UUID.randomUUID() + ".scipnet.invalid";
    final String page = origin + "/article";
    final URI referer;
    final byte[] html;
    final boolean hasArticleWarning;
    final List<String> articleTargets;
    private final String slug;
    private final Map<String, Resource> resources = new LinkedHashMap<>();
    private final Map<ResourceKey, String> resourcePaths = new LinkedHashMap<>();
    private final Map<String, Link> links = new LinkedHashMap<>();
    private final Map<String, byte[]> footnotes = new LinkedHashMap<>();
    private final Map<String, String> footnoteIds = new LinkedHashMap<>();
    private volatile boolean audioIncomplete;

    WikiDocument(String slug, String pageUrl, String rawHtml, int scrollY) {
        this(slug, pageUrl, rawHtml, scrollY, false);
    }

    WikiDocument(String slug, String pageUrl, String rawHtml, int scrollY, boolean followLinks) {
        this.slug = slug == null ? "" : slug.toLowerCase(Locale.ROOT);
        URI parsedUrl = WikiAssetCache.resolve(null, pageUrl);
        referer = parsedUrl != null && WikiAssetCache.wikiHost(parsedUrl.getHost()) ? parsedUrl
                : URI.create("https://scpwiki.com/" + (SLUG.matcher(this.slug).matches() ? this.slug : ""));
        boolean truncated = rawHtml != null && rawHtml.length() > MAX_ARTICLE_CHARS;
        Document source = Jsoup.parse(rawHtml == null ? "" : truncated ? rawHtml.substring(0, MAX_ARTICLE_CHARS) : rawHtml);
        Document result = shell();
        Element head = result.head();
        head.appendElement("link").attr("rel", "stylesheet").attr("href", origin + "/static/fallback.css");
        Set<URI> themes = new LinkedHashSet<>();
        themes.add(URI.create(BASE_STYLE));
        themes.add(URI.create(SIGMA_STYLE));
        themes.addAll(WikiThemes.collect(source, referer));
        for (URI theme : themes) {
            String href = register(theme, Kind.STYLE, 0);
            if (href != null) {
                head.appendElement("link").attr("rel", "stylesheet").attr("href", href);
            }
        }
        head.appendElement("script").attr("src", origin + "/static/compat.js");
        hasArticleWarning = adaptArticleWarning(source, scrollY);
        rewrite(source, referer, 0, false);
        moveHead(source, result);
        head.appendElement("link").attr("rel", "stylesheet").attr("href", origin + "/static/layout.css");

        Element body = result.body();
        for (String attribute : List.of("class", "style", "dir", "lang")) {
            if (source.body().hasAttr(attribute)) {
                body.attr(attribute, source.body().attr(attribute));
            }
        }
        body.id("html-body");
        Element main = body.appendElement("div").id("skrollr-body")
                .appendElement("div").id("container-wrap-wrap")
                .appendElement("div").id("container-wrap")
                .appendElement("div").id("container")
                .appendElement("div").id("content-wrap")
                .appendElement("main").id("main-content");
        Element originalContent = source.getElementById("page-content");
        Element content;
        if (originalContent != null && originalContent != source.body() && originalContent.closest("body") == source.body()) {
            main.appendChild(originalContent);
            content = originalContent;
        } else {
            content = main.appendElement("div").id("page-content");
            moveChildren(source.body(), content);
        }
        if (truncated) {
            content.appendElement("p").text("This article was shortened in the reader.");
            String fullArticle = registerLink(Action.EXTERNAL, referer.toASCIIString());
            if (fullArticle != null) {
                content.appendElement("p").appendElement("a").attr("href", fullArticle)
                        .text("Read the full article in your browser");
            }
        }
        articleTargets = followLinks ? collectArticleTargets(content) : List.of();
        prepareFootnotes(content);
        html = bytes(result);
    }

    private void prepareFootnotes(Element content) {
        Safelist safe = Safelist.relaxed()
                .addAttributes(":all", "class", "style", "dir", "lang", "title", "id")
                .addAttributes("a", "name")
                .addProtocols("a", "href", "https")
                .addProtocols("img", "src", "https", "data");
        Map<Element, String> prepared = new LinkedHashMap<>();
        Map<String, Element> ids = new LinkedHashMap<>();
        for (Element element : content.select("[id]")) {
            ids.putIfAbsent(element.id(), element);
        }
        Set<Element> rejected = new LinkedHashSet<>();
        int totalChars = 0;
        for (Element anchor : content.select("a[href^=#footnote-]")) {
            String id = anchor.attr("href").substring(1);
            Element target = ids.get(id);
            if (target == null || !target.hasClass("footnote-footer") || target == anchor
                    || anchor.closest(".footnote-footer") != null) {
                continue;
            }
            String path = prepared.get(target);
            byte[] noteBytes = null;
            if (path == null) {
                if (footnotes.size() >= 256 || rejected.contains(target)) {
                    continue;
                }
                int length = target.outerHtml().length();
                if (length > MAX_ARTICLE_CHARS - totalChars) {
                    rejected.add(target);
                    continue;
                }
                totalChars += length;
                path = "/footnote/" + footnotes.size();
                Document fragment = Document.createShell("");
                fragment.body().appendChild(target.clone());
                for (Element image : fragment.select("img[src^=data:]")) {
                    if (!dataAsset(image.attr("src"), Kind.IMAGE)) {
                        image.removeAttr("src");
                    }
                }
                for (Element link : fragment.select("a[href^=#]")) {
                    String fragmentId = link.attr("href").substring(1);
                    if (fragmentId.isEmpty()) {
                        continue;
                    }
                    Element local = fragment.getElementById(fragmentId);
                    if (local == null) {
                        for (Element named : fragment.select("a[name]")) {
                            if (fragmentId.equals(named.attr("name"))) {
                                local = named;
                                break;
                            }
                        }
                    }
                    String destination;
                    if (local != null) {
                        try {
                            destination = origin + path + new URI(null, null, null, fragmentId).toASCIIString();
                        } catch (java.net.URISyntaxException invalid) {
                            destination = null;
                        }
                    } else {
                        destination = registerLink(Action.ARTICLE, slug, fragmentId);
                    }
                    if (destination == null) {
                        link.removeAttr("href");
                    } else {
                        link.attr("href", destination);
                    }
                }
                Document cleaned = new Cleaner(safe).clean(fragment);
                Document note = shell();
                note.head().appendElement("link").attr("rel", "stylesheet")
                        .attr("href", origin + "/static/footnote.css");
                moveChildren(cleaned.body(), note.body());
                noteBytes = bytes(note);
            }
            String link = registerLink(Action.FOOTNOTE, path);
            if (link != null) {
                if (noteBytes != null) {
                    footnotes.put(path, noteBytes);
                    footnoteIds.put(id, path);
                    prepared.put(target, path);
                }
                anchor.attr("href", link);
                for (Attribute attribute : anchor.attributes().asList()) {
                    if (attribute.getKey().toLowerCase(Locale.ROOT).startsWith("on")) {
                        anchor.removeAttr(attribute.getKey());
                    }
                }
            }
        }
    }

    byte[] footnote(String path) {
        return footnotes.get(path);
    }

    String footnotePath(String id) {
        return footnoteIds.get(id);
    }

    String footnoteId(String path) {
        for (Map.Entry<String, String> entry : footnoteIds.entrySet()) {
            if (entry.getValue().equals(path)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private List<String> collectArticleTargets(Element content) {
        Set<String> targets = new LinkedHashSet<>();
        for (Element anchor : content.select("a[href], area[href]")) {
            // Only filter crawl candidates. Credits and their assets/links still render
            // normally and remain available for explicit navigation by the reader.
            if (anchor.closest(NON_ARTICLE_LINKS) != null) {
                continue;
            }
            Link link = link(localPath(anchor.attr("href")));
            if (link != null && link.action() == Action.ARTICLE && !slug.equals(link.destination())) {
                targets.add(link.destination());
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(targets));
    }

    private static boolean adaptArticleWarning(Document source, int scrollY) {
        Element content = source.getElementById("page-content");
        if (content == null) {
            return false;
        }
        Element warning = content.selectFirst("ul.modal-wrapper > li.unfolded > #u-adult-warning");
        Element modal = warning == null ? null : warning.closest("ul.modal-wrapper");
        Element action = warning == null ? null
                : warning.selectFirst(".foldable-list-container.choice > a[href^=\"javascript:\"]");
        if (modal == null || modal.parent() != content || action == null) {
            return false;
        }

        // The extracted article has no Wiki foldable-list script or modal chrome. Keep
        // the notice visible and the article hidden until the reader chooses Continue.
        warning.attr("data-scipnet-warning", "");
        action.replaceWith(new Element("button").attr("type", "button")
                .attr("data-scipnet-continue", "").text(action.text()));
        modal.before(warning);
        modal.remove();
        Element gated = content.appendElement("div").attr("data-scipnet-gated", "")
                .attr("data-scipnet-hidden", "");
        if (scrollY > 0) {
            gated.attr("data-scipnet-restore-y", Integer.toString(scrollY));
        }
        for (Node node : new ArrayList<>(content.childNodes())) {
            if (node != warning && node != gated) {
                gated.appendChild(node);
            }
        }
        return true;
    }

    synchronized Resource resource(String path) {
        return resources.get(path);
    }

    synchronized List<Resource> resources() {
        return new ArrayList<>(resources.values());
    }

    boolean audioComplete() {
        return !audioIncomplete;
    }

    boolean registerLinkedImages() {
        boolean complete = true;
        for (Link link : links.values()) {
            if (link.action() == Action.IMAGE
                    && register(WikiAssetCache.resolve(null, link.destination()), Kind.IMAGE, 0) == null) {
                complete = false;
            }
        }
        return complete;
    }

    Link link(String path) {
        return links.get(path);
    }

    String csp(boolean embed) {
        return "default-src 'none'; base-uri 'none'; connect-src 'none'; object-src 'none'; "
                + "worker-src 'none'; form-action 'none'; " + (embed ? "" : "frame-ancestors 'none'; ")
                + "frame-src " + (embed ? "'none'" : origin + "/embed/") + "; "
                + "img-src data: " + origin + "/image/; "
                + "media-src " + origin + "/audio/; "
                + "font-src data: " + origin + "/font/; "
                + "style-src 'unsafe-inline' " + origin + "/style/ " + origin + "/static/; "
                + "script-src " + (embed ? "'none'" : "'unsafe-inline' " + origin + "/script/ " + origin + "/static/")
                + "; sandbox" + (embed ? "" : " allow-scripts") + ";";
    }

    String rewriteCss(String css, URI base, int depth) {
        return WikiCss.rewrite(css, (value, imported) -> {
            if (!imported && value.startsWith("#")) {
                return value;
            }
            if (!imported && dataAsset(value, null)) {
                return value;
            }
            URI remote = WikiAssetCache.resolve(base, value);
            if (isSiteHeaderBackdrop(remote)) {
                return null;
            }
            Kind kind = imported ? Kind.STYLE : WikiAssetCache.looksLikeFont(remote) ? Kind.FONT : Kind.IMAGE;
            String local = register(remote, kind, depth + 1);
            return local == null || remote.getRawFragment() == null ? local : local + "#" + remote.getRawFragment();
        });
    }

    private static boolean isSiteHeaderBackdrop(URI url) {
        // These are Wiki header decorations; the reader has no Wiki header.
        return url != null && (
                ("cdn.scpwiki.com".equals(url.getHost())
                        && "/theme/en/sigma/images/body_bg.svg".equals(url.getPath()))
                || ("scp-wiki.wdfiles.com".equals(url.getHost())
                        && "/local--files/theme:classic/classic_body_bg.png".equals(url.getPath())));
    }

    byte[] rewriteEmbed(String html, URI base, int depth) {
        Document source = Jsoup.parse(html);
        rewrite(source, base, depth, true);
        Document result = shell();
        result.head().appendElement("link").attr("rel", "stylesheet").attr("href", origin + "/static/fallback.css");
        moveHead(source, result);
        result.body().attr("style", source.body().attr("style")).attr("class", source.body().className());
        moveChildren(source.body(), result.body());
        return bytes(result);
    }

    private void rewrite(Document source, URI base, int depth, boolean embed) {
        source.select("base, meta, applet, portal, fencedframe, foreignObject").remove();
        for (Element el : source.getAllElements()) {
            for (Attribute attribute : el.attributes().asList()) {
                String key = attribute.getKey().toLowerCase(Locale.ROOT);
                if (STRIP_ATTRIBUTES.contains(key) || (embed && key.startsWith("on"))) {
                    el.removeAttr(attribute.getKey());
                }
            }
            if (el.hasAttr("style")) {
                el.attr("style", rewriteCss(el.attr("style"), base, depth));
            }
        }
        for (Element style : source.select("style")) {
            String css = rewriteCss(style.data(), base, depth);
            style.empty().appendChild(new DataNode(css));
        }
        for (Element link : source.select("link")) {
            if (!"stylesheet".equalsIgnoreCase(link.attr("rel").trim())
                    || !resourceAttr(link, "href", base, Kind.STYLE, depth)) {
                link.remove();
            } else {
                link.removeAttr("integrity");
            }
        }
        for (Element script : source.select("script")) {
            if (embed || !SCRIPT_TYPES.contains(script.attr("type").trim().toLowerCase(Locale.ROOT))
                    || (script.hasAttr("src") && !resourceAttr(script, "src", base, Kind.SCRIPT, depth))) {
                script.remove();
            }
        }
        for (Element frame : source.select("iframe, frame")) {
            URI url = WikiAssetCache.resolve(base, frame.attr("src"));
            String local = !embed ? register(url, Kind.EMBED, depth + 1) : null;
            if (local != null) {
                frame.tagName("iframe").attr("src", local).attr("sandbox", "")
                        .attr("title", frame.attr("title").trim().isEmpty() ? "Wiki embed" : frame.attr("title"));
                frame.after(mediaLink(url, "Open original embed in browser"));
            } else if (url != null && !embed) {
                frame.replaceWith(mediaLink(url, "Open embedded content in browser"));
            } else {
                frame.remove();
            }
        }
        for (Element audio : source.select("audio")) {
            rewriteAudio(audio, base, depth, embed);
        }
        for (Element media : source.select("object, embed, video")) {
            Element child = media.selectFirst("source[src]");
            URI url = WikiAssetCache.resolve(base, media.is("object") ? media.attr("data")
                    : media.hasAttr("src") ? media.attr("src") : child == null ? "" : child.attr("src"));
            if (!embed && url != null) {
                media.replaceWith(mediaLink(url, "Open embedded media in browser"));
            } else {
                media.remove();
            }
        }
        for (Element image : source.select("img")) {
            URI remote = WikiAssetCache.resolve(base, image.hasAttr("src") ? image.attr("src") : image.attr("data-src"));
            String original = image.hasAttr("src") ? image.attr("src") : image.attr("data-src");
            if (!dataAsset(original, Kind.IMAGE)) {
                String local = register(remote, Kind.IMAGE, depth);
                if (local != null) {
                    image.attr("src", local);
                } else {
                    image.removeAttr("src");
                }
            }
            rewriteSrcset(image, base, depth);
            Element wrapper = image.closest("picture");
            if (wrapper == null) {
                wrapper = image;
            }
            if (!embed && remote != null && wrapper.closest("a, button, label") == null) {
                URI approved = WikiAssetCache.approved(remote, Kind.IMAGE);
                String target = registerLink(approved != null ? Action.IMAGE : Action.EXTERNAL,
                        (approved != null ? approved : remote).toASCIIString());
                if (target != null) {
                    wrapper.wrap("<a class=\"scipnet-image-link\"></a>");
                    wrapper.parent().attr("href", target);
                    if (image.attr("alt").trim().isEmpty()) {
                        wrapper.parent().attr("aria-label", "Open image");
                    }
                    if (approved == null && image.attr("alt").trim().isEmpty()) {
                        image.attr("alt", "Open image in browser");
                    }
                }
            }
        }
        for (Element src : source.select("picture > source")) {
            resourceAttr(src, "src", base, Kind.IMAGE, depth);
            rewriteSrcset(src, base, depth);
        }
        for (Element svg : source.select("svg image, svg use, svg feImage")) {
            for (String href : List.of("href", "xlink:href")) {
                if (svg.hasAttr(href) && !svg.attr(href).startsWith("#")) {
                    resourceAttr(svg, href, base, Kind.IMAGE, depth);
                }
            }
        }
        for (Element anchor : source.select("a[href], area[href]")) {
            rewriteLink(anchor, base, embed);
        }
    }

    private void rewriteAudio(Element original, URI base, int depth, boolean embed) {
        Element player = new Element("audio").attr("controls", "").attr("preload", "none");
        URI fallback = null;
        if (original.hasAttr("src")) {
            fallback = WikiAssetCache.resolve(base, original.attr("src"));
            String local = register(fallback, Kind.AUDIO, depth);
            if (local != null) {
                player.attr("src", local);
            } else {
                audioIncomplete = true;
            }
        } else {
            for (Element source : original.select("source[src]")) {
                URI remote = WikiAssetCache.resolve(base, source.attr("src"));
                if (fallback == null) {
                    fallback = remote;
                }
                String local = register(remote, Kind.AUDIO, depth);
                if (local != null) {
                    if (player.selectFirst("source") == null) {
                        fallback = remote;
                    }
                    player.appendElement("source").attr("src", local);
                } else {
                    audioIncomplete = true;
                }
            }
        }
        boolean playable = player.hasAttr("src") || player.selectFirst("source") != null;
        if (!playable) {
            audioIncomplete = true;
            if (embed) {
                original.replaceWith(embedAudioNote());
            } else if (fallback != null) {
                original.replaceWith(mediaLink(fallback, "Open audio in browser"));
            } else {
                original.remove();
            }
            return;
        }
        // No author-controlled playback flags or event handlers survive.
        original.replaceWith(player);
        if (fallback != null) {
            if (embed) {
                player.after(embedAudioNote());
            } else {
                player.appendChild(mediaLink(fallback, "Open audio in browser"));
                Element note = mediaLink(fallback, "Open audio in browser");
                note.attr("hidden", "").attr("data-scipnet-audio-fallback", "");
                player.after(note);
            }
        }
    }

    private static Element embedAudioNote() {
        return new Element("span").addClass("scipnet-embed-note")
                .text("If audio is unavailable, use “Open original embed in browser” below.");
    }

    private void rewriteLink(Element anchor, URI base, boolean embed) {
        String href = anchor.attr("href").trim();
        if (links.containsKey(localPath(href)) || href.startsWith("#")) {
            return;
        }
        if (!embed && href.regionMatches(true, 0, "javascript:", 0, "javascript:".length())) {
            String id = anchor.id();
            if (id.startsWith("footnoteref-")) {
                anchor.attr("href", "#footnote-" + id.substring("footnoteref-".length()));
            } else {
                Element footer = anchor.closest(".footnote-footer[id^=footnote-]");
                if (footer != null && anchor == footer.selectFirst("a")) {
                    anchor.attr("href", "#footnoteref-" + footer.id().substring("footnote-".length()));
                }
            }
            return;
        }
        URI url = WikiAssetCache.resolve(base, href);
        if (url == null || embed) {
            anchor.removeAttr("href");
            return;
        }
        URI image = WikiAssetCache.approved(url, Kind.IMAGE);
        String article = wikiPageTarget(url);
        String target;
        if (image != null && WikiAssetCache.looksLikeImage(image)) {
            target = registerLink(Action.IMAGE, image.toASCIIString());
        } else if (article != null && url.getRawFragment() != null && article.equals(slug)) {
            target = "#" + url.getRawFragment();
        } else if (article != null) {
            target = registerLink(Action.ARTICLE, article, url.getRawFragment());
        } else {
            target = registerLink(Action.EXTERNAL, url.toASCIIString());
        }
        if (target == null) {
            anchor.removeAttr("href");
        } else {
            anchor.attr("href", target);
        }
    }

    private String wikiPageTarget(URI url) {
        String path = url.getPath();
        if (!WikiAssetCache.wikiHost(url.getHost()) || url.getRawQuery() != null || path.length() < 2) {
            return null;
        }
        String route = url.getRawPath().substring(1);
        if (WikiHubRoute.isListing(route)) {
            return route;
        }
        String candidate = path.substring(1).toLowerCase(Locale.ROOT);
        return candidate.length() <= 200 && SLUG.matcher(candidate).matches() && !candidate.startsWith("system:")
                && !candidate.startsWith("forum:") && !candidate.startsWith("random:") ? candidate : null;
    }

    private boolean resourceAttr(Element element, String attribute, URI base, Kind kind, int depth) {
        String local = register(WikiAssetCache.resolve(base, element.attr(attribute)), kind, depth);
        if (local == null) {
            element.removeAttr(attribute);
            return false;
        }
        element.attr(attribute, local);
        return true;
    }

    private void rewriteSrcset(Element element, URI base, int depth) {
        if (!element.hasAttr("srcset")) {
            return;
        }
        List<String> rewritten = new ArrayList<>();
        for (String candidate : element.attr("srcset").split(",")) {
            String[] parts = candidate.trim().split("\\s+", 2);
            if (parts.length == 2 && !SRCSET_DESCRIPTOR.matcher(parts[1]).matches()) {
                continue;
            }
            String url = register(WikiAssetCache.resolve(base, parts[0]), Kind.IMAGE, depth);
            if (url != null) {
                rewritten.add(url + (parts.length == 2 ? " " + parts[1] : ""));
            }
        }
        if (rewritten.isEmpty()) {
            element.removeAttr("srcset");
        } else {
            element.attr("srcset", String.join(", ", rewritten));
        }
    }

    private synchronized String register(URI raw, Kind kind, int depth) {
        URI url = WikiAssetCache.approved(raw, kind);
        if (url == null || depth > MAX_DEPTH) {
            return null;
        }
        ResourceKey key = new ResourceKey(kind, url);
        String path = resourcePaths.get(key);
        if (path == null) {
            if (resources.size() >= MAX_RESOURCES) {
                return null;
            }
            path = "/" + kind.path + "/" + resources.size();
            resources.put(path, new Resource(kind, url, depth));
            resourcePaths.put(key, path);
        }
        return origin + path;
    }

    private String registerLink(Action action, String destination) {
        return registerLink(action, destination, null);
    }

    private String registerLink(Action action, String destination, String fragment) {
        if (links.size() >= MAX_LINKS) {
            return null;
        }
        String path = "/go/" + links.size();
        links.put(path, new Link(action, destination, referer, fragment));
        return origin + path;
    }

    String localPath(String url) {
        return url.startsWith(origin + "/") ? url.substring(origin.length()) : "";
    }

    private Element mediaLink(URI url, String label) {
        String link = registerLink(Action.EXTERNAL, url.toASCIIString());
        Element note = new Element("span").addClass("scipnet-embed-note");
        if (link == null) {
            note.text(label);
        } else {
            note.appendElement("a").attr("href", link).text(label);
        }
        return note;
    }

    private static boolean dataAsset(String value, Kind kind) {
        if (value.length() > 512 * 1024 || !value.regionMatches(true, 0, "data:", 0, 5)) {
            return false;
        }
        Matcher match = DATA_ASSET.matcher(value);
        return match.matches() && (kind != Kind.IMAGE || match.group(1).toLowerCase(Locale.ROOT).startsWith("image/"));
    }

    private static Document shell() {
        Document result = Document.createShell("");
        result.outputSettings().prettyPrint(false);
        result.head().appendElement("meta").attr("charset", "utf-8");
        result.head().appendElement("meta").attr("name", "viewport").attr("content", "width=device-width, initial-scale=1");
        return result;
    }

    private static void moveHead(Document from, Document to) {
        for (Element element : from.head().select("link, style, script")) {
            to.head().appendChild(element);
        }
    }

    private static void moveChildren(Element from, Element to) {
        for (Node node : new ArrayList<>(from.childNodes())) {
            to.appendChild(node);
        }
    }

    private static byte[] bytes(Document document) {
        return ("<!doctype html>" + document.outerHtml()).getBytes(StandardCharsets.UTF_8);
    }
}
