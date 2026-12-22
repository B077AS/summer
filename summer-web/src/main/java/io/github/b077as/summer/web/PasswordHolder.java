package io.github.b077as.summer.web;

import io.github.b077as.json.annotation.JsonIgnore;

/** Something that carries a password hash, which none of the JSON codecs ever writes. */
public interface PasswordHolder {
    /** What was stored for the password, for those who log in with one; null for the others. */
    @JsonIgnore
    default String passwordHash() { return null; }
}
