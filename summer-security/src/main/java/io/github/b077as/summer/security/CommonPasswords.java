package io.github.b077as.summer.security;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;

/** Read when first asked for. See {@code common-passwords.NOTICE.txt} for where the list comes from. */
final class CommonPasswords {
    static final Set<String> ALL = load();

    private CommonPasswords() { }

    private static Set<String> load() {
        InputStream in = CommonPasswords.class.getResourceAsStream("common-passwords.txt");
        if (in == null) throw new IllegalStateException("common-passwords.txt is not in the jar");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
