package io.github.b077as.summer.mail;

import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.scheduler.Job;
import io.github.b077as.summer.scheduler.OneShot;
import io.github.b077as.summer.scheduler.Retry;

import java.sql.Connection;

/**
 * {@code @Use({Outbox.class, Scheduler.class})}, with {@code scheduler.store=database}: mail that is stored before it is sent, so that neither a
 * restart nor a mail server that is away loses it. It is tried seven times over about half an hour, then stays listed as a
 * failed job. In a cluster any instance may send it; a crash just after the server took it sends it a second time.
 */
@Job("summer-mail")
@Retry(times = 6, after = "30s")
@Use(Mailer.class)
public class Outbox extends OneShot<Letter> {
    private final Mailer mailer;

    public Outbox(Mailer mailer) { this.mailer = mailer; }

    /** Stores it to be sent right away, and returns its {@code Message-ID}. In a {@code @Tx} it goes out only if that commits. */
    public String send(Mail mail) {
        Letter letter = mailer.stored(mail);
        now(letter.id(), letter);
        return letter.id();
    }

    /** The same through a connection of yours, whose transaction you run yourself. Needs the database store. */
    public String send(Mail mail, Connection connection) {
        Letter letter = mailer.stored(mail);
        with(connection).now(letter.id(), letter);
        return letter.id();
    }

    @Override public void run(Letter letter) { mailer.deliver(letter); }
}
