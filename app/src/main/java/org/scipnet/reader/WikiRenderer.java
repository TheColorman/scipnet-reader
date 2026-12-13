package org.scipnet.reader;

import android.content.Context;
import android.content.res.Configuration;
import android.util.TypedValue;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import static org.scipnet.reader.WikiAssetCache.Kind;

final class WikiRenderer {
    record Image(File file, String mime) {}
    enum ReadingPosition { HIDDEN, READING, END }
    enum DisplayResult { READY, NOT_AVAILABLE, RENDER_FAILED }

    interface Navigation {
        void openArticle(String slug, String fragment);
        void openExternal(String url);
        void openImage(String url, String referer);
        void openFootnote(String path);
    }

    private static final Map<String, String> RESPONSE_HEADERS = Map.of(
            "Cache-Control", "no-store",
            "X-Content-Type-Options", "nosniff",
            "Referrer-Policy", "no-referrer",
            "X-DNS-Prefetch-Control", "off",
            "Access-Control-Allow-Origin", "*",
            "Permissions-Policy", "camera=(), microphone=(), geolocation=(), display-capture=(), payment=(), usb=()");
    private static final long DISPLAY_TIMEOUT_MS = 15000;
    private static final Map<String, String> BUNDLED_ASSETS = Map.of(
            "/static/fallback.css", "text/css",
            "/static/layout.css", "text/css",
            "/static/footnote.css", "text/css",
            "/static/compat.js", "text/javascript");
    // Measure the article itself, not the artificial Wiki shell or the warning screen.
    // Use the visual viewport so a pinched-in reader has to see the actual bottom.
    private static final String READING_POSITION = """
            (() => {
                if (document.readyState !== 'complete') return 0;
                const content = document.getElementById('page-content');
                const article = content?.querySelector(':scope > [data-scipnet-gated]') ?? content;
                if (!article || article.hasAttribute('data-scipnet-hidden')) return 0;
                const box = article.getBoundingClientRect();
                if (!box.height || getComputedStyle(article).visibility !== 'visible') return 0;
                const viewport = window.visualViewport;
                const bottom = viewport ? viewport.offsetTop + viewport.height : window.innerHeight;
                return bottom > 0 && box.bottom <= bottom + 2 ? 2 : 1;
            })()
            """;

    private final Context context;
    private final WikiAssetCache cache;
    private final WebView view;
    private final Navigation navigation;
    private final ExecutorService builder = Executors.newSingleThreadExecutor();
    private volatile WikiDocument page;
    private Future<?> pending;
    private long generation;
    private int restoreScrollY;
    private Consumer<Boolean> onArticleReady;
    private Consumer<DisplayResult> onDisplayReady;
    private Runnable displayTimeout;
    private boolean finishingDisplay;
    private boolean waitingForLateFinish;
    private int stylesheetWaits;
    private boolean lateFinishPending;
    private int pendingLateScrollY;
    private int scrollAtReveal;
    private boolean resumed;
    private boolean closed;
    private boolean originalColors;
    private boolean lightPage;
    private final boolean supportsDarkening;

