package org.scipnet.reader;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class DeletionBackoffTest {
    @Test
    public void failuresBackOffIndependentlyAndSuccessResetsTheDelay() {
        DeletionBackoff backoff = new DeletionBackoff();
        assertEquals(5000, backoff.failed("one", 100));
        assertEquals(5000, backoff.remaining("one", 100));
        assertEquals(0, backoff.remaining("two", 100));
        assertEquals(0, backoff.remaining("one", 5100));
        assertEquals(10000, backoff.failed("one", 5100));
        assertEquals(5000, backoff.failed("two", 5100));
        for (int i = 0; i < 10; i++) {
            backoff.failed("one", 20000);
        }
        assertEquals(300000, backoff.remaining("one", 20000));
        backoff.completed("one");
        assertEquals(0, backoff.remaining("one", 20000));
        assertEquals(5000, backoff.failed("one", 20000));
    }
}
