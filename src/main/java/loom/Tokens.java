package loom;

import java.util.ArrayList;
import java.util.List;

/** Lowercase Unicode words, with one token per Han character. No locale or regex state. */
final class Tokens {
    private Tokens() {}

    static List<String> split(String value) {
        List<String> out = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        for (int at = 0; at < value.length();) {
            int cp = value.codePointAt(at);
            at += Character.charCount(cp);
            boolean han = cp >= 128 && Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
            if (!han && Character.isLetterOrDigit(cp)) {
                word.appendCodePoint(Character.toLowerCase(cp));
            } else {
                if (word.length() > 0) {
                    out.add(word.toString());
                    word.setLength(0);
                }
                if (han) out.add(Character.toString(cp));
            }
        }
        if (word.length() > 0) out.add(word.toString());
        return out;
    }
}