    @SuppressWarnings("deprecation")  // Keep the legacy file-origin settings explicitly disabled.
    WikiRenderer(Context context, WebView view, Navigation navigation) {
        this.context = context.getApplicationContext();
        this.cache = new WikiAssetCache(this.context);
        this.view = view;
        this.navigation = navigation;
        WebSettings settings = view.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Chromium WebView still accepts intercepted HTTPS responses in this mode.
        // Do not return null from interception: nothing should fall back to Chromium's cache/network.
        settings.setBlockNetworkLoads(true);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setGeolocationEnabled(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        supportsDarkening = WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING);
        view.setForceDarkAllowed(false);
        applyArticleDarkening();
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false);
        view.setWebViewClient(new Client());
    }

    void show(String slug, String pageUrl, String rawHtml, String fragment, int scrollY,
              Consumer<Boolean> ready, Consumer<DisplayResult> displayed) {
        if (closed) {
            return;
        }
        long requested = ++generation;
        // Invalidate the previous document before its queued WebView callbacks can run.
        page = null;
        onArticleReady = null;
        view.stopLoading();
        cancelDisplayTimeout();
        onDisplayReady = displayed;
        finishingDisplay = false;
        waitingForLateFinish = false;
        stylesheetWaits = 0;
        lateFinishPending = false;
        pendingLateScrollY = 0;
        startDisplayTimeout(requested);
        if (pending != null) {
            pending.cancel(true);
        }
        pending = builder.submit(() -> {
            WikiDocument prepared;
            boolean formatted = true;
            try {
                prepared = new WikiDocument(slug, pageUrl, rawHtml, scrollY);
            } catch (RuntimeException malformed) {
                prepared = new WikiDocument(slug, pageUrl,
                        "<p>This article could not be formatted in the reader.</p>", 0);
                formatted = false;
            }
            WikiDocument document = prepared;
            Consumer<Boolean> notifyReady = formatted ? ready : null;
            if (!Thread.currentThread().isInterrupted()) {
                view.post(() -> {
                    if (!closed && requested == generation) {
                        view.stopLoading();
                        lightPage = false;
                        applyArticleDarkening();
                        page = document;
                        onArticleReady = notifyReady;
                        restoreScrollY = document.hasArticleWarning ? 0 : scrollY;
                        boolean followFragment = fragment != null
                                && (scrollY < 0 || (scrollY == 0 && document.hasArticleWarning));
                        view.loadUrl(followFragment ? document.page + "#" + fragment : document.page);
                    }
                });
            }
        });
    }

    void onResume() {
        resumed = true;
        if (onDisplayReady != null) {
            startDisplayTimeout(generation);
        }
    }

    void onPause() {
        resumed = false;
        cancelDisplayTimeout();
    }

    private void startDisplayTimeout(long requested) {
        cancelDisplayTimeout();
        if (resumed) {
            displayTimeout = () -> {
                if (finishingDisplay) {
                    // The WebView did not answer classification or visual-state requests.
                    failDisplay(requested, DisplayResult.RENDER_FAILED);
                } else {
                    fallbackDisplay(requested);
                }
            };
            view.postDelayed(displayTimeout, DISPLAY_TIMEOUT_MS);
        }
    }

    private void fallbackDisplay(long requested) {
        if (closed || requested != generation || onDisplayReady == null || finishingDisplay) {
            return;
        }
        WikiDocument document = page;
        if (document == null) {
            failDisplay(requested, DisplayResult.NOT_AVAILABLE);
            return;
        }
        finishingDisplay = true;
        waitingForLateFinish = true;
        startDisplayTimeout(requested);
        // Check the actual committed DOM, not WebView.getUrl(), which can already
        // name a navigation whose previous document is still displayed.
        String sample = "(() => { if (location.origin !== '" + document.origin
                + "' || !document.getElementById('page-content')) return 0; "
                + "if ([...document.querySelectorAll('link[rel~=stylesheet]')]"
                + ".some(link => !link.disabled && !link.sheet)) return 3; return "
                + (supportsDarkening ? "(" + ArticleDarkening.LIGHT_PAGE + ") ? 2 : 1" : "1")
                + "; })()";
        view.evaluateJavascript(sample, result -> {
            if (closed || requested != generation || page != document || onDisplayReady == null) {
                return;
            }
            if ("3".equals(result)) {
                // A late stylesheet can change the background after classification.
                // Keep the cover until it finishes (successfully or otherwise).
                finishingDisplay = false;
                waitingForLateFinish = false;
                if (lateFinishPending) {
                    lateFinishPending = false;
                    view.getWebViewClient().onPageFinished(view, document.page);
                } else if (++stylesheetWaits >= 2) {
                    failDisplay(requested, DisplayResult.RENDER_FAILED);
                } else {
                    startDisplayTimeout(requested);
                }
                return;
            }
            if (!"1".equals(result) && !"2".equals(result)) {
                failDisplay(requested, "0".equals(result)
                        ? DisplayResult.NOT_AVAILABLE : DisplayResult.RENDER_FAILED);
                return;
            }
            lightPage = "2".equals(result);
            applyArticleDarkening();
            finishDisplay(view, document, requested);
        });
    }

    private void cancelDisplayTimeout() {
        if (displayTimeout != null) {
            view.removeCallbacks(displayTimeout);
            displayTimeout = null;
        }
    }

    private void failDisplay(long requested, DisplayResult result) {
        if (closed || requested != generation || onDisplayReady == null) {
            return;
        }
        Consumer<DisplayResult> callback = onDisplayReady;
        onDisplayReady = null;
        onArticleReady = null;
        ++generation;
        page = null;
        finishingDisplay = false;
        waitingForLateFinish = false;
        lateFinishPending = false;
        pendingLateScrollY = 0;
        restoreScrollY = 0;
        if (pending != null) {
            pending.cancel(true);
        }
        cancelDisplayTimeout();
        if (result == DisplayResult.NOT_AVAILABLE) {
            view.stopLoading();
        }
        callback.accept(result);
    }

    private void finishDisplay(WebView webView, WikiDocument document, long requested) {
        if (closed || requested != generation || page != document || onDisplayReady == null) {
            return;
        }
        int scrollY = restoreScrollY;
        restoreScrollY = 0;
        webView.postVisualStateCallback(requested, new WebView.VisualStateCallback() {
            @Override
            public void onComplete(long id) {
                if (closed || id != generation || page != document || onDisplayReady == null) {
                    return;
                }
                if (scrollY > 0) {
                    webView.scrollTo(0, Math.min(scrollY, maxScrollY(webView)));
                    // The first barrier precedes the scroll; wait for its tiles too.
                    webView.postVisualStateCallback(id, new WebView.VisualStateCallback() {
                        @Override
                        public void onComplete(long scrollId) {
                            completeDisplay(document, scrollId, scrollY);
                        }
                    });
                } else {
                    completeDisplay(document, id, scrollY);
                }
            }
        });
    }

    @SuppressWarnings("deprecation")
    private static int maxScrollY(WebView webView) {
        return Math.max(0, Math.round(webView.getContentHeight() * webView.getScale())
                - webView.getHeight());
    }

    private void completeDisplay(WikiDocument document, long requested, int scrollY) {
        if (closed || requested != generation || page != document || onDisplayReady == null) {
            return;
        }
        Consumer<Boolean> ready = onArticleReady;
        onArticleReady = null;
        Consumer<DisplayResult> displayed = onDisplayReady;
        onDisplayReady = null;
        cancelDisplayTimeout();
        scrollAtReveal = view.getScrollY();
        pendingLateScrollY = waitingForLateFinish && scrollY > scrollAtReveal ? scrollY : 0;
        if (ready != null) {
            ready.accept(document.hasArticleWarning);
        }
        displayed.accept(DisplayResult.READY);
        if (lateFinishPending && !closed && requested == generation && page == document) {
            lateFinishPending = false;
            waitingForLateFinish = false;
            finishLateLoad(document, requested);
        }
    }

    void onReaderInteraction() {
        pendingLateScrollY = 0;
    }

    void onReaderScroll(int scrollY) {
        if (pendingLateScrollY > 0 && scrollY != scrollAtReveal) {
            pendingLateScrollY = 0;
        }
    }

    int scrollPositionForSave() {
        return pendingLateScrollY > 0 ? pendingLateScrollY : view.getScrollY();
    }

    private void finishLateLoad(WikiDocument document, long requested) {
        // A late stylesheet can change the background after the bounded reveal;
        // reclassify immediately, though it may already have painted one frame.
        reclassify(document, requested);
        if (pendingLateScrollY > 0) {
            view.postVisualStateCallback(requested, new WebView.VisualStateCallback() {
                @Override
                public void onComplete(long id) {
                    if (!closed && id == generation && page == document && pendingLateScrollY > 0
                            && view.getScrollY() == scrollAtReveal) {
                        int target = pendingLateScrollY;
                        pendingLateScrollY = 0;
                        view.scrollTo(0, target);
                    }
                }
            });
        }
    }

    private void reclassify(WikiDocument document, long requested) {
        if (supportsDarkening) {
            view.evaluateJavascript(ArticleDarkening.LIGHT_PAGE, result -> {
                if (!closed && requested == generation && page == document
                        && ("true".equals(result) || "false".equals(result))) {
                    lightPage = "true".equals(result);
                    applyArticleDarkening();
                }
            });
        }
    }

    void checkReadingPosition(Consumer<ReadingPosition> callback) {
        // Query the current document only. No native interface is exposed to Wiki scripts.
        long requested = generation;
        view.evaluateJavascript(READING_POSITION, result -> {
            if (!closed && requested == generation) {
                callback.accept("2".equals(result) ? ReadingPosition.END
                        : "1".equals(result) ? ReadingPosition.READING : ReadingPosition.HIDDEN);
            }
        });
    }

    void setTextZoom(int percent) {
        view.getSettings().setTextZoom(percent);
    }

    @SuppressWarnings("deprecation")
    void showFootnote(WebView note, String path, int textZoom, int scrollY) {
        WikiDocument document = page;
        if (document == null || document.footnote(path) == null) {
            return;
        }
        WebSettings settings = note.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBlockNetworkLoads(true);
        settings.setJavaScriptEnabled(false);
        settings.setDomStorageEnabled(false);
        settings.setGeolocationEnabled(false);
        settings.setTextZoom(textZoom);
        CookieManager.getInstance().setAcceptThirdPartyCookies(note, false);
        note.setWebViewClient(new Client(path, scrollY));
        note.loadUrl(document.origin + path);
    }

    String footnoteId(String path) {
        WikiDocument document = page;
        return document == null ? null : document.footnoteId(path);
    }

    String footnotePath(String id) {
        WikiDocument document = page;
        return document == null ? null : document.footnotePath(id);
    }

    void setOriginalColors(boolean originalColors) {
        this.originalColors = originalColors;
        applyArticleDarkening();
    }

    private void applyArticleDarkening() {
        if (supportsDarkening) {
            boolean dark = (view.getContext().getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            TypedValue lightTheme = new TypedValue();
            dark &= view.getContext().getTheme().resolveAttribute(
                    android.R.attr.isLightTheme, lightTheme, true) && lightTheme.data == 0;
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.getSettings(),
                    ArticleDarkening.allowed(true, dark, originalColors, lightPage));
        }
    }

    void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelDisplayTimeout();
        onDisplayReady = null;
        onArticleReady = null;
        page = null;
        if (pending != null) {
            pending.cancel(true);
        }
        builder.shutdownNow();
        view.stopLoading();
        if (view.getParent() instanceof ViewGroup parent) {
            parent.removeView(view);
        }
        view.destroy();
    }

    /** Blocking: use from a background thread. The file is owned by the shared asset cache. */
    static Image loadImage(Context context, String url, String referer) throws IOException {
        URI source = WikiAssetCache.resolve(null, referer);
        URI image = WikiAssetCache.resolve(source, url);
        WikiAssetCache.Asset asset = new WikiAssetCache(context).load(image, Kind.IMAGE, source);
        return new Image(asset.file(), asset.mime());
    }

    private final class Client extends WebViewClient {
        private final String notePath;
        private int noteScrollY;

        Client() {
            this(null, 0);
        }

        Client(String notePath, int noteScrollY) {
            this.notePath = notePath;
            this.noteScrollY = noteScrollY;
        }

        @Override
        public void onPageFinished(WebView webView, String url) {
            WikiDocument document = page;
            if (notePath != null) {
                if (document != null && url.equals(document.origin + notePath) && noteScrollY > 0) {
                    int scrollY = noteScrollY;
                    noteScrollY = 0;
                    webView.postVisualStateCallback(generation, new WebView.VisualStateCallback() {
                        @Override
                        public void onComplete(long id) {
                            if (!closed && id == generation && page == document && webView.isAttachedToWindow()) {
                                webView.scrollTo(0, scrollY);
                            }
                        }
                    });
                }
                return;
            }
            if (document == null || !(document.page.equals(url) || url.startsWith(document.page + "#"))) {
                return;
            }
            long requested = generation;
            if (waitingForLateFinish) {
                if (onDisplayReady != null) {
                    lateFinishPending = true;
                } else {
                    waitingForLateFinish = false;
                    finishLateLoad(document, requested);
                }
                return;
            }
            if (onDisplayReady == null || finishingDisplay) {
                return;
            }
            finishingDisplay = true;
            startDisplayTimeout(requested);
            if (supportsDarkening) {
                webView.evaluateJavascript(ArticleDarkening.LIGHT_PAGE, result -> {
                    if (!closed && requested == generation && page == document && onDisplayReady != null) {
                        if (!"true".equals(result) && !"false".equals(result)) {
                            failDisplay(requested, DisplayResult.RENDER_FAILED);
                            return;
                        }
                        lightPage = "true".equals(result);
                        applyArticleDarkening();
                        finishDisplay(webView, document, requested);
                    }
                });
            } else {
                finishDisplay(webView, document, requested);
            }
        }

        @Override
        public void onReceivedError(WebView webView, WebResourceRequest request, WebResourceError error) {
            WikiDocument document = page;
            if (notePath == null && request.isForMainFrame() && document != null
                    && request.getUrl().toString().startsWith(document.page)) {
                failDisplay(generation, DisplayResult.NOT_AVAILABLE);
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest request) {
            WikiDocument document = page;
            if (document == null || !request.isForMainFrame() || !"GET".equals(request.getMethod())) {
                return true;
            }
            String url = request.getUrl().toString();
            if (notePath == null && url.startsWith(document.page + "#")) {
                return false;
            }
            if (notePath != null && request.hasGesture()
                    && url.startsWith(document.origin + notePath + "#")) {
                return false;
            }
            WikiDocument.Link link = request.hasGesture() ? document.link(document.localPath(url)) : null;
            if (link != null) {
                switch (link.action()) {
                    case ARTICLE -> navigation.openArticle(link.destination(), link.fragment());
                    case EXTERNAL -> navigation.openExternal(link.destination());
                    case IMAGE -> navigation.openImage(link.destination(), link.referer().toASCIIString());
                    case FOOTNOTE -> navigation.openFootnote(link.destination());
                }
            }
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView webView, WebResourceRequest request) {
            WikiDocument document = page;
            if (document == null || !"GET".equals(request.getMethod())) {
                return blocked();
            }
            String path = document.localPath(request.getUrl().toString());
            // Chromium normally omits fragments when issuing a resource request.
            int fragment = path.indexOf('#');
            if (fragment >= 0) {
                path = path.substring(0, fragment);
            }
            if (request.isForMainFrame()) {
                if (notePath == null && path.equals("/article")) {
                    return response("text/html", "UTF-8", new ByteArrayInputStream(document.html), document.csp(false));
                }
                byte[] note = notePath != null && notePath.equals(path) ? document.footnote(path) : null;
                return note == null ? blocked()
                        : response("text/html", "UTF-8", new ByteArrayInputStream(note), document.csp(true));
            }
            try {
                String bundled = BUNDLED_ASSETS.get(path);
                if (bundled != null) {
                    return response(bundled, "UTF-8", context.getAssets().open("wiki" + path.substring(7)), null);
                }
                WikiDocument.Resource resource = document.resource(path);
                if (resource != null) {
                    return fetch(document, resource, request.getRequestHeaders());
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // Offline, rejected, or unavailable assets must not prevent reading the article.
            }
            return blocked();
        }
    }

    private WebResourceResponse fetch(WikiDocument document, WikiDocument.Resource resource,
                                      Map<String, String> requestHeaders) throws IOException {
        WikiAssetCache.Asset asset = cache.load(resource.url(), resource.kind(), document.referer);
        if (resource.kind() == Kind.AUDIO) {
            return audioResponse(asset, requestHeaders);
        }
        if (resource.kind() == Kind.STYLE || resource.kind() == Kind.EMBED) {
            String raw = new String(Files.readAllBytes(asset.file().toPath()), StandardCharsets.UTF_8);
            if (resource.kind() == Kind.STYLE) {
                byte[] rewritten = document.rewriteCss(raw, asset.url(), resource.depth()).getBytes(StandardCharsets.UTF_8);
                return response(asset.mime(), "UTF-8", new ByteArrayInputStream(rewritten), null);
            }
            byte[] rewritten = document.rewriteEmbed(raw, asset.url(), resource.depth());
            return response(asset.mime(), "UTF-8", new ByteArrayInputStream(rewritten), document.csp(true));
        }
        String charset = resource.kind() == Kind.SCRIPT ? "UTF-8" : null;
        String csp = "image/svg+xml".equals(asset.mime()) ? "default-src 'none'; style-src 'unsafe-inline'; sandbox" : null;
        return response(asset.mime(), charset, new FileInputStream(asset.file()), csp);
    }

    private static WebResourceResponse audioResponse(WikiAssetCache.Asset asset, Map<String, String> requestHeaders)
            throws IOException {
        long size = asset.file().length();
        String header = null;
        String ifRange = null;
        for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
            if ("range".equalsIgnoreCase(entry.getKey())) header = entry.getValue();
            if ("if-range".equalsIgnoreCase(entry.getKey())) ifRange = entry.getValue();
        }
        Map<String, String> headers = new LinkedHashMap<>(RESPONSE_HEADERS);
        headers.put("Accept-Ranges", "bytes");
        WikiAudioRange.Selection selection = WikiAudioRange.select(header, ifRange, size);
        if (selection.status() == WikiAudioRange.Status.IGNORE) {
            headers.put("Content-Length", Long.toString(size));
            return new WebResourceResponse(asset.mime(), null, 200, "OK", headers, new FileInputStream(asset.file()));
        }
        WikiAudioRange.Range range = selection.range();
        if (selection.status() == WikiAudioRange.Status.UNSATISFIABLE) {
            headers.put("Content-Range", "bytes */" + size);
            return new WebResourceResponse("text/plain", null, 416, "Range Not Satisfiable",
                    headers, new ByteArrayInputStream(new byte[0]));
        }
        headers.put("Content-Range", "bytes " + range.start() + "-" + range.end() + "/" + size);
        headers.put("Content-Length", Long.toString(range.length()));
        FileInputStream file = new FileInputStream(asset.file());
        try {
            file.getChannel().position(range.start());
            InputStream bounded = new FilterInputStream(file) {
                private long remaining = range.length();
                @Override public int read() throws IOException {
                    if (remaining == 0) return -1;
                    int value = super.read();
                    if (value != -1) remaining--;
                    return value;
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (remaining == 0) return -1;
                    int read = in.read(b, off, (int) Math.min(len, remaining));
                    if (read > 0) remaining -= read;
                    return read;
                }
                @Override public int available() throws IOException {
                    return (int) Math.min(remaining, in.available());
                }
            };
            InputStream responseBody = selection.explicitStart()
                    ? WikiAudioRange.webViewPrefix(bounded, range.start()) : bounded;
            return new WebResourceResponse(asset.mime(), null, 206, "Partial Content", headers, responseBody);
        } catch (IOException | RuntimeException error) {
            file.close();
            throw error;
        }
    }

    private static WebResourceResponse response(String mime, String charset, InputStream input, String csp) {
        Map<String, String> headers = new LinkedHashMap<>(RESPONSE_HEADERS);
        if (csp != null) {
            headers.put("Content-Security-Policy", csp);
        }
        return new WebResourceResponse(mime, charset, 200, "OK", headers, input);
    }

    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new LinkedHashMap<>(RESPONSE_HEADERS), new ByteArrayInputStream(new byte[0]));
    }
}
