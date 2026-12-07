package io.github.gmshield.shared.service;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;

/**
 * The {@code Content-Disposition} of a file the backend hands over as a download: an artifact export (Story 5.7) and a
 * material's original (Story 8.6). It lives in {@code shared.service}, the one part of {@code shared} other modules may
 * use, so every download names its file the same way.
 */
public final class ContentDispositions {

    /** RFC 5987's attr-char beside letters and digits: kept as they are in {@code filename*}. */
    private static final String ATTR_CHAR = "!#$&+-.^_`|~";

    private ContentDispositions() {
    }

    /**
     * {@code Content-Disposition} for an attachment named {@code name} (RFC 6266): {@code filename} its ASCII form
     * (accents dropped, anything else outside printable ASCII, a quote, a backslash or a percent sign as {@code _})
     * for old clients, and {@code filename*} the UTF-8 name, percent-encoded (RFC 5987).
     */
    public static String attachment(String name) {
        String ascii = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        StringBuilder fallback = new StringBuilder(ascii.length());
        ascii.codePoints().forEach(c -> fallback.append(c >= 0x20 && c < 0x7F && c != '"' && c != '\\' && c != '%'
                ? (char) c : '_'));
        StringBuilder encoded = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || ATTR_CHAR.indexOf(c) >= 0) {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encoded;
    }
}
