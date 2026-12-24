package io.github.b077as.summer.pages;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * For generated code: the application's messages. Which languages exist was settled at build time, so nothing a request
 * says is ever part of a file name.
 */
public final class PageBundle {
    private final Class<?> owner;
    private final boolean present;
    private final Set<String> languages;
    private final Map<String, Properties> loaded = new ConcurrentHashMap<>();

    private PageBundle(Class<?> owner, boolean present, Set<String> languages) {
        this.owner = owner;
        this.present = present;
        this.languages = languages;
    }

    public static PageBundle of(Class<?> owner, boolean present, String... languages) {
        return new PageBundle(owner, present, Set.copyOf(Arrays.asList(languages)));
    }

    boolean translated() { return !languages.isEmpty(); }

    /**
     * The language of a request: a cookie named {@code lang} if it names one there is, else the first of
     * {@code Accept-Language} that is there. {@code messages.properties} is English.
     */
    Locale choose(String cookie, String header) {
        if (cookie != null) {
            Locale chosen = known(cookie);
            if (chosen != null) return chosen;
        }
        if (header != null && header.length() <= 500) {
            try {
                for (Locale.LanguageRange range : Locale.LanguageRange.parse(header)) {
                    Locale chosen = range.getWeight() == 0 ? null : known(range.getRange());
                    if (chosen != null) return chosen;
                }
            } catch (IllegalArgumentException notALanguageList) {
                // the default language it is
            }
        }
        return Locale.ENGLISH;
    }

    private Locale known(String tag) {
        Locale locale = locale(tag);
        if (locale != null) {
            String language = locale.getLanguage();
            return language.equals("en") || languages.contains(language)
                    || languages.contains(language + "_" + locale.getCountry()) ? locale : null;
        }
        // a language the JDK knows nothing of, but the application has
        String language = tag.strip().split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
        return languages.contains(language) ? Locale.of(language) : null;
    }

    /** Made on first use, since it takes some milliseconds. */
    private static final class Known {
        static final Map<String, Locale> LOCALES = new HashMap<>();

        static {
            for (Locale l : Locale.getAvailableLocales()) {
                if (l.getVariant().isEmpty() && !l.hasExtensions() && !l.getLanguage().isEmpty()) LOCALES.put(l.toLanguageTag().toLowerCase(Locale.ROOT), l);
            }
        }
    }

    /**
     * The nearest locale the JDK has, or null. Never one made of what a request says: the JDK keeps what it finds out about
     * each locale it is asked for, and there are endless ones to ask for.
     */
    static Locale locale(String tag) {
        if (tag.length() > 100) return null;
        String[] parts = tag.strip().toLowerCase(Locale.ROOT).split("[-_]");
        for (int length = Math.min(3, parts.length); length > 0; length--) {
            Locale found = Known.LOCALES.get(String.join("-", Arrays.asList(parts).subList(0, length)));
            if (found != null) return found;
        }
        return null;
    }

    /** The text of a key in a language, or the default one, or null. */
    String get(Locale locale, String key) {
        for (String language : List.of(locale.getLanguage() + "_" + locale.getCountry(), locale.getLanguage())) {
            if (!languages.contains(language)) continue;
            String found = load("messages_" + language + ".properties").getProperty(key);
            if (found != null) return found;
        }
        return present ? load("messages.properties").getProperty(key) : null;
    }

    private Properties load(String file) {
        return loaded.computeIfAbsent(file, name -> {
            Properties out = new Properties();
            try (InputStream in = owner.getResourceAsStream("/" + name)) {
                if (in == null) throw new IllegalStateException(name + " was there at build time and is not now");
                out.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return out;
        });
    }
}
