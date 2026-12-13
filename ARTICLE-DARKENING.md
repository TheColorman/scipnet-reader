# Article darkening

The reader checks the WebView activity context's effective `uiMode` and
`android:isLightTheme`; both must indicate dark. No appearance preference or
native theme class is referenced. A theme change should recreate the activity
(and WebView), as Android normally does for configuration changes.

On target SDK 35, the reader uses AndroidX WebKit's feature-detected
`ALGORITHMIC_DARKENING`, including on Android 11–12 when the installed WebView
supports it. Unsupported providers leave original colors unchanged. Legacy
force-dark is not used. Android view force-dark is explicitly disabled for
the WebView. No CSS filter, image inversion, CSP relaxation, or network
exception is added.

After load, while algorithmic darkening is off, the reader finds the nearest
opaque background from article content toward the document root, then checks
large article-spanning child wrappers for a closer opaque background. A dark
result prevents algorithmic darkening, even without dark-mode metadata. This
is a heuristic, not a guarantee: background images, gradients, translucent
layers, small or nonstandard wrappers, late changes and dark regions elsewhere
may be misclassified. At most 2,048 descendants are inspected.
There can be a brief light rendering before the sample completes. WebView
decides how to darken eligible pages, and its behavior can vary by version;
authored dark-mode styles continue to take precedence where WebView recognizes
them. No article CSS is removed.

The reader menu's **Disable automatic darkening** setting is stored per article.
It disables algorithmic darkening, including after reopening the article.
It does not force the page's `prefers-color-scheme` to light: authored
dark-mode styles still follow the activity theme. Switch the app to light
appearance as well to request those pages' light styles.
