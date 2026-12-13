package org.scipnet.reader;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ArticleLoadPolicyTest {
    @Test
    public void cachedCopiesOnlyRefreshInBackgroundWhenOnlineAndNeeded() {
        var snapshot = new WikiRepository.Page("example", "", "", "", "old", false, false);
        var canonical = new WikiRepository.Page("example", "", "", "", "new", false, true);
        assertTrue(ArticleActivity.refreshCachedInBackground(snapshot, true));
        assertFalse(ArticleActivity.refreshCachedInBackground(snapshot, false));
        assertFalse(ArticleActivity.refreshCachedInBackground(canonical, true));
    }

    @Test
    public void unresolvedSnapshotsCannotRecordProgressOrReplaceActiveReader() {
        var snapshot = new WikiRepository.Page("example", "", "", "", "old", false, false);
        var canonical = new WikiRepository.Page("example", "", "", "", "new", false, true);
        assertFalse(ArticleActivity.isReadingContentResolved(snapshot, true));
        assertTrue(ArticleActivity.isReadingContentResolved(snapshot, false));
        assertTrue(ArticleActivity.isReadingContentResolved(canonical, true));
        assertTrue(ArticleActivity.mayReplaceCached(false, false));
        assertFalse(ArticleActivity.mayReplaceCached(false, true));
        assertFalse(ArticleActivity.mayReplaceCached(true, false));
    }
}
