package io.github.wristscreen.phone;

import android.text.Html;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.wristscreen.shared.Wire;

/** Extracts the readable part of an AnkiDroid card without loading media or executing a template. */
final class AnkiCardText {
    private static final Pattern ATTR = Pattern.compile(
            "([^\\s=<>'\"/]+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+)))?");
    private static final Pattern HIDDEN_STYLE = Pattern.compile(
            "(?i)(?:^|;)\\s*(?:display\\s*:\\s*none|visibility\\s*:\\s*(?:hidden|collapse)|opacity\\s*:\\s*0(?:\\.0*)?)(?:\\s*!important)?\\s*(?:;|$)");
    private static final Pattern TAG = Pattern.compile("(?i)</?[a-z][a-z0-9:-]*(?=[\\s/>])");
    private static final Pattern ANKI_MARKER = Pattern.compile(
            "(?i)\\[\\[type:[^\\]\\r\\n]*\\]\\]|\\[(?:sound:|anki:play:|type:)[^\\]\\r\\n]*\\]");
    private static final Pattern GENERIC_ALT = Pattern.compile(
            "(?i)(?:image|img|photo(?:graph)?|picture|icon|illustration|이미지|사진|그림|아이콘)[\\s_#-]*[0-9]*|"
            + "(?:https?:|file:|data:|content:|ftp:|blob:|[/\\\\]).*|.*\\.(?:png|jpe?g|webp|svg|gif|avif|bmp|heic|tiff?|ico)(?:[?#].*)?");

    private AnkiCardText() {}

    static String extract(String html) {
        Output out = new Output();
        if (html == null) return out.finish();
        boolean plain = !TAG.matcher(html).find();
        Set<String> hiddenSelectors = new HashSet<>();
        String hidden = null;
        int hiddenDepth = 0;
        int pos = 0;
        while (pos < html.length() && !out.done) {
            int lt = html.indexOf('<', pos);
            if (lt < 0) lt = html.length();
            if (hidden == null) out.content(html, pos, lt, plain);
            if (lt == html.length() || out.done) break;
            if (html.startsWith("<!--", lt)) {
                int end = html.indexOf("-->", lt + 4);
                pos = end < 0 ? html.length() : end + 3;
                continue;
            }
            boolean closing = html.startsWith("</", lt);
            int start = lt + (closing ? 2 : 1);
            if (start >= html.length() || !asciiLetter(html.charAt(start))) {
                if (hidden == null && !html.startsWith("<!", lt)) out.add('<');
                int end = html.startsWith("<!", lt) ? html.indexOf('>', start + 1) : -1;
                pos = end >= 0 ? end + 1 : lt + 1;
                continue;
            }
            int nameEnd = start + 1;
            while (nameEnd < html.length() && nameChar(html.charAt(nameEnd))) nameEnd++;
            int end = tagEnd(html, nameEnd);
            if (end == html.length()) {
                if (plain && hidden == null) out.content(html, lt, end, true);
                break;
            }
            String name = html.substring(start, nameEnd).toLowerCase(Locale.ROOT);
            boolean selfClosing = html.charAt(end - 1) == '/';
            pos = end + 1;
            if (!closing && excludedBody(name) && !selfClosing) {
                int close = closingTagStart(html, name, pos);
                if (name.equals("style")) collectHiddenSelectors(html, pos, close, hiddenSelectors);
                pos = close < html.length() ? Math.min(html.length(), tagEnd(html, close + 2) + 1) : close;
                continue;
            }
            if (hidden != null) {
                if (name.equals(hidden)) {
                    if (closing && --hiddenDepth == 0) hidden = null;
                    else if (!closing && !selfClosing) hiddenDepth++;
                }
                continue;
            }
            String alt = null;
            boolean hide = name.equals("head");
            if (!closing && nameEnd < end) {
                Matcher attrs = ATTR.matcher(html).region(nameEnd, end);
                while (attrs.find()) {
                    String key = attrs.group(1);
                    if ("hidden".equalsIgnoreCase(key)) { hide = true; break; }
                    boolean selector = !hiddenSelectors.isEmpty()
                            && ("class".equalsIgnoreCase(key) || "id".equalsIgnoreCase(key));
                    if (!selector && !"alt".equalsIgnoreCase(key) && !"aria-hidden".equalsIgnoreCase(key)
                            && !"style".equalsIgnoreCase(key)) continue;
                    String value = attrs.group(2);
                    if (value == null) value = attrs.group(3);
                    if (value == null) value = attrs.group(4);
                    if (value == null) continue;
                    if (selector) {
                        String prefix = "id".equalsIgnoreCase(key) ? "#" : ".";
                        for (String part : value.trim().split("\\s+")) {
                            if (hiddenSelectors.contains(prefix + part)) hide = true;
                        }
                    } else if ("alt".equalsIgnoreCase(key)) alt = value.trim();
                    else if ("aria-hidden".equalsIgnoreCase(key)) hide |= "true".equalsIgnoreCase(value.trim());
                    else hide |= HIDDEN_STYLE.matcher(value).find();
                }
            }
            if (hide) {
                if (!selfClosing && !voidTag(name)) { hidden = name; hiddenDepth = 1; }
            } else if (name.equals("img") && alt != null && !alt.isEmpty()) {
                Output label = new Output();
                label.content(alt, 0, alt.length(), false);
                if (label.length > 0 && !GENERIC_ALT.matcher(label.text).matches()) {
                    out.add(' ');
                    label.text.codePoints().forEach(out::add);
                    out.add(' ');
                }
            } else if (block(name)) {
                out.add('\n');
            }
        }
        return out.finish();
    }

