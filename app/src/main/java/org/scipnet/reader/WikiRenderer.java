package org.scipnet.reader;

import android.content.Context;
import android.content.res.Configuration;
import android.util.TypedValue;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;
import android.view.ViewGroup;
import android.webkit.CookieManager;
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

    interface Navigation {
        void openArticle(String slug, String fragment);
        void openExternal(String url);
        void openImage(String url, String referer);
    }

    private static final Map<String, String> RESPONSE_HEADERS = Map.of(
            "Cache-Control", "no-store",
            "X-Content-Type-Options", "nosniff",
            "Referrer-Policy", "no-referrer",
            "X-DNS-Prefetch-Control", "off",
            "Access-Control-Allow-Origin", "*",
            "Permissions-Policy", "camera=(), microphone=(), geolocation=(), display-capture=(), payment=(), usb=()");
    private static final Map<String, String> BUNDLED_ASSETS = Map.of(
            "/static/fallback.css", "text/css",
            "/static/layout.css", "text/css",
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

    void show(String slug, String pageUrl, String rawHtml, String fragment, int scrollY, Consumer<Boolean> ready) {
        if (closed) {
            return;
        }
        long requested = ++generation;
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
        @Override
        public void onPageFinished(WebView webView, String url) {
            WikiDocument document = page;
            if (document == null || !(document.page.equals(url) || url.startsWith(document.page + "#"))) {
                return;
            }
            long requested = generation;
            if (supportsDarkening) {
                webView.evaluateJavascript(ArticleDarkening.LIGHT_PAGE, result -> {
                    if (!closed && requested == generation && page == document) {
                        lightPage = "true".equals(result);
                        applyArticleDarkening();
                    }
                });
            }
            int scrollY = restoreScrollY;
            restoreScrollY = 0;
            Consumer<Boolean> ready = onArticleReady;
            onArticleReady = null;
            if (scrollY <= 0 && ready == null) {
                return;
            }
            webView.postVisualStateCallback(generation, new WebView.VisualStateCallback() {
                @Override
                public void onComplete(long requested) {
                    if (!closed && requested == generation) {
                        if (scrollY > 0) {
                            webView.scrollTo(0, scrollY);
                        }
                        if (ready != null) {
                            ready.accept(document.hasArticleWarning);
                        }
                    }
                }
            });
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView webView, WebResourceRequest request) {
            WikiDocument document = page;
            if (document == null || !request.isForMainFrame() || !"GET".equals(request.getMethod())) {
                return true;
            }
            String url = request.getUrl().toString();
            if (url.startsWith(document.page + "#")) {
                return false;
            }
            WikiDocument.Link link = request.hasGesture() ? document.link(document.localPath(url)) : null;
            if (link != null) {
                switch (link.action()) {
                    case ARTICLE -> navigation.openArticle(link.destination(), link.fragment());
                    case EXTERNAL -> navigation.openExternal(link.destination());
                    case IMAGE -> navigation.openImage(link.destination(), link.referer().toASCIIString());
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
                return path.equals("/article")
                        ? response("text/html", "UTF-8", new ByteArrayInputStream(document.html), document.csp(false))
                        : blocked();
            }
            try {
                String bundled = BUNDLED_ASSETS.get(path);
                if (bundled != null) {
                    return response(bundled, "UTF-8", context.getAssets().open("wiki" + path.substring(7)), null);
                }
                WikiDocument.Resource resource = document.resource(path);
                if (resource != null) {
                    return fetch(document, resource);
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // Offline, rejected, or unavailable assets must not prevent reading the article.
            }
            return blocked();
        }
    }

    private WebResourceResponse fetch(WikiDocument document, WikiDocument.Resource resource) throws IOException {
        WikiAssetCache.Asset asset = cache.load(resource.url(), resource.kind(), document.referer);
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
