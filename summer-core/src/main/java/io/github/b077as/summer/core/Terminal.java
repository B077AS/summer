package io.github.b077as.summer.core;

import java.util.Map;

/** Whether somebody is watching what the program prints, and in how many colors. */
public final class Terminal {
    enum Colors { NONE, SOME, ALL }

    private Terminal() { }

    /** False for a file, a pipe and a log collector, for a terminal that would print the codes, and where {@code NO_COLOR} is set. */
    public static boolean hasColors() {
        return isWatched() && colors(System.getenv(), System.getProperty("os.name"), isIntelliJ()) != Colors.NONE;
    }

    static boolean isWatched() { return System.console() != null && System.console().isTerminal() || isIntelliJ(); }

    /** Its Run window is a pipe to the program, but shows colors. Its Terminal window is a real one. */
    static boolean isIntelliJ() {
        return System.getenv("IDEA_INITIAL_DIRECTORY") != null && System.getenv("TERMINAL_EMULATOR") == null
                || ClassLoader.getSystemResource("com/intellij/rt/execution/application/AppMainV2.class") != null;
    }

    static Colors colors(Map<String, String> env, String os, boolean intelliJ) {
        String term = env.getOrDefault("TERM", ""), colors = env.getOrDefault("COLORTERM", "");
        if (!env.getOrDefault("NO_COLOR", "").isEmpty() || term.equals("dumb")) return Colors.NONE;
        if (intelliJ || env.containsKey("WT_SESSION") || colors.equals("truecolor") || colors.equals("24bit")
                || env.getOrDefault("TERMINAL_EMULATOR", "").startsWith("JetBrains")) return Colors.ALL;
        // the old Windows console prints the codes instead of obeying them
        if (os.startsWith("Windows") && env.getOrDefault("ConEmuANSI", "").equals("ON")) return Colors.SOME;
        return term.isEmpty() ? Colors.NONE : Colors.SOME;
    }
}
