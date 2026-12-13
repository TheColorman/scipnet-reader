package org.scipnet.reader;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.os.Bundle;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class ImageActivity extends AppearanceActivity {
    private static final String EXTRA_FILE = "org.scipnet.reader.IMAGE_FILE";
    private static final String EXTRA_MIME = "org.scipnet.reader.IMAGE_MIME";
    private static final String EXTRA_DESCRIPTION = "org.scipnet.reader.IMAGE_DESCRIPTION";
    private static final String STATE_ZOOM = "image_zoom";
    private static final String STATE_CENTER_X = "image_center_x";
    private static final String STATE_CENTER_Y = "image_center_y";
    private static final int MAX_BITMAP_SIDE = 4096;
    private static final long MAX_BITMAP_PIXELS = 6_000_000;
    private static final String SVG = "image/svg+xml";
    private static final String VECTOR_ORIGIN = "https://scipnet-image.invalid";
    private static final String VECTOR_PAGE = VECTOR_ORIGIN + "/view";
    private static final String VECTOR_IMAGE = VECTOR_ORIGIN + "/image.svg";
    private static final byte[] VECTOR_HTML = """
            <!doctype html>
            <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=8">
            <style>
            html, body { margin: 0; background: black; }
            img { display: block; width: 100vw; height: 100vh; object-fit: contain; }
            </style>
            <img src="/image.svg" alt="">
            """.getBytes(StandardCharsets.UTF_8);

    // Native decoding may not stop on interruption. Avoid concurrent decodes across activities.
    private static final ExecutorService DECODER = Executors.newSingleThreadExecutor();

    private ZoomImageView picture;
    private WebView vectorView;
    private Future<?> decodeTask;

    static Intent intent(Context context, File file, String mime, String description) {
        return new Intent(context, ImageActivity.class)
                .putExtra(EXTRA_FILE, file.getAbsolutePath())
                .putExtra(EXTRA_MIME, mime)
                .putExtra(EXTRA_DESCRIPTION, description);
    }

    @Override
    @SuppressWarnings("deprecation") // Needed for edge-to-edge on Android versions before API 35.
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.image_viewer_title);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        setContentView(R.layout.image_viewer);

        View screen = findViewById(R.id.image_viewer_screen);
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
            view.setPadding(cutout.left, cutout.top, cutout.right, cutout.bottom);
            return WindowInsets.CONSUMED;
        });
        WindowInsetsController controller = getWindow().getInsetsController();
        // Transient system bars overlay the deliberately black image canvas.
        controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        controller.setSystemBarsBehavior(
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsets.Type.systemBars());

        findViewById(R.id.image_viewer_close).setOnClickListener(view -> finish());
        picture = findViewById(R.id.image_viewer_picture);
        String description = getIntent().getStringExtra(EXTRA_DESCRIPTION);
        picture.setContentDescription(description == null || description.trim().isEmpty()
                ? getString(R.string.image_viewer_title) : description);
        if (savedInstanceState != null && savedInstanceState.containsKey(STATE_ZOOM)) {
            picture.restoreViewport(new ZoomImageView.Viewport(
                    savedInstanceState.getFloat(STATE_ZOOM),
                    savedInstanceState.getFloat(STATE_CENTER_X),
                    savedInstanceState.getFloat(STATE_CENTER_Y)));
        }

        String path = getIntent().getStringExtra(EXTRA_FILE);
        if (path == null || path.isEmpty()) {
            showResult(null);
            return;
        }
        File file = new File(path);
        if (SVG.equals(getIntent().getStringExtra(EXTRA_MIME))) {
            showVector(file, picture.getContentDescription());
            return;
        }
        decodeTask = DECODER.submit(() -> {
            Bitmap bitmap = decode(file);
            if (Thread.currentThread().isInterrupted()) {
                if (bitmap != null) {
                    bitmap.recycle();
                }
                return;
            }
            runOnUiThread(() -> showResult(bitmap));
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        ZoomImageView.Viewport viewport = picture.viewport();
        state.putFloat(STATE_ZOOM, viewport.zoom());
        state.putFloat(STATE_CENTER_X, viewport.centerX());
        state.putFloat(STATE_CENTER_Y, viewport.centerY());
    }

    @Override
    protected void onDestroy() {
        if (decodeTask != null) {
            decodeTask.cancel(true);
        }
        picture.setBitmap(null);
        if (vectorView != null) {
            ((ViewGroup) vectorView.getParent()).removeView(vectorView);
            vectorView.destroy();
        }
        super.onDestroy();
    }

    private void showVector(File file, CharSequence description) {
        if (!file.isFile()) {
            showResult(null);
            return;
        }
        findViewById(R.id.image_viewer_loading).setVisibility(View.GONE);
        vectorView = new WebView(this);
        vectorView.setContentDescription(description);
        vectorView.setBackgroundColor(Color.BLACK);
        var settings = vectorView.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        vectorView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (request.isForMainFrame() && "GET".equals(request.getMethod()) && VECTOR_PAGE.equals(url)) {
                    return new WebResourceResponse("text/html", "UTF-8", 200, "OK",
                            Map.of("Content-Security-Policy", "default-src 'none'; img-src "
                                    + VECTOR_IMAGE + "; style-src 'unsafe-inline'; sandbox"),
                            new ByteArrayInputStream(VECTOR_HTML));
                }
                if (!request.isForMainFrame() && "GET".equals(request.getMethod()) && VECTOR_IMAGE.equals(url)) {
                    try {
                        // Load SVG as an image, not as an active document.
                        return new WebResourceResponse(SVG, null, 200, "OK",
                                Map.of("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox",
                                        "X-Content-Type-Options", "nosniff"),
                                new FileInputStream(file));
                    } catch (IOException ignored) {
                        // The file was removed before WebView could open it.
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                        Map.of(), new ByteArrayInputStream(new byte[0]));
            }
        });
        ((ViewGroup) findViewById(R.id.image_viewer_screen)).addView(vectorView, 0,
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
        vectorView.loadUrl(VECTOR_PAGE);
    }

    private void showResult(Bitmap bitmap) {
        if (isFinishing() || isDestroyed()) {
            if (bitmap != null) {
                bitmap.recycle();
            }
            return;
        }
        decodeTask = null;
        findViewById(R.id.image_viewer_loading).setVisibility(View.GONE);
        if (bitmap == null) {
            findViewById(R.id.image_viewer_error).setVisibility(View.VISIBLE);
            return;
        }
        picture.setBitmap(bitmap);
        picture.setVisibility(View.VISIBLE);
    }

    private static Bitmap decode(File file) {
        try {
            // ImageDecoder recognizes the file contents and honors EXIF orientation.
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        Size size = info.getSize();
                        int sample = sampleSize(size.getWidth(), size.getHeight());
                        if (sample > 1) {
                            decoder.setTargetSampleSize(sample);
                        }
                    });
        } catch (IOException | IllegalArgumentException | IllegalStateException
                 | SecurityException | OutOfMemoryError ignored) {
            return null;
        }
    }

    private static int sampleSize(long width, long height) {
        int sample = 1;
        // Use powers of two to let native codecs subsample efficiently. Round up for the budget.
        while (width > MAX_BITMAP_SIDE || height > MAX_BITMAP_SIDE
                || width * height > MAX_BITMAP_PIXELS) {
            sample *= 2;
            width = (width + 1) / 2;
            height = (height + 1) / 2;
        }
        return sample;
    }
}
