package io.github.b077as.summer.mail;

import java.net.IDN;
import java.util.regex.Pattern;

/**
 * One mailbox, {@code ann@example.com} or {@code Ann Lee <ann@example.com>}. Read strictly: what goes into a command or a
 * header can hold no line break, bracket or second address.
 */
record Address(String name, String mailbox, boolean international) {
    private static final Pattern ATOM = Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~\\-\\u0080-\\uFFFF]+(\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~\\-\\u0080-\\uFFFF]+)*");
    private static final Pattern DOMAIN = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9\\-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9\\-]*[A-Za-z0-9])?)*");

    static Address of(String text) {
        if (text == null) throw bad();
        for (int i = 0; i < text.length(); i++) if (Character.isISOControl(text.charAt(i)) || text.charAt(i) == '\u2028' || text.charAt(i) == '\u2029') throw bad();
        String name = "";
        String mailbox = text.strip();
        if (mailbox.endsWith(">")) {
            int open = mailbox.lastIndexOf('<');
            if (open < 0) throw bad();
            name = mailbox.substring(0, open).strip();
            mailbox = mailbox.substring(open + 1, mailbox.length() - 1);
            if (name.length() > 1 && name.startsWith("\"") && name.endsWith("\"")) name = name.substring(1, name.length() - 1);
        }
        if (name.indexOf('<') >= 0 || name.indexOf('>') >= 0) throw bad();     // two addresses in one
        int at = mailbox.lastIndexOf('@');
        if (at < 1 || mailbox.length() > 320) throw bad();      // before IDN, which has an exception of its own for a very long domain
        String local = mailbox.substring(0, at);
        String domain;
        try {
            domain = IDN.toASCII(mailbox.substring(at + 1), IDN.ALLOW_UNASSIGNED);
        } catch (IllegalArgumentException e) {
            throw bad();
        }
        if (local.length() > 64 || domain.length() > 253 || !ATOM.matcher(local).matches() || !DOMAIN.matcher(domain).matches()) throw bad();
        return new Address(name, local + "@" + domain, local.chars().anyMatch(c -> c > 126));
    }

    /** The address itself is left out of the message: this ends up in logs. */
    private static IllegalArgumentException bad() {
        return new IllegalArgumentException("not an e-mail address: write ann@example.com or Ann Lee <ann@example.com>");
    }

    String domain() { return mailbox.substring(mailbox.lastIndexOf('@') + 1); }
}
