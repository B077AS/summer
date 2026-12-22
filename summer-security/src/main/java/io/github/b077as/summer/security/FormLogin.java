package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Form;
import io.github.b077as.summer.web.Post;
import io.github.b077as.summer.web.Unauthorized;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@code @Use(FormLogin.class)} adds {@code POST /login} (form fields {@code login}, {@code password} and optionally
 * {@code next} and {@code remember}, a checkbox to stay logged in) and {@code POST /logout}. It needs a {@link UserStore}.
 * <p>
 * The login page is the application's own, at {@code security.login.page} ({@code /login}), and open without saying so. A
 * browser that asks for a protected page is sent there with {@code ?next=}; a form there without an {@code action} posts
 * that back. After logging in it goes on to {@code next} or {@code /}, and back to the page with {@code ?error} when wrong.
 * Other clients get 204 or 401.
 * <p>
 * With {@link Totp} and a second factor enrolled, {@code /login} gives no session: it answers 202, and a browser is sent to
 * the login page with {@code ?code}, whose form posts the field {@code code} (and {@code next}) to {@code /login/code}.
 */
@Controller
@Use(Sessions.class)
public class FormLogin implements Filter, LoginPage {
    /** A path on this site: not {@code //host}, not {@code /\host}, nothing a browser would read as another site. */
    private static final Pattern LOCAL = Pattern.compile("/(?![/\\\\])[\\x21-\\x5b\\x5d-\\x7e]*");

    private final Sessions sessions;

    private final String page;

    public FormLogin(Sessions sessions, @Config("security.login.page") @Default("/login") String page) {
        this.sessions = sessions;
        if (!page.isEmpty() && !LOCAL.matcher(page).matches()) {
            throw new IllegalArgumentException("security.login.page is a path on this site, such as /login: " + page);
        }
        this.page = page;
    }

    @Override public String loginPage() { return page; }

    /** A person with a browser is better served by the login page than by a bare 401. */
    @Override public void filter(Exchange exchange, Next next) throws Exception {
        next.proceed();
        Request request = exchange.request();
        Response response = exchange.response();
        if (page.isEmpty() || response.status() != Status.UNAUTHORIZED.code() || !browser(request)
                || request.method() != Method.GET && request.method() != Method.HEAD) {
            return;
        }
        response.status(Status.SEE_OTHER).body((byte[]) null)
                .setHeader("Location", page + "?next=" + URLEncoder.encode(request.target(), StandardCharsets.UTF_8));
    }

    private static boolean browser(Request request) {
        String accept = request.headers().first("Accept");
        return accept != null && accept.contains("text/html");
    }

    @Post("/login") @Public
    public void login(Form form, Optional<String> next, Client client, Request request, Response response) {
        String wanted = form.field("next").or(() -> next).filter(n -> LOCAL.matcher(n).matches()).orElse(null);
        User user;
        try {
            boolean stay = form.field("remember").filter(v -> !v.equals("false")).isPresent();
            user = sessions.login(form.field("login").orElse(""), form.field("password").orElse(""), client, stay);
        } catch (SecondFactorRequired e) {
            if (browser(request) && !page.isEmpty()) sendBack(response, "?code", wanted);
            else response.status(Status.ACCEPTED);
            return;
        } catch (Unauthorized e) {
            if (!browser(request) || page.isEmpty()) throw e;
            sendBack(response, "?error", wanted);
            return;
        }
        loggedIn(user, wanted, request, response);
    }

    @Post("/login/code") @Public
    public void code(Form form, Optional<String> next, Client client, Request request, Response response) {
        String wanted = form.field("next").or(() -> next).filter(n -> LOCAL.matcher(n).matches()).orElse(null);
        User user;
        try {
            user = sessions.loginCode(form.field("code").orElse(""), client);
        } catch (Unauthorized e) {
            if (!browser(request) || page.isEmpty()) throw e;
            sendBack(response, "?code&error", wanted);
            return;
        }
        loggedIn(user, wanted, request, response);
    }

    private void sendBack(Response response, String query, String next) {
        response.status(Status.SEE_OTHER).setHeader("Location",
                page + query + (next == null ? "" : "&next=" + URLEncoder.encode(next, StandardCharsets.UTF_8)));
    }

    private void loggedIn(User user, String wanted, Request request, Response response) {
        if (!browser(request)) {
            response.status(Status.NO_CONTENT);
            return;
        }
        String enrol = sessions.enrolPage(user);
        response.status(Status.SEE_OTHER).setHeader("Location", enrol != null ? enrol : wanted == null ? "/" : wanted);
    }

    @Post("/logout") @Public
    public void logout(Request request, Response response) {
        sessions.logout();
        if (browser(request)) response.status(Status.SEE_OTHER).setHeader("Location", "/");
        else response.status(Status.NO_CONTENT);
    }
}
