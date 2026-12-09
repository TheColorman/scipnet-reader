package org.scipnet.reader;

import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.scipnet.reader.WikiAssetCache.Kind;

/** Reconstructs style-frame order when extracted articles omit shared theme styles. */
final class WikiThemes {
    private record Theme(int priority, URI url) {}

    private static final String CDN = "cdn.scpwiki.com";
    private static final String BHL_ROOT = "/theme/en/black-highlighter/css/min/";
    private static final String BHL_UPSTREAM = "/Black-Highlighter/css/min/";
    private static final String WIKI_FILES = "scp-wiki.wdfiles.com";
    private static final Theme NORMALIZE = new Theme(1, URI.create("https://" + CDN + BHL_ROOT + "normalize.min.css"));
    private static final Theme BHL = new Theme(2, URI.create("https://" + CDN + BHL_ROOT + "black-highlighter.min.css"));
    private static final Theme JAKSTYLE = attachment(3, "theme:jakstyle");
    private static final Theme INTERNAL_AFFAIRS = attachment(4, "theme:internal-affairs");
    private static final Theme BETTER_FOOTNOTES = attachment(4, "component:betterfootnotes");
    private static final List<Theme> KNOWN = List.of(NORMALIZE, BHL, JAKSTYLE, INTERNAL_AFFAIRS, BETTER_FOOTNOTES);
    // Internal Affairs also styles BetterFootnotes; the Wiki's header/sidebar components aren't needed here.
    private static final Map<URI, List<Theme>> PREREQUISITES = Map.of(
            BHL.url(), List.of(NORMALIZE),
            JAKSTYLE.url(), List.of(BHL),
            INTERNAL_AFFAIRS.url(), List.of(JAKSTYLE, BETTER_FOOTNOTES));
    private static final Comparator<Theme> BY_PRIORITY = Comparator.comparingInt(Theme::priority);

    private WikiThemes() {}

    static List<URI> collect(Document source, URI referer) {
        Map<URI, Theme> themes = new LinkedHashMap<>();
        declared(source, referer).stream().sorted(BY_PRIORITY)
                .forEach(theme -> themes.putIfAbsent(key(theme.url()), theme));
        for (URI key : new ArrayList<>(themes.keySet())) {
            addMissing(key, themes);
        }

        Map<URI, URI> ordered = new LinkedHashMap<>();
        themes.entrySet().stream().sorted(Map.Entry.comparingByValue(BY_PRIORITY))
                .forEach(theme -> append(theme.getKey(), themes, ordered));
        return Collections.unmodifiableList(new ArrayList<>(ordered.values()));
    }

    private static Theme attachment(int priority, String page) {
        return new Theme(priority, URI.create("https://" + WIKI_FILES + "/local--code/" + page + "/1"));
    }

    private static URI key(URI url) {
        String host = url.getHost();
        String path = url.getPath();
        if ("nu-scptheme.github.io".equals(host) && path.startsWith(BHL_UPSTREAM)) {
            host = CDN;
            path = BHL_ROOT + path.substring(BHL_UPSTREAM.length());
        } else if ("scp-wiki-cdn.nyc3.cdn.digitaloceanspaces.com".equals(host)) {
            host = CDN;
        } else if (WikiAssetCache.wikiHost(host)) {
            host = WIKI_FILES;
        }
        // Deduplicate known mirrors and encoded attachment names without changing the declared fetch URL.
        for (Theme theme : KNOWN) {
            if (theme.url().getHost().equals(host) && theme.url().getPath().equals(path)) {
                return theme.url();
            }
        }
        return url;
    }

    private static void addMissing(URI key, Map<URI, Theme> themes) {
        for (Theme required : PREREQUISITES.getOrDefault(key, List.of())) {
            if (themes.putIfAbsent(required.url(), required) == null) {
                addMissing(required.url(), themes);
            }
        }
    }

    private static void append(URI key, Map<URI, Theme> themes, Map<URI, URI> ordered) {
        if (ordered.containsKey(key)) {
            return;
        }
        // Keep priority order for independent styles; dependencies must still precede their consumers.
        for (Theme required : PREREQUISITES.getOrDefault(key, List.of())) {
            append(required.url(), themes, ordered);
        }
        ordered.put(key, themes.get(key).url());
    }

    private static List<Theme> declared(Document source, URI referer) {
        List<Theme> themes = new ArrayList<>();
        for (Element frame : source.select("iframe[src]")) {
            URI url = WikiAssetCache.resolve(referer, frame.attr("src").replace("{", "%7B").replace("}", "%7D"));
            if (url == null || !"interwiki.scpwiki.com".equalsIgnoreCase(url.getHost())
                    || !"/styleFrame.html".equals(url.getPath())) {
                continue;
            }
            frame.remove();
            Map<String, String> params = parameters(url.getRawQuery());
            int priority = 0;
            try {
                priority = Integer.parseInt(params.get("priority"));
            } catch (NumberFormatException ignored) {
                // The default theme priority is 0.
            }
            for (String field : List.of("theme", "css")) {
                String value = params.getOrDefault(field, "");
                if (!value.startsWith("/") && !value.startsWith("https://") && !value.startsWith("http://")) {
                    continue;
                }
                URI css = WikiAssetCache.approved(WikiAssetCache.resolve(referer, value), Kind.STYLE);
                if (css != null) {
                    themes.add(new Theme(priority, css));
                }
            }
        }
        return themes;
    }

    private static Map<String, String> parameters(String query) {
        Map<String, String> result = new LinkedHashMap<>();
        if (query != null) {
            for (String part : query.split("&")) {
                int equals = part.indexOf('=');
                if (equals > 0) {
                    try {
                        result.put(part.substring(0, equals), URLDecoder.decode(part.substring(equals + 1), "UTF-8"));
                    } catch (IllegalArgumentException ignored) {
                        // Malformed parameter.
                    } catch (UnsupportedEncodingException impossible) {
                        throw new AssertionError(impossible);
                    }
                }
            }
        }
        return result;
    }
}
