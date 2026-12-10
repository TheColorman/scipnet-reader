package org.scipnet.reader;

import org.jsoup.Jsoup;
import org.junit.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WikiAssetCacheTest {
    private static final String AVATAR = "https://www.wikidot.com/avatar.php"
            + "?userid=2043380&size=small&v=82445b8c28da3394119778b1bd69f552";
    private static final String AVATAR_REDIRECT =
            "https://d2qhngyckgiutd.cloudfront.net/82445b8c28da3394119778b1bd69f552_small";
    private static final String KARMA = "https://www.wikidot.com/userkarma.php?u=2043380";
    private static final String JP_IMAGE =
            "https://scp-jp-storage.wikidot.com/local--files/file:2043380-725-n43g/Start-upCenterPlus.png";
    private static final String JP_IMAGE_REDIRECT =
            "https://scp-jp-storage.wdfiles.com/local--files/file%3A2043380-725-n43g/Start-upCenterPlus.png";

    @Test
    public void allowsOnlyImageRequestsToProfileAndJapaneseAttachmentUrls() {
        for (String url : List.of(AVATAR, AVATAR_REDIRECT, KARMA, JP_IMAGE, JP_IMAGE_REDIRECT,
                "https://www.wikidot.com/avatar.php?userid=1717088&size=small",
                "https://d2qhngyckgiutd.cloudfront.net/default_avatar_small")) {
            URI uri = URI.create(url);
            assertEquals(uri, WikiAssetCache.approved(uri, WikiAssetCache.Kind.IMAGE));
            for (WikiAssetCache.Kind kind : WikiAssetCache.Kind.values()) {
                if (kind != WikiAssetCache.Kind.IMAGE) {
                    assertNull(WikiAssetCache.approved(uri, kind));
                }
            }
        }
    }

    @Test
    public void rejectsUnrelatedEndpointsOnTheSameHosts() {
        for (String url : List.of(AVATAR + "&extra=1",
                "https://www.wikidot.com/user:info/tsucchii0301",
                "https://d2qhngyckgiutd.cloudfront.net/arbitrary.png",
                "https://scp-jp-storage.wikidot.com/startup.png",
                "https://scp-jp-storage.wdfiles.com/local--files/example/theme.css")) {
            assertNull(WikiAssetCache.approved(URI.create(url), WikiAssetCache.Kind.IMAGE));
        }
    }

    @Test
    public void rewritesProfileAndIllustrationImagesToReaderResources() {
        String html = """
                <div id="page-content">
                  <a href="https://www.wikidot.com/user:info/tsucchii0301">
                    <img src="%s" style="background-image:url(%s)" alt="tsucchii0301">
                  </a>
                  <img src="%s" alt="Start-upCenterPlus.png">
                </div>
                """.formatted(AVATAR.replace("&", "&amp;"), KARMA, JP_IMAGE);
        WikiDocument doc = new WikiDocument("scp-front-jp", "https://scp-wiki.wikidot.com/scp-front-jp", html, 0);
        var images = Jsoup.parse(new String(doc.html, StandardCharsets.UTF_8)).select("#page-content img");

        assertEquals(2, images.size());
        assertImageResource(doc, images.get(0).attr("src"), AVATAR);
        assertTrue(images.get(0).attr("style").contains(doc.origin + "/image/"));
        assertImageResource(doc, images.get(1).attr("src"), JP_IMAGE);
        var imageLink = doc.link(doc.localPath(images.get(1).parent().attr("href")));
        assertNotNull(imageLink);
        assertEquals(WikiDocument.Action.IMAGE, imageLink.action());
    }

    private static void assertImageResource(WikiDocument doc, String local, String remote) {
        var resource = doc.resource(doc.localPath(local));
        assertNotNull(resource);
        assertEquals(WikiAssetCache.Kind.IMAGE, resource.kind());
        assertEquals(URI.create(remote), resource.url());
    }
}
