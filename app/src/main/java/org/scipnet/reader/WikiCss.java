package org.scipnet.reader;

/** Rewrites CSS URL and import tokens without changing strings, comments or import modifiers. */
final class WikiCss {
    interface References {
        String rewrite(String original, boolean importRule);
    }

    private record Token(int end, String value) {}

    private WikiCss() {}

    static String rewrite(String source, References references) {
        StringBuilder css = new StringBuilder(source.length());
        int i = 0;
        while (i < source.length()) {
            int trivia = skipTrivia(source, i);
            if (trivia != i) {
                css.append(source, i, trivia);
                i = trivia;
                continue;
            }
            if (keyword(source, i, "@import")) {
                int begin = skipTrivia(source, i + 7);
                Token token = url(source, begin);
                if (token == null) {
                    token = quoted(source, begin);
                }
                if (token != null) {
                    css.append(source, i, begin);
                    appendUrl(css, references.rewrite(unescape(token.value()), true));
                    i = token.end();
                    continue;
                }
            }
            boolean boundary = i == 0 || !identifier(source.charAt(i - 1));
            Token token = boundary ? url(source, i) : null;
            if (token != null) {
                appendUrl(css, references.rewrite(unescape(token.value()), false));
                i = token.end();
                continue;
            }
            char character = source.charAt(i);
            if (character == '\'' || character == '"') {
                int end = stringEnd(source, i);
                css.append(source, i, end);
                i = end;
            } else {
                css.append(character);
                i++;
            }
        }
        return css.toString();
    }

    private static void appendUrl(StringBuilder css, String url) {
        css.append("url(\"");
        if (url == null) {
            css.append("about:blank");
        } else {
            // Also encode '<' so this remains safe when serialized in an HTML style element.
            css.append(url.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", "\\a ").replace("\r", "\\d ").replace("<", "\\3c "));
        }
        css.append("\")");
    }

    private static Token url(String source, int i) {
        if (!source.regionMatches(true, i, "url(", 0, 4)) {
            return null;
        }
        int start = skipTrivia(source, i + 4);
        Token quoted = quoted(source, start);
        if (quoted != null) {
            int finish = skipTrivia(source, quoted.end());
            return finish < source.length() && source.charAt(finish) == ')'
                    ? new Token(finish + 1, quoted.value()) : null;
        }
        int end = start;
        while (end < source.length()) {
            char c = source.charAt(end);
            if (c == ')') {
                return new Token(end + 1, source.substring(start, end).trim());
            }
            if (c == '\'' || c == '"' || c == '(') {
                break;
            }
            end += c == '\\' && end + 1 < source.length() ? 2 : 1;
        }
        return null;
    }

    private static Token quoted(String source, int start) {
        if (start >= source.length() || (source.charAt(start) != '\'' && source.charAt(start) != '"')) {
            return null;
        }
        int end = stringEnd(source, start);
        return end > start + 1 && source.charAt(end - 1) == source.charAt(start)
                ? new Token(end, source.substring(start + 1, end - 1)) : null;
    }

    private static int stringEnd(String source, int start) {
        for (int i = start + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\' && i + 1 < source.length()) {
                i++;
            } else if (c == source.charAt(start)) {
                return i + 1;
            }
        }
        return source.length();
    }

    private static boolean keyword(String source, int start, String word) {
        int end = start + word.length();
        return source.regionMatches(true, start, word, 0, word.length())
                && (end == source.length() || !identifier(source.charAt(end)));
    }

    private static boolean identifier(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '\\' || c >= 128;
    }

    private static int skipTrivia(String source, int start) {
        int i = start;
        while (i < source.length()) {
            if (Character.isWhitespace(source.charAt(i))) {
                i++;
            } else if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                i = end == -1 ? source.length() : end + 2;
            } else {
                break;
            }
        }
        return i;
    }

    private static String unescape(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (current != '\\' || i + 1 == value.length()) {
                result.append(current);
                continue;
            }
            char first = value.charAt(++i);
            if (first == '\n' || first == '\f' || first == '\r') {
                if (first == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') {
                    i++;
                }
                continue;
            }
            int digit = Character.digit(first, 16);
            if (digit == -1) {
                result.append(first);
                continue;
            }
            int codePoint = digit;
            for (int j = 1; j < 6 && i + 1 < value.length(); j++) {
                digit = Character.digit(value.charAt(i + 1), 16);
                if (digit == -1) {
                    break;
                }
                codePoint = codePoint * 16 + digit;
                i++;
            }
            if (i + 1 < value.length() && Character.isWhitespace(value.charAt(i + 1))) {
                i++;
            }
            result.appendCodePoint(codePoint == 0 || !Character.isValidCodePoint(codePoint)
                    || (codePoint >= 0xd800 && codePoint <= 0xdfff) ? 0xfffd : codePoint);
        }
        return result.toString();
    }
}
