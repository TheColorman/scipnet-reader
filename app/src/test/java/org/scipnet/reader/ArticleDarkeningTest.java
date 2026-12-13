package org.scipnet.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ArticleDarkeningTest {
    @Test
    public void darkeningRequiresEveryCondition() {
        assertTrue(ArticleDarkening.allowed(true, true, false, true));
        assertFalse(ArticleDarkening.allowed(false, true, false, true));
        assertFalse(ArticleDarkening.allowed(true, false, false, true));
        assertFalse(ArticleDarkening.allowed(true, true, true, true));
        assertFalse(ArticleDarkening.allowed(true, true, false, false));
    }
}
