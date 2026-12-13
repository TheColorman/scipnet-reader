package org.scipnet.reader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/** Reconciles interrupted workers without allowing one damaged file to block the queue. */
final class DownloadRecovery {
    interface Reader {
        DownloadQueue.Saved read(String slug) throws IOException;
    }

    record Results(List<DownloadQueue.Saved> saved, List<String> unreadable) {}

    static Results collect(List<String> slugs, Reader reader, BiConsumer<String, Exception> report) {
        List<DownloadQueue.Saved> saved = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        for (String slug : slugs) {
            try {
                DownloadQueue.Saved item = reader.read(slug);
                if (item != null) {
                    saved.add(item);
                }
            } catch (IOException | RuntimeException exception) {
                report.accept(slug, exception);
                unreadable.add(slug);
            }
        }
        return new Results(saved, unreadable);
    }
}
