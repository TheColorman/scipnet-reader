package org.scipnet.reader;

import java.util.regex.Pattern;

/** Wiki routes with a server-rendered listing rather than an article slug. */
final class WikiHubRoute {
    private static final String TALES = "foundation-tales";
    // The hub uses internal tags such as _genreless and encoded ampersands such as s%26c-plastics.
    private static final String TAG = "[+-]?[a-z0-9_](?:[a-z0-9_-]|%26)*";
    private static final Pattern TALES_LISTING = Pattern.compile(
            TALES + "(?:/tag/" + TAG + "(?:," + TAG + ")*)?(?:/p/[1-9][0-9]{0,5})?");

    private WikiHubRoute() {}

    static boolean isTalesListing(String path) {
        return path != null && path.length() <= 200 && path.startsWith(TALES + "/")
                && TALES_LISTING.matcher(path).matches();
    }
}
