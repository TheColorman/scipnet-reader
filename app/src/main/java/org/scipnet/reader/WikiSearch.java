package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Metadata-only search. No article bodies are requested or retained by this index. */
final class WikiSearch {
    private static final Pattern NUMBER = Pattern.compile("(?:scp[ -]*)?0*([0-9]{1,6})", Pattern.CASE_INSENSITIVE);
    private static final Pattern SERIES = Pattern.compile("scp-series(?:-[0-9]+)?|lost-scp-series");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");

    record Entry(String slug, String title, String author, String searchTitle, String searchText) {
        Entry(String slug, String title, String author) {
            this(slug, title, author, normalize(title),
                    normalize(slug + " " + title + " " + author));
        }

        String label() {
            return slug.startsWith("scp-") && !normalize(title).startsWith(normalize(slug))
                    ? slug.toUpperCase(Locale.ROOT) + " — " + title : title;
        }
    }

    static boolean isSeries(String slug) {
        return SERIES.matcher(slug).matches();
    }

    /** Series listing text supplies descriptive titles missing from the item metadata feed. */
    static Map<String, String> seriesTitles(String html) {
        Map<String, String> titles = new LinkedHashMap<>();
        for (Element link : Jsoup.parseBodyFragment(html).select("li a[href]")) {
            String href = link.attr("href");
            String slug = href.replaceFirst("^https?://(?:scp-wiki\\.wikidot\\.com|www\\.scp-wiki\\.net)/", "")
                    .replaceFirst("^/", "");
            if (!slug.matches("scp-[0-9]{3,6}(?:-[a-z0-9-]+)?")) {
                continue;
            }
            Element item = link.closest("li");
            String text = item.text();
            String name = link.text();
            int position = text.indexOf(name);
            if (position < 0) {
                continue;
            }
            String title = text.substring(position + name.length()).replaceFirst("^\\s*[-–—:]\\s*", "").trim();
            if (!title.isEmpty() && title.length() <= 500 && !title.equalsIgnoreCase("[ACCESS DENIED]")) {
                titles.put(slug, title);
            }
        }
        return titles;
    }

    static List<Entry> find(List<Entry> entries, String query, int limit) throws InterruptedException {
        String normalized = normalize(query);
        if (normalized.isEmpty()) {
            return List.of();
        }
        Matcher number = NUMBER.matcher(query.trim());
        String target = number.matches() ? "scp-" + String.format(Locale.ROOT, "%03d",
                Integer.parseInt(number.group(1))) : null;
        String[] words = normalized.split(" ");
        List<Match> matches = new ArrayList<>();
        for (Entry entry : entries) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Search cancelled");
            }
            String title = entry.searchTitle();
            String searchable = entry.searchText();
            boolean all = true;
            for (String word : words) {
                if (!searchable.contains(word)) {
                    all = false;
                    break;
                }
            }
            boolean exactNumber = entry.slug().equals(target);
            if (all || exactNumber) {
                int rank = exactNumber ? 0 : title.equals(normalized) ? 1 : title.contains(normalized) ? 2 : 3;
                matches.add(new Match(entry, rank));
            }
        }
        matches.sort(Comparator.comparingInt(Match::rank).thenComparing(match -> match.entry().slug()));
        List<Entry> result = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, matches.size()); i++) {
            result.add(matches.get(i).entry());
        }
        return Collections.unmodifiableList(result);
    }

    private record Match(Entry entry, int rank) {}

    private static String normalize(String value) {
        return SEPARATORS.matcher(MARKS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD))
                .replaceAll("").toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }
}
