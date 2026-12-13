package org.scipnet.reader;

/** Policy for optional WebView algorithmic darkening, independent of app theme settings. */
final class ArticleDarkening {
    private ArticleDarkening() {}

    static boolean allowed(boolean supported, boolean darkTheme, boolean originalColors, boolean lightPage) {
        return supported && darkTheme && !originalColors && lightPage;
    }

    // Prefer the article's visible background over obscured shell colors. Look for
    // large wrappers as custom Wiki themes often put their background inside it.
    static final String LIGHT_PAGE = """
            (() => {
                const color = node => {
                    const style = getComputedStyle(node);
                    if (style.display === 'none' || style.visibility !== 'visible'
                            || Number(style.opacity) < 0.95) return null;
                    const c = style.backgroundColor.match(/[\\d.]+/g);
                    if (!c || c.length < 3 || (c.length > 3 && Number(c[3]) < 0.95)) return null;
                    return 0.2126 * Number(c[0]) + 0.7152 * Number(c[1]) + 0.0722 * Number(c[2]);
                };
                const content = document.getElementById('page-content') || document.body;
                if (!content) return true;
                let brightness = null;
                for (let node = content; node; node = node.parentElement) {
                    brightness = color(node);
                    if (brightness !== null) break;
                }
                const box = content.getBoundingClientRect();
                if (box.width > 0 && box.height > 0) {
                    const walker = document.createTreeWalker(content, NodeFilter.SHOW_ELEMENT);
                    let bestDepth = 0, node, count = 0;
                    while ((node = walker.nextNode()) && count++ < 2048) {
                        const style = getComputedStyle(node);
                        if (style.position === 'fixed' || style.position === 'absolute') continue;
                        const b = node.getBoundingClientRect();
                        const width = Math.max(0, Math.min(box.right, b.right) - Math.max(box.left, b.left));
                        const height = Math.max(0, Math.min(box.bottom, b.bottom) - Math.max(box.top, b.top));
                        if (width < box.width * 0.7 || height < box.height * 0.65) continue;
                        const candidate = color(node);
                        if (candidate === null) continue;
                        let depth = 0;
                        for (let p = node; p && p !== content; p = p.parentElement) depth++;
                        if (depth > bestDepth) {
                            bestDepth = depth;
                            brightness = candidate;
                        }
                    }
                }
                // Chromium's default canvas is white when no opaque color is found.
                return brightness === null || brightness >= 100;
            })()
            """;
}
