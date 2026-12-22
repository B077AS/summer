package io.github.b077as.summer.data;

/** What the database does to a row when the row it points to is deleted. */
public enum OnDelete { RESTRICT, CASCADE, SET_NULL }
