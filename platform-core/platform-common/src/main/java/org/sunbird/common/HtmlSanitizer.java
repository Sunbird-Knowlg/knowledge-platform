package org.sunbird.common;

import org.apache.commons.lang3.StringUtils;
import org.owasp.html.Encoding;
import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;
import org.sunbird.common.Platform;
import org.sunbird.common.exception.ClientException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class HtmlSanitizer {

    private static final int MAX_DEPTH = Platform.getInteger("html.sanitizer.max.depth", 25);
    
    private static final PolicyFactory STRICT_POLICY = new HtmlPolicyBuilder().toFactory();

    /** Upper bound on {@link #sanitizeStrict} passes; real input settles in one or two. */
    private static final int MAX_STRICT_PASSES = 5;

    private static final PolicyFactory RICH_TEXT_POLICY = new HtmlPolicyBuilder()
            .allowElements("p", "br", "b", "i", "u", "strong", "em", "ul", "ol", "li",
                    "h1", "h2", "h3", "h4", "h5", "h6", "span", "div", "table", "thead",
                    "tbody", "tr", "td", "th", "blockquote", "pre", "code", "sub", "sup",
                    "figure", "figcaption", "math", "mrow", "mi", "mo", "mn", "msup",
                    "msub", "mfrac", "msqrt", "mover", "munder", "img", "video", "audio", "source")
            .allowAttributes("class", "style", "dir", "lang").globally()
            .allowAttributes("colspan", "rowspan").onElements("td", "th")
            .allowAttributes("mathvariant").onElements("mi")
            .allowAttributes("src", "alt", "title", "width", "height", "data-asset-variable").onElements("img")
            .allowAttributes("src", "width", "height", "controls", "poster", "autoplay", "loop", "muted", "preload", "data-asset-variable").onElements("video")
            .allowAttributes("src", "width", "controls", "autoplay", "loop", "muted", "preload", "data-asset-variable").onElements("audio")
            .allowAttributes("src", "type").onElements("source")
            .allowUrlProtocols("http", "https", "data", "blob")
            .allowStyling()
            .toFactory();

    private static final Set<String> RICH_TEXT_FIELDS = new HashSet<>(Arrays.asList(
            "body", "solutions", "instructions", "hints", "answer", "editorState",
            "question", "responseDeclaration", "outcomeDeclaration", "interactions"
    ));

    private static final Set<String> IGNORE_FIELDS = new HashSet<>(Arrays.asList(
            "createdOn", "lastUpdatedOn", "lastStatusChangedOn", "lastPublishedOn",
            "lastSubmittedOn", "versionDate", "artifactUrl", "downloadUrl", "previewUrl",
            "streamingUrl", "appIcon", "posterImage", "toc_url",
            "sYS_INTERNAL_LAST_UPDATED_ON", "prevStatus", "mimeType",
            "launchFile","scoList"
    ));

    // URL fields that are not in IGNORE_FIELDS. Those are skipped entirely, and their schemas check them
    // with "format": "url"; these have no such check, or hold relative paths that check would reject.
    private static final Set<String> URL_FIELDS = new HashSet<>(Arrays.asList(
            "draftImage", "itemSetPreviewUrl", "launchUrl", "sourceURL", "logo", "creatorLogo",
            "grayScaleAppIcon", "migratedUrl", "pdfUrl", "thumbnail", "src", "baseUrl", "url",
            "question_image", "meetingLink", "registrationLink"
    ));

    private static final String ERR_INVALID_URL = "ERR_INVALID_URL";

    // Applied after whitespace and control characters are removed and the value is lowercased.
    private static final Pattern UNSAFE_SCHEME = Pattern.compile("^(javascript|vbscript|data):");
    // Inline media is displayed, never run as a page, so data: is allowed for these types only.
    private static final Pattern SAFE_DATA_MEDIA = Pattern.compile("^data:(image|audio|video|font)/");

    private static final Pattern COMPLETE_ENTITY = Pattern.compile("&(?:((?i)amp|lt|gt|quot|apos)|#([0-9]{1,7})|#[xX]([0-9a-fA-F]{1,6}));");
    private static final Map<String, String> NAMED_ENTITIES = new HashMap<>();
    static {
        NAMED_ENTITIES.put("amp", "&");
        NAMED_ENTITIES.put("lt", "<");
        NAMED_ENTITIES.put("gt", ">");
        NAMED_ENTITIES.put("quot", "\"");
        NAMED_ENTITIES.put("apos", "'");
    }

    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{4})$");

    /**
     * Sanitizes a plain-text value: strips all markup and returns plain text.
     *
     * <p>OWASP's {@code sanitize()} returns an HTML fragment, so it entity-encodes what is left
     * ({@code &} becomes {@code &amp;}, {@code '} becomes {@code &#39;}, ...). Plain-text fields are not
     * HTML, so storing that encoding corrupts the value for every non-HTML reader (CSV, comparisons,
     * search, URLs). Output encoding belongs to whatever renders the value as HTML.
     *
     * <p>The input is decoded first so that entity-encoded markup ({@code &lt;script&gt;}) is stripped
     * too, then the sanitizer's output is decoded back to plain text. One pass is not enough: stripping
     * a tag can join the text around it into a new one ({@code <<b>img ...>} becomes {@code <img ...>}),
     * and so can decoding a double-encoded value. The pass is therefore repeated until the value stops
     * changing. If it is still changing after {@link #MAX_STRICT_PASSES} passes, the sanitizer's
     * entity-encoded output is returned instead, which cannot contain a tag. The result contains no tags.
     *
     * @param input the plain-text value; may be null or blank
     * @return the value with all markup removed, as plain text (not HTML-encoded)
     */
    public static String sanitizeStrict(String input) {
        if (StringUtils.isBlank(input)) return input;
        String current = input;
        for (int pass = 0; pass < MAX_STRICT_PASSES; pass++) {
            String next = Encoding.decodeHtml(STRICT_POLICY.sanitize(Encoding.decodeHtml(current, false)), false);
            if (next.equals(current)) return current;
            current = next;
        }
        return STRICT_POLICY.sanitize(current);
    }

    public static String sanitizeRichText(String input) {
        if (StringUtils.isBlank(input)) return input;
        return RICH_TEXT_POLICY.sanitize(input);
    }

    public static String escapeHtml(String input) {
        if (StringUtils.isBlank(input)) return input;
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    public static String sanitizeField(String fieldName, String value) {
        return sanitizeField(fieldName, value, 0, false);
    }

    private static String sanitizeField(String fieldName, String value, int depth, boolean inRichText) {
        if (StringUtils.isBlank(value) || IGNORE_FIELDS.contains(fieldName) || depth > MAX_DEPTH) return value;
        if (TIMESTAMP_PATTERN.matcher(value.trim()).matches()) return value;
        if (!inRichText && URL_FIELDS.contains(fieldName) && !isJson(value)) return sanitizeUrl(fieldName, value);
        boolean richText = inRichText || RICH_TEXT_FIELDS.contains(fieldName);
        if (isJson(value)) {
            return sanitizeJsonString(fieldName, value, depth + 1, richText);
        }
        if (richText) {
            return sanitizeRichText(value);
        }
        return sanitizeStrict(value);
    }

    /**
     * Checks a URL value and returns it as given, apart from undoing HTML encoding.
     *
     * <p>A URL is not HTML, so running it through the HTML sanitizer corrupts it: OWASP decodes
     * entity names written without a {@code ;}, turning a {@code &copy=1} query parameter into
     * {@code ©=1}. What makes a URL dangerous is a scheme that runs code ({@code javascript:},
     * {@code vbscript:}, a {@code data:} document) and characters that end an HTML attribute
     * ({@code " < >}). The schemes have no legitimate use and are rejected. The characters can appear
     * in working URLs (a meeting link with JSON in its query), so they are percent-encoded instead,
     * which browsers do anyway when they send the request. Because updates validate the stored node
     * as a whole, only values with no legitimate use are rejected; anything else stored earlier
     * keeps saving.
     *
     * <p>Values saved while URLs went through the HTML sanitizer are stored encoded
     * ({@code &amp;}, {@code &#61;}); only complete entities ending in {@code ;} are decoded, so they
     * come back as the original URL and a bare {@code &copy=} is left alone.
     *
     * @param fieldName the field the value belongs to, for the error message
     * @param value the URL; relative paths are allowed
     * @return the URL with complete HTML entities decoded and {@code " < >} percent-encoded
     * @throws ClientException if the URL uses a scheme that runs code
     */
    public static String sanitizeUrl(String fieldName, String value) {
        if (StringUtils.isBlank(value)) return value;
        String url = decodeUrlEntities(value);
        url = url.replace("\"", "%22").replace("<", "%3C").replace(">", "%3E");
        // Browsers ignore whitespace and control characters inside a scheme ("java\tscript:").
        String scheme = url.replaceAll("[\\x00-\\x20\\x7F]", "").toLowerCase(Locale.ROOT);
        if (UNSAFE_SCHEME.matcher(scheme).find() && !SAFE_DATA_MEDIA.matcher(scheme).find())
            throw new ClientException(ERR_INVALID_URL, "Invalid URL in '" + fieldName + "': this URL scheme is not allowed.");
        return url;
    }

    /**
     * Undoes HTML encoding in a URL, decoding only complete entities that end in {@code ;}
     * ({@code &amp;}, {@code &#61;}), repeatedly, so a value the HTML sanitizer stored encoded, even
     * twice, comes back as the original URL. A bare {@code &copy=} query parameter is left alone.
     *
     * @param value the URL; may be null or blank
     * @return the URL with complete HTML entities decoded
     */
    public static String decodeUrlEntities(String value) {
        if (StringUtils.isBlank(value)) return value;
        String url = value;
        for (int pass = 0; pass < MAX_STRICT_PASSES; pass++) {
            String decoded = decodeCompleteEntities(url);
            if (decoded.equals(url)) break;
            url = decoded;
        }
        return url;
    }

    private static String decodeCompleteEntities(String value) {
        if (value.indexOf('&') < 0) return value;
        Matcher m = COMPLETE_ENTITY.matcher(value);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String replacement;
            if (m.group(1) != null) {
                replacement = NAMED_ENTITIES.get(m.group(1).toLowerCase(Locale.ROOT));
            } else {
                try {
                    int codePoint = m.group(2) != null ? Integer.parseInt(m.group(2)) : Integer.parseInt(m.group(3), 16);
                    // NUL and lone surrogates are left encoded: they are not characters a URL can hold.
                    boolean usable = Character.isValidCodePoint(codePoint) && codePoint != 0
                            && !(codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE);
                    replacement = usable ? new String(Character.toChars(codePoint)) : null;
                } catch (NumberFormatException e) {
                    replacement = null;
                }
            }
            m.appendReplacement(out, Matcher.quoteReplacement(replacement != null ? replacement : m.group()));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean isJson(String value) {
        String trimmed = value.trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }

    private static String sanitizeJsonString(String fieldName, String value, int depth, boolean inRichText) {
        Object json;
        try {
            json = JsonUtils.deserialize(value, Object.class);
        } catch (Exception e) {
            // Not valid JSON after all, so it is text. Only a parse failure lands here: a rejected URL
            // inside valid JSON must fail the save, not send the whole JSON through the text path.
            return inRichText ? sanitizeRichText(value) : sanitizeStrict(value);
        }
        if (json instanceof Map) {
            sanitizeMap((Map<String, Object>) json, depth + 1, inRichText);
        } else if (json instanceof List) {
            json = ensureMutableList((List<Object>) json);
            sanitizeList(fieldName, (List<Object>) json, depth + 1, inRichText);
        }
        try {
            return JsonUtils.serialize(json);
        } catch (Exception e) {
            return inRichText ? sanitizeRichText(value) : sanitizeStrict(value);
        }
    }

    private static List<Object> ensureMutableList(List<Object> list) {
        if (list.isEmpty()) return list;
        try {
            list.set(0, list.get(0)); // Test if mutable
            return list;
        } catch (UnsupportedOperationException e) {
            return new ArrayList<>(list);
        }
    }

    public static void sanitizeMap(Map<String, Object> data) {
        sanitizeMap(data, 0, false);
    }

    private static void sanitizeMap(Map<String, Object> data, int depth, boolean inRichText) {
        if (data == null || data.isEmpty() || depth > MAX_DEPTH) return;
        List<String> keys = data.keySet().stream().collect(Collectors.toList());
        for (String key : keys) {
            if (IGNORE_FIELDS.contains(key)) continue;
            boolean richText = inRichText || RICH_TEXT_FIELDS.contains(key);
            Object value = data.get(key);
            if (value instanceof String) {
                data.put(key, sanitizeField(key, (String) value, depth + 1, inRichText));
            } else if (value instanceof Map) {
                sanitizeMap((Map<String, Object>) value, depth + 1, richText);
            } else if (value instanceof List) {
                List<Object> mutableList = ensureMutableList((List<Object>) value);
                data.put(key, mutableList);
                sanitizeList(key, mutableList, depth + 1, richText);
            }
        }
    }

    private static void sanitizeList(String parentKey, List<Object> list, int depth, boolean inRichText) {
        if (list == null || list.isEmpty() || depth > MAX_DEPTH) return;
        if (IGNORE_FIELDS.contains(parentKey)) return;
        boolean richText = inRichText || RICH_TEXT_FIELDS.contains(parentKey);
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof String) {
                list.set(i, sanitizeField(parentKey, (String) item, depth + 1, richText));
            } else if (item instanceof Map) {
                sanitizeMap((Map<String, Object>) item, depth + 1, richText);
            } else if (item instanceof List) {
                List<Object> mutableSubList = ensureMutableList((List<Object>) item);
                list.set(i, mutableSubList);
                sanitizeList(parentKey, mutableSubList, depth + 1, richText);
            }
        }
    }
}
