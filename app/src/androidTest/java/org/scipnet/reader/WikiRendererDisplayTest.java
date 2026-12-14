package org.scipnet.reader;

import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class WikiRendererDisplayTest extends ActivityInstrumentationTestCase2<ArticleActivity> {
    public WikiRendererDisplayTest() {
        super(ArticleActivity.class);
    }

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        setActivityIntent(ArticleActivity.intent(getInstrumentation().getTargetContext(), "scp-173", "SCP-173"));
    }

    public void testLatestDocumentIsLaidOutBeforeDisplayCallback() throws Throwable {
        ArticleActivity activity = getActivity();
        CountDownLatch displayed = new CountDownLatch(1);
        AtomicInteger stale = new AtomicInteger();
        AtomicReference<WikiRenderer> renderer = new AtomicReference<>();
        runTestOnUiThread(() -> {
            WebView view = new WebView(activity);
            ((ViewGroup) activity.findViewById(android.R.id.content)).addView(view,
                    new ViewGroup.LayoutParams(600, 800));
            WikiRenderer instance = new WikiRenderer(activity, view, new WikiRenderer.Navigation() {
                public void openArticle(String slug, String fragment) {}
                public void openExternal(String url) {}
                public void openImage(String url, String referer) {}
                public void openFootnote(String path) {}
            });
            renderer.set(instance);
            instance.show("first", "https://scp-wiki.wikidot.com/first", "<p>First</p>",
                    null, 0, warning -> stale.incrementAndGet(), result -> stale.incrementAndGet());
            instance.show("second", "https://scp-wiki.wikidot.com/second",
                    "<div style='height:4000px'>Second</div>",
                    null, 300, warning -> {}, result -> {
                        assertEquals(WikiRenderer.DisplayResult.READY, result);
                        assertEquals(View.VISIBLE, view.getVisibility());
                        assertTrue(view.getWidth() > 0 && view.getHeight() > 0);
                        assertEquals(300, view.getScrollY());
                        displayed.countDown();
                    });
        });
        try {
            assertTrue("Visual readiness timed out", displayed.await(20, TimeUnit.SECONDS));
            assertEquals(0, stale.get());
        } finally {
            runTestOnUiThread(() -> renderer.get().close());
        }
    }

    public void testFallbackRevealsWithoutStoppingPendingResource() throws Throwable {
        checkFallbackScroll(false);
    }

    public void testFallbackDoesNotOverrideReaderInteraction() throws Throwable {
        checkFallbackScroll(true);
    }

    public void testUnsizedWikiEmbedsRemainVisibleWithoutFrameScripts() throws Throwable {
        ArticleActivity activity = getActivity();
        CountDownLatch checked = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<WikiRenderer> renderer = new AtomicReference<>();
        runTestOnUiThread(() -> {
            WebView view = new WebView(activity);
            ((ViewGroup) activity.findViewById(android.R.id.content)).addView(view,
                    new ViewGroup.LayoutParams(600, 800));
            WikiRenderer instance = new WikiRenderer(activity, view, new WikiRenderer.Navigation() {
                public void openArticle(String slug, String fragment) {}
                public void openExternal(String url) {}
                public void openImage(String url, String referer) {}
                public void openFootnote(String path) {}
            });
            renderer.set(instance);
            instance.onResume();
            instance.show("example", "https://scpwiki.com/example", """
                    <style>.html-block-iframe { height: 0; }</style>
                    <iframe class="html-block-iframe" src="/example/html/abc-123"></iframe>
                    <iframe class="html-block-iframe" style="height:0" src="/example/html/def-456"></iframe>
                    """, null, 0, warning -> {}, displayed -> {
                if (displayed != WikiRenderer.DisplayResult.READY) {
                    result.set(displayed.toString());
                    checked.countDown();
                    return;
                }
                view.evaluateJavascript("""
                        (() => {
                          const frames = document.querySelectorAll('iframe.html-block-iframe');
                          return frames.length === 2
                            && frames[0].getBoundingClientRect().height >= 100
                            && frames[1].getBoundingClientRect().height === 0;
                        })()
                        """, value -> {
                    result.set(value);
                    checked.countDown();
                });
            });
        });
        try {
            assertTrue("Embed layout check timed out", checked.await(35, TimeUnit.SECONDS));
            assertEquals("true", result.get());
        } finally {
            runTestOnUiThread(() -> renderer.get().close());
        }
    }

    private void checkFallbackScroll(boolean interacted) throws Throwable {
        ArticleActivity activity = getActivity();
        CountDownLatch imageRequested = new CountDownLatch(1);
        CountDownLatch releaseImage = new CountDownLatch(1);
        CountDownLatch displayed = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        CountDownLatch lateFrame = new CountDownLatch(1);
        AtomicReference<WikiRenderer> renderer = new AtomicReference<>();
        AtomicReference<WebView> web = new AtomicReference<>();
        AtomicReference<WikiRenderer.DisplayResult> result = new AtomicReference<>();
        runTestOnUiThread(() -> {
            WebView view = new WebView(activity);
            web.set(view);
            ((ViewGroup) activity.findViewById(android.R.id.content)).addView(view,
                    new ViewGroup.LayoutParams(600, 800));
            WikiRenderer instance = new WikiRenderer(activity, view, new WikiRenderer.Navigation() {
                public void openArticle(String slug, String fragment) {}
                public void openExternal(String url) {}
                public void openImage(String url, String referer) {}
                public void openFootnote(String path) {}
            });
            renderer.set(instance);
            view.setOnScrollChangeListener((v, x, y, oldX, oldY) -> instance.onReaderScroll(y));
            WebViewClient client = view.getWebViewClient();
            view.setWebViewClient(new WebViewClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView webView, WebResourceRequest request) {
                    if (request.getUrl().getPath().startsWith("/style/")) {
                        // Keep this fixture's pre-image height deterministic regardless of network or cache.
                        return new WebResourceResponse("text/css", "UTF-8",
                                new ByteArrayInputStream(new byte[0]));
                    }
                    if (request.getUrl().getPath().startsWith("/image/")) {
                        imageRequested.countDown();
                        try {
                            releaseImage.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        byte[] image = ("<svg xmlns='http://www.w3.org/2000/svg' width='300' height='4000'>"
                                + "<rect width='300' height='4000' fill='black'/></svg>")
                                .getBytes(StandardCharsets.UTF_8);
                        return new WebResourceResponse("image/svg+xml", "UTF-8", new ByteArrayInputStream(image));
                    }
                    return client.shouldInterceptRequest(webView, request);
                }

                @Override
                public void onPageFinished(WebView webView, String url) {
                    client.onPageFinished(webView, url);
                    finished.countDown();
                }
            });
            instance.onResume();
            instance.show("slow", "https://scp-wiki.wikidot.com/slow",
                    "<p>Readable now</p><img src='https://scp-wiki.wikidot.com/local--files/slow/test.png'>",
                    null, 900, warning -> {}, value -> {
                        result.set(value);
                        displayed.countDown();
                    });
        });
        try {
            assertTrue("Image request did not start", imageRequested.await(10, TimeUnit.SECONDS));
            boolean committed = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!committed && System.nanoTime() < deadline) {
                CountDownLatch checked = new CountDownLatch(1);
                AtomicReference<String> value = new AtomicReference<>();
                runTestOnUiThread(() -> web.get().evaluateJavascript(
                        "!!document.getElementById('page-content')", answer -> {
                            value.set(answer);
                            checked.countDown();
                        }));
                assertTrue("DOM check timed out", checked.await(2, TimeUnit.SECONDS));
                committed = "true".equals(value.get());
                if (!committed) Thread.sleep(100);
            }
            assertTrue("Article DOM did not commit while image was pending", committed);
            Field generation = WikiRenderer.class.getDeclaredField("generation");
            generation.setAccessible(true);
            Field timeout = WikiRenderer.class.getDeclaredField("displayTimeout");
            timeout.setAccessible(true);
            Method fallback = WikiRenderer.class.getDeclaredMethod("fallbackDisplay", long.class);
            fallback.setAccessible(true);
            runTestOnUiThread(() -> {
                try {
                    renderer.get().onPause();
                    assertNull(timeout.get(renderer.get()));
                    renderer.get().onResume();
                    assertNotNull(timeout.get(renderer.get()));
                    fallback.invoke(renderer.get(), generation.getLong(renderer.get()));
                } catch (ReflectiveOperationException exception) {
                    throw new AssertionError(exception);
                }
            });
            assertTrue("Fallback did not reveal the document", displayed.await(10, TimeUnit.SECONDS));
            assertEquals(WikiRenderer.DisplayResult.READY, result.get());
            assertEquals("Resource unexpectedly finished before release", 1, finished.getCount());
            runTestOnUiThread(() -> {
                assertTrue("Initial position should be clamped; scrollY=" + web.get().getScrollY()
                        + ", viewHeight=" + web.get().getHeight()
                        + ", contentHeight=" + web.get().getContentHeight(), web.get().getScrollY() < 900);
                assertEquals(900, renderer.get().scrollPositionForSave());
                if (interacted) {
                    renderer.get().onReaderInteraction();
                    assertEquals(web.get().getScrollY(), renderer.get().scrollPositionForSave());
                }
            });
            releaseImage.countDown();
            assertTrue("Loading did not continue after reveal", finished.await(10, TimeUnit.SECONDS));
            runTestOnUiThread(() -> web.get().postVisualStateCallback(17, new WebView.VisualStateCallback() {
                @Override public void onComplete(long id) {
                    lateFrame.countDown();
                }
            }));
            assertTrue("Late frame timed out", lateFrame.await(10, TimeUnit.SECONDS));
            runTestOnUiThread(() -> {
                if (interacted) {
                    assertTrue("Reader interaction was overridden", web.get().getScrollY() < 900);
                } else {
                    assertEquals("Saved position was not restored", 900, web.get().getScrollY());
                }
            });
        } finally {
            releaseImage.countDown();
            runTestOnUiThread(() -> renderer.get().close());
        }
    }

    public void testFallbackReportsMissingMainDocument() throws Throwable {
        ArticleActivity activity = getActivity();
        AtomicReference<WikiRenderer.DisplayResult> result = new AtomicReference<>();
        Field generation = WikiRenderer.class.getDeclaredField("generation");
        generation.setAccessible(true);
        Method fallback = WikiRenderer.class.getDeclaredMethod("fallbackDisplay", long.class);
        fallback.setAccessible(true);
        Field waiting = WikiRenderer.class.getDeclaredField("waitingForLateFinish");
        waiting.setAccessible(true);
        Field latePending = WikiRenderer.class.getDeclaredField("lateFinishPending");
        latePending.setAccessible(true);
        Field page = WikiRenderer.class.getDeclaredField("page");
        page.setAccessible(true);
        runTestOnUiThread(() -> {
            WebView view = new WebView(activity);
            WikiRenderer instance = new WikiRenderer(activity, view, new WikiRenderer.Navigation() {
                public void openArticle(String slug, String fragment) {}
                public void openExternal(String url) {}
                public void openImage(String url, String referer) {}
                public void openFootnote(String path) {}
            });
            try {
                instance.show("missing", "https://scp-wiki.wikidot.com/missing",
                        "<p>Pending</p>", null, 0, warning -> {}, result::set);
                waiting.setBoolean(instance, true);
                latePending.setBoolean(instance, true);
                // The builder's UI callback cannot run until this UI task returns.
                fallback.invoke(instance, generation.getLong(instance));
                assertEquals(WikiRenderer.DisplayResult.NOT_AVAILABLE, result.get());
                assertNull(page.get(instance));
                assertFalse(waiting.getBoolean(instance));
                assertFalse(latePending.getBoolean(instance));
            } catch (ReflectiveOperationException exception) {
                throw new AssertionError(exception);
            } finally {
                instance.close();
            }
        });
    }
}
