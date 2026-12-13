package org.scipnet.reader;

import android.test.InstrumentationTestCase;
import android.view.View;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ArticleDarkeningWebViewTest extends InstrumentationTestCase {
    public void testLightAndAlreadyDarkBackgrounds() throws Exception {
        assertEquals("true", sample("body { background: white } #page-content { background: transparent }"));
        assertEquals("false", sample("body { background: white } #page-content { background: #111 }"));
        assertEquals("false", sample("body { background: #151515 }"));
    }

    public void testVisibleContentOverridesObscuredShell() throws Exception {
        assertEquals("true", sample("html { background: black } body { background: white }"));
        assertEquals("true", sample("body { background: black } #page-content { background: white }"));
        assertEquals("false", sample("html { background: white } body { background: #111 }"));
    }

    public void testDominantWrappersAndSmallPanels() throws Exception {
        String base = "body {background:white} #page-content {height:300px} ";
        assertEquals("false", sample(base + ".wrapper {height:100%; background:#111}",
                "<div class='wrapper'>Article</div>"));
        assertEquals("true", sample(base + ".wrapper {height:100%; background:white} "
                + "#page-content {background:#111}", "<div class='wrapper'>Article</div>"));
        assertEquals("true", sample(base + ".panel {height:30px; background:#111}",
                "<div class='panel'>Small dark panel</div>Article"));
        assertEquals("true", sample(base + ".wrapper {height:100%; background:#111; display:none}",
                "<div class='wrapper'>Hidden</div>Article"));
    }

    private String sample(String css) throws Exception {
        return sample(css, "Article");
    }

    private String sample(String css, String article) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<WebView> view = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            WebView web = new WebView(getInstrumentation().getTargetContext());
            view.set(web);
            int width = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY);
            int height = View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY);
            web.measure(width, height);
            web.layout(0, 0, 800, 1200);
            web.getSettings().setJavaScriptEnabled(true);
            web.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView webView, String url) {
                    String sample = "[" + ArticleDarkening.LIGHT_PAGE + ", window.innerWidth,"
                            + " window.innerHeight, document.getElementById('page-content')"
                            + ".getBoundingClientRect().width, document.getElementById('page-content')"
                            + ".getBoundingClientRect().height, (() => { const w = document.querySelector('.wrapper');"
                            + " if (!w || getComputedStyle(w).display === 'none') return true;"
                            + " const b = w.getBoundingClientRect(); return b.width > 0 && b.height > 0; })()]";
                    webView.evaluateJavascript(sample, value -> {
                        result.set(value);
                        finished.countDown();
                    });
                }
            });
            web.loadDataWithBaseURL(null, "<style>" + css
                    + "</style><main id='main-content'><div id='page-content'>" + article + "</div></main>",
                    "text/html", "UTF-8", null);
        });
        try {
            assertTrue("WebView did not finish", finished.await(10, TimeUnit.SECONDS));
            JSONArray values = new JSONArray(result.get());
            assertTrue("WebView viewport has no width", values.getDouble(1) > 0);
            assertTrue("WebView viewport has no height", values.getDouble(2) > 0);
            assertTrue("Article has no layout width", values.getDouble(3) > 0);
            assertTrue("Article has no layout height", values.getDouble(4) > 0);
            assertTrue("Visible wrapper has no layout area", values.getBoolean(5));
            return Boolean.toString(values.getBoolean(0));
        } finally {
            getInstrumentation().runOnMainSync(() -> view.get().destroy());
        }
    }
}
