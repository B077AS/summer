package io.github.b077as.summer.web;

/** One file of a {@code multipart/form-data} body, held in memory (the size is bounded by {@code server.max-body-bytes}). */
public final class Upload {
    private final String name;
    private final String filename;
    private final String contentType;
    private final byte[] bytes;

    Upload(String name, String filename, String contentType, byte[] bytes) {
        this.name = name;
        this.filename = filename;
        this.contentType = contentType;
        this.bytes = bytes;
    }

    /** The form field. */
    public String name() { return name; }

    /** The client's file name without any directory. It is still client input: never build a path from it. */
    public String filename() { return filename; }

    /** What the client claims the content is. */
    public String contentType() { return contentType; }

    public byte[] bytes() { return bytes; }

    public int size() { return bytes.length; }
}