    private static boolean asciiLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean nameChar(char c) {
        return asciiLetter(c) || c >= '0' && c <= '9' || c == ':' || c == '-';
    }

    private static int tagEnd(String html, int start) {
        char quote = 0;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') quote = c;
            else if (c == '>') return i;
        }
        return html.length();
    }

    private static int closingTagStart(String html, String name, int pos) {
        String close = "</" + name;
        while ((pos = html.indexOf("</", pos)) >= 0) {
            int boundary = pos + close.length();
            if (html.regionMatches(true, pos, close, 0, close.length()) && boundary < html.length()
                    && (Character.isWhitespace(html.charAt(boundary)) || html.charAt(boundary) == '>')) {
                return pos;
            }
            pos += 2;
        }
        return html.length();
    }

    // Anki templates commonly use a .class or #id to hide the other side of a card.
    private static void collectHiddenSelectors(String html, int start, int end, Set<String> selectors) {
        while (start < end) {
            int open = html.indexOf('{', start);
            if (open < 0 || open >= end) break;
            int close = html.indexOf('}', open + 1);
            if (close < 0 || close >= end) break;
            if (HIDDEN_STYLE.matcher(html).region(open + 1, close).find()) {
                for (String item : html.substring(start, open).split(",")) {
                    String selector = item.trim();
                    if (selector.matches("[.#][a-zA-Z0-9_-]+")) selectors.add(selector);
                }
            }
            start = close + 1;
        }
    }

    private static boolean excludedBody(String name) {
        switch (name) {
            case "script": case "style": case "title": case "noscript": case "template":
            case "audio": case "video": case "svg": case "canvas": case "iframe": case "object": return true;
            default: return false;
        }
    }

    private static boolean voidTag(String name) {
        switch (name) {
            case "img": case "br": case "hr": case "input": case "source": case "track": case "link":
            case "meta": case "base": case "col": case "wbr": case "area": case "embed": case "param": return true;
            default: return false;
        }
    }

    private static boolean block(String name) {
        switch (name) {
            case "br": case "hr": case "div": case "p": case "li": case "tr": case "td": case "th":
            case "section": case "blockquote": case "pre": case "h1": case "h2": case "h3":
            case "h4": case "h5": case "h6": return true;
            default: return false;
        }
    }

    private static final class Output {
        final StringBuilder text = new StringBuilder();
        final Map<String, String> entities = new HashMap<>();
        int length;
        int gap;
        boolean done;

        void content(String html, int start, int end, boolean plain) {
            Matcher markers = ANKI_MARKER.matcher(html).region(start, end);
            while (!done && markers.find()) {
                chars(html, start, markers.start(), plain);
                add(' ');
                start = markers.end();
            }
            chars(html, start, end, plain);
        }

        private void chars(String html, int pos, int end, boolean plain) {
            while (pos < end && !done) {
                int cp = html.codePointAt(pos);
                pos += Character.charCount(cp);
                if (cp == '&') {
                    int finish = pos;
                    while (finish < end && finish - pos < 32) {
                        char c = html.charAt(finish);
                        if (!(asciiLetter(c) || c >= '0' && c <= '9' || c == '#')) break;
                        finish++;
                    }
                    if (finish > pos && finish < end && html.charAt(finish) == ';') {
                        String entity = html.substring(pos - 1, finish + 1);
                        String value = entities.get(entity);
                        if (value == null) {
                            // Sentinels preserve whitespace-only entities through Android's HTML parser.
                            String wrapped = Html.fromHtml("x" + entity + "x", Html.FROM_HTML_MODE_COMPACT).toString();
                            value = wrapped.substring(1, wrapped.length() - 1);
                            if (entities.size() < 256) entities.put(entity, value);
                        }
                        for (int i = 0; i < value.length() && !done;) {
                            int decoded = value.codePointAt(i);
                            add(decoded);
                            i += Character.charCount(decoded);
                        }
                        pos = finish + 1;
                        continue;
                    }
                }
                if (!plain && (cp == '\r' || cp == '\n')) cp = ' ';
                add(cp);
            }
        }

        void add(int cp) {
            if (done) return;
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (cp == '\n' || cp == '\r' || cp == 0x2028 || cp == 0x2029) gap = '\n';
                else if (gap == 0) gap = ' ';
                return;
            }
            if (Character.isISOControl(cp) || cp == 0xfffc) return;
            if (Character.getType(cp) == Character.FORMAT
                    && !(length > 0 && (cp == 0x200c || cp == 0x200d))) return;
            if (gap != 0 && length > 0) append(gap);
            gap = 0;
            if (!done) append(cp >= 0xd800 && cp <= 0xdfff ? 0xfffd : cp);
        }

        private void append(int cp) {
            if (length == Wire.MAX_TEXT_CODE_POINTS) {
                text.setLength(text.offsetByCodePoints(text.length(), -1));
                text.append('…');
                done = true;
            } else {
                text.appendCodePoint(cp);
                length++;
            }
        }

        String finish() {
            if (length == 0) throw new IllegalArgumentException(
                    "이 카드 면에 표시할 글자가 없습니다. 휴대폰 AnkiDroid에서 복습하세요.");
            return text.toString();
        }
    }
}
