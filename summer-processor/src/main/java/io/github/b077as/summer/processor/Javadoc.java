package io.github.b077as.summer.processor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The parts of a comment that describe an API: the text, {@code @param}, {@code @return} and {@code @throws}. */
record Javadoc(String summary, String description, String text, Map<String, String> params, String returns, List<Thrown> thrown) {

    /** @param when may be empty, and may start with a status such as {@code 503} */
    record Thrown(String type, String when) { }

    private static final Pattern INLINE = Pattern.compile("\\{@(code|literal|link|linkplain|value)\\s+((?:[^{}]++|\\{[^{}]*+})*+)}");
    private static final Pattern SENTENCE = Pattern.compile("[.!?](?=\\s|$)");

    static Javadoc parse(String comment) {
        Map<String, String> params = new LinkedHashMap<>();
        List<Thrown> thrown = new ArrayList<>();
        String returns = null;
        StringBuilder main = new StringBuilder();
        List<String> tags = new ArrayList<>();
        for (String line : (comment == null ? "" : comment).split("\n", -1)) {
            String text = line.startsWith(" ") ? line.substring(1) : line;
            if (text.stripLeading().startsWith("@")) tags.add(text.strip());
            else if (tags.isEmpty()) main.append(text.stripTrailing()).append('\n');
            else tags.set(tags.size() - 1, tags.getLast() + " " + text.strip());
        }
        for (String tag : tags) {
            String[] words = tag.split("\\s+", 2);
            String rest = words.length > 1 ? words[1].strip() : "";
            switch (words[0]) {
                case "@param" -> {
                    String[] named = rest.split("\\s+", 2);
                    if (named.length == 2) params.put(named[0], plain(named[1]));
                }
                case "@return" -> returns = plain(rest);
                case "@throws", "@exception" -> {
                    String[] named = rest.split("\\s+", 2);
                    if (!named[0].isEmpty()) thrown.add(new Thrown(named[0], named.length == 2 ? plain(named[1]) : ""));
                }
                default -> { }
            }
        }
        String text = plain(main.toString());
        int end = text.indexOf("\n\n");
        String first = end < 0 ? text : text.substring(0, end);
        Matcher sentence = SENTENCE.matcher(first);
        int cut = sentence.find() ? sentence.end() : first.length();
        String summary = text.substring(0, cut).replace('\n', ' ').strip();
        if (summary.endsWith(".")) summary = summary.substring(0, summary.length() - 1);
        String description = text.substring(cut).strip();
        return new Javadoc(summary.isEmpty() ? null : summary, description.isEmpty() ? null : description,
                text.isEmpty() ? null : text, params, returns, thrown);
    }

    /** Markdown, more or less, from the little HTML and the inline tags people write. */
    private static String plain(String text) {
        Matcher m = INLINE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String inner = m.group(2).strip();
            String kind = m.group(1);
            if (kind.startsWith("link")) {
                int space = inner.indexOf(' ');
                inner = space > 0 && !inner.substring(0, space).contains("(") ? inner.substring(space + 1) : inner.replace('#', '.');
                if (inner.startsWith(".")) inner = inner.substring(1);
            }
            m.appendReplacement(out, Matcher.quoteReplacement("`" + inner + "`"));
        }
        m.appendTail(out);
        return out.toString().replaceAll("(?i)<p\\s*/?>", "\n\n").replaceAll("(?i)<li>", "- ").replaceAll("(?i)</?(p|ul|ol|li|pre|b|i|em|strong)\\s*>", "")
                .replaceAll("\n{3,}", "\n\n").strip();
    }
}
