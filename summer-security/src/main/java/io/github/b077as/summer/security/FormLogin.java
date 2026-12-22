package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Form;
import io.github.b077as.summer.web.Post;
import io.github.b077as.summer.web.Unauthorized;

import java.util.regex.Pattern;

/**
 * {@code @Use(FormLogin.class)} adds {@code POST /login} (form fields {@code login}, {@code password} and optionally
 * {@code next}) and {@code POST /logout}. The login page is the application's own. A browser is sent on to {@code next} or
 * {@code /}, and back to {@code /login?error} when wrong; other clients get 204 or 401. It needs a {@link UserStore}.
 */
@Controller
@Use(Sessions.class)
public class FormLogin {
    /** A path on this site: not {@code //host}, not {@code /\host}, nothing a browser would read as another site. */
    private static final Pattern LOCAL = Pattern.compile("/(?![/\\\\])[\\x21-\\x5b\\x5d-\\x7e]*");

    private final Sessions sessions;

    public FormLogin(Sessions sessions) {
        this.sessions = sessions;
    }

    @Post("/login") @Public
    public void login(Form form, Client client, Request request, Response response) {
        String accept = request.headers().first("Accept");
        boolean browser = accept != null && accept.contains("text/html");
        try {
            sessions.login(form.field("login").orElse(""), form.field("password").orElse(""), client);
        } catch (Unauthorized e) {
            if (!browser) throw e;
            response.status(Status.SEE_OTHER).setHeader("Location", "/login?error");
            return;
        }
        if (browser) {
            String next = form.field("next").filter(n -> LOCAL.matcher(n).matches()).orElse("/");
            response.status(Status.SEE_OTHER).setHeader("Location", next);
        } else {
            response.status(Status.NO_CONTENT);
        }
    }

    @Post("/logout") @Public
    public void logout(Request request, Response response) {
        sessions.logout();
        String accept = request.headers().first("Accept");
        if (accept != null && accept.contains("text/html")) response.status(Status.SEE_OTHER).setHeader("Location", "/");
        else response.status(Status.NO_CONTENT);
    }
}
