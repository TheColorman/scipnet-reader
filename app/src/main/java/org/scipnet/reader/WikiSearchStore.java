package org.scipnet.reader;

import android.content.Context;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Separate compact, atomic cache; raw content is examined only for series listing titles. */
final class WikiSearchStore {
    // Load listings first so descriptive SCP titles become searchable before the larger metadata maps.
    private static final List<String> KINDS = List.of("hubs", "items", "tales", "goi");
    private static final long MAX_AGE = 24 * 60 * 60 * 1000L;
    private static final int MAX_ENTRIES = 100_000;
    private static final Object WRITER = new Object();
    private final Path directory;

    record Snapshot(List<WikiSearch.Entry> entries, int sources, int failures) {}
    private record Source(WikiDataSource.Validators validators, List<WikiSearch.Entry> entries,
                          Map<String, String> titles) {}

    WikiSearchStore(Context context) {
        directory = context.getNoBackupFilesDir().toPath().resolve("search-v1");
    }

    Snapshot cached() {
        return combine(0);
    }

    Snapshot refresh(boolean force, Consumer<Snapshot> progress) throws IOException {
        int failures = 0;
        for (String kind : KINDS) {
            WikiDataSource.checkInterrupted();
            synchronized (WRITER) {
                Source saved = read(kind);
                try {
                    Path file = file(kind);
                    if (!force && saved != null
                            && System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() < MAX_AGE) {
                        continue;
                    }
                    try (WikiDataSource source = WikiDataSource.open(kind + "/index.json",
                            saved == null ? WikiDataSource.Validators.NONE : saved.validators())) {
                        if (source.notModified()) {
                            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                                    System.currentTimeMillis()));
                        } else {
                            Source updated;
                            try (JsonReader reader = source.reader()) {
                                updated = parse(reader, source.validators(), "hubs".equals(kind));
                            }
                            write(kind, updated);
                        }
                    }
                } catch (IOException | IllegalStateException failure) {
                    WikiDataSource.checkInterrupted();
                    failures++;
                }
            }
            progress.accept(combine(failures));
        }
        return combine(failures);
    }

    private Snapshot combine(int failures) {
        Map<String, WikiSearch.Entry> entries = new LinkedHashMap<>();
        Map<String, String> titles = new LinkedHashMap<>();
        int sources = 0;
        for (String kind : KINDS) {
            Source source = read(kind);
            if (source != null) {
                sources++;
                for (WikiSearch.Entry entry : source.entries()) {
                    entries.putIfAbsent(entry.slug(), entry);
                }
                titles.putAll(source.titles());
            }
        }
        for (Map.Entry<String, String> title : titles.entrySet()) {
            WikiSearch.Entry previous = entries.get(title.getKey());
            entries.put(title.getKey(), new WikiSearch.Entry(title.getKey(), title.getValue(),
                    previous == null ? "" : previous.author()));
        }
        return new Snapshot(Collections.unmodifiableList(new ArrayList<>(entries.values())), sources, failures);
    }

    private static Source parse(JsonReader reader, WikiDataSource.Validators validators, boolean hubs)
            throws IOException {
        List<WikiSearch.Entry> entries = new ArrayList<>();
        Map<String, String> titles = new LinkedHashMap<>();
        reader.beginObject();
        int count = 0;
        while (reader.hasNext()) {
            WikiDataSource.checkInterrupted();
            if (++count > MAX_ENTRIES) {
                throw new IOException("Search index is too large");
            }
            String key = reader.nextName().toLowerCase(java.util.Locale.ROOT);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue();
                continue;
            }
            String slug = key;
            String title = null;
            String author = null;
            reader.beginObject();
            while (reader.hasNext()) {
                switch (reader.nextName()) {
                    case "link" -> {
                        String link = string(reader);
                        if (validSlug(link)) {
                            slug = link.toLowerCase(java.util.Locale.ROOT);
                        }
                    }
                    case "title" -> title = string(reader);
                    case "creator", "created_by" -> {
                        String value = string(reader);
                        if (author == null) {
                            author = value;
                        }
                    }
                    case "raw_content" -> {
                        if (hubs && WikiSearch.isSeries(key)) {
                            String html = string(reader);
                            if (html != null && html.length() <= 4 * 1024 * 1024) {
                                titles.putAll(WikiSearch.seriesTitles(html));
                            }
                        } else {
                            reader.skipValue();
                        }
                    }
                    default -> reader.skipValue();
                }
            }
            reader.endObject();
            if (validSlug(slug)) {
                entries.add(new WikiSearch.Entry(slug, title == null || title.trim().isEmpty() ? key : title,
                        author == null ? "" : author));
            }
        }
        reader.endObject();
        if (reader.peek() != JsonToken.END_DOCUMENT || entries.isEmpty()) {
            throw new IOException("Invalid search index");
        }
        return new Source(validators, entries, titles);
    }

    private Path file(String kind) {
        return directory.resolve(kind + ".json");
    }

    private Source read(String kind) {
        Path file = file(kind);
        try {
            if (Files.size(file) > 32L * 1024 * 1024) {
                return null;
            }
            try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(file),
                    StandardCharsets.UTF_8))) {
                reader.beginArray();
                WikiDataSource.Validators validators = new WikiDataSource.Validators(string(reader), string(reader));
                List<WikiSearch.Entry> entries = new ArrayList<>();
                reader.beginArray();
                while (reader.hasNext()) {
                    if (entries.size() >= MAX_ENTRIES) {
                        return null;
                    }
                    reader.beginArray();
                    String slug = reader.nextString();
                    String title = reader.nextString();
                    String author = reader.nextString();
                    reader.endArray();
                    if (!validSlug(slug)) {
                        return null;
                    }
                    entries.add(new WikiSearch.Entry(slug, title, author));
                }
                reader.endArray();
                Map<String, String> titles = new LinkedHashMap<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    String slug = reader.nextName();
                    String title = reader.nextString();
                    if (!validSlug(slug) || titles.size() >= MAX_ENTRIES || title.length() > 500) {
                        return null;
                    }
                    titles.put(slug, title);
                }
                reader.endObject();
                reader.endArray();
                if (reader.peek() != JsonToken.END_DOCUMENT || entries.isEmpty()) {
                    return null;
                }
                return new Source(validators, entries, titles);
            }
        } catch (IOException | IllegalStateException e) {
            return null;
        }
    }

    private void write(String kind, Source source) throws IOException {
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, kind, ".tmp");
        try {
            try (JsonWriter writer = new JsonWriter(new OutputStreamWriter(Files.newOutputStream(temporary),
                    StandardCharsets.UTF_8))) {
                writer.beginArray().value(source.validators().etag()).value(source.validators().lastModified());
                writer.beginArray();
                for (WikiSearch.Entry entry : source.entries()) {
                    writer.beginArray().value(entry.slug()).value(entry.title()).value(entry.author()).endArray();
                }
                writer.endArray().beginObject();
                for (Map.Entry<String, String> title : source.titles().entrySet()) {
                    writer.name(title.getKey()).value(title.getValue());
                }
                writer.endObject().endArray();
            }
            WikiDataSource.checkInterrupted();
            Files.move(temporary, file(kind), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean validSlug(String value) {
        return value != null && value.length() <= 200
                && value.matches("(?i)[a-z0-9][a-z0-9_-]*(?::[a-z0-9][a-z0-9_-]*)?");
    }

    private static String string(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.STRING) {
            String value = reader.nextString();
            return value.trim().isEmpty() ? null : value;
        }
        reader.skipValue();
        return null;
    }
}
