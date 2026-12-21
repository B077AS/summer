package io.github.b077as.summer.web;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The fields and files of a form body ({@code application/x-www-form-urlencoded} or {@code multipart/form-data}). */
public final class Form {
    private final Map<String, List<String>> fields;
    private final Map<String, List<Upload>> files;

    Form(Map<String, List<String>> fields, Map<String, List<Upload>> files) {
        this.fields = fields;
        this.files = files;
    }

    public Optional<String> field(String name) { return fields(name).stream().findFirst(); }

    public List<String> fields(String name) { return fields.getOrDefault(name, List.of()); }

    public Optional<Upload> file(String name) { return files(name).stream().findFirst(); }

    public List<Upload> files(String name) { return files.getOrDefault(name, List.of()); }
}
