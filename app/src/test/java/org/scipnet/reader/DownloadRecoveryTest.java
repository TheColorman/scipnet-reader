package org.scipnet.reader;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class DownloadRecoveryTest {
    @Test
    public void damagedFileDoesNotPreventOtherWorkersFromBeingReconciled() {
        List<String> logged = new ArrayList<>();
        DownloadRecovery.Results results = DownloadRecovery.collect(
                List.of("damaged", "missing", "valid", "bad-format"),
                slug -> switch (slug) {
                    case "damaged" -> throw new IOException("unreadable");
                    case "bad-format" -> throw new IllegalStateException("malformed");
                    case "missing" -> null;
                    default -> new DownloadQueue.Saved(slug, "Valid", 42);
                },
                (slug, error) -> logged.add(slug));

        assertEquals(List.of(new DownloadQueue.Saved("valid", "Valid", 42)), results.saved());
        assertEquals(List.of("damaged", "bad-format"), results.unreadable());
        assertEquals(results.unreadable(), logged);
    }
}
