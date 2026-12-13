package org.scipnet.reader;

import android.content.Context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.scipnet.reader.WikiAssetCache.Kind;

/** Downloads the renderer's approved resources for an already-saved article. */
final class WikiOfflineAssets {
    record Result(List<String> links, boolean assetsComplete) {}

    private final WikiAssetCache cache;

    WikiOfflineAssets(Context context) {
        this(new WikiAssetCache(context));
    }

    WikiOfflineAssets(WikiAssetCache cache) {
        this.cache = cache;
    }

    Result download(WikiRepository.Page page, boolean followLinks) throws IOException {
        WikiDataSource.checkInterrupted();
        WikiDocument document = new WikiDocument(page.slug(), page.url(), page.html(), 0, followLinks);
        boolean assetsComplete = document.registerLinkedImages();
        int next = 0;
        // Stylesheets and embeds can register more resources as they are rewritten.
        for (List<WikiDocument.Resource> batch = document.resources(); next < batch.size();
                batch = document.resources()) {
            for (; next < batch.size(); next++) {
                WikiDataSource.checkInterrupted();
                try {
                    downloadResource(document, batch.get(next));
                } catch (IOException unavailable) {
                    WikiDataSource.checkInterrupted();
                    assetsComplete = false;
                }
            }
        }
        WikiDataSource.checkInterrupted();
        return new Result(document.articleTargets, assetsComplete && document.audioComplete());
    }

    private void downloadResource(WikiDocument document, WikiDocument.Resource resource) throws IOException {
        Kind kind = resource.kind();
        WikiAssetCache.Asset asset = cache.pin(resource.url(), kind, document.referer);
        if (kind == Kind.STYLE || kind == Kind.EMBED) {
            String content = new String(Files.readAllBytes(asset.file().toPath()), StandardCharsets.UTF_8);
            if (kind == Kind.STYLE) {
                document.rewriteCss(content, asset.url(), resource.depth());
            } else {
                document.rewriteEmbed(content, asset.url(), resource.depth());
            }
        }
    }

    static long storedBytes(Context context) {
        return new WikiAssetCache(context).storedBytes();
    }
}
