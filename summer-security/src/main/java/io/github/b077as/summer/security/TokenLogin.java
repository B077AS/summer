package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Form;
import io.github.b077as.summer.web.Post;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code @Use(TokenLogin.class)} adds {@code POST /token} (form fields {@code login}, {@code password} and, with a second
 * factor enrolled, {@code code}),
 * {@code POST /token/refresh} and {@code POST /token/revoke} (field {@code refresh_token}). See {@link Tokens}.
 */
@Controller
@Use(Tokens.class)
public class TokenLogin {
    private final Tokens tokens;

    private final Https https;

    public TokenLogin(Tokens tokens, Https https) {
        this.tokens = tokens;
        this.https = https;
    }

    @Post("/token") @Public
    public Map<String, Object> token(Form form, Request request, Response response) {
        return answer(response, tokens.login(form.field("login").orElse(""), form.field("password").orElse(""),
                form.field("code").orElse(null), request));
    }

    @Post("/token/refresh") @Public
    public Map<String, Object> refresh(Form form, Request request, Response response) {
        https.check(request);
        return answer(response, tokens.refresh(form.field("refresh_token").orElse("")));
    }

    /** A map, so that whichever JSON library the application uses, the names are those of OAuth. */
    private static Map<String, Object> answer(Response response, Tokens.Issued issued) {
        response.setHeader("Cache-Control", "no-store");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", issued.accessToken());
        body.put("token_type", issued.tokenType());
        body.put("expires_in", issued.expiresIn());
        body.put("refresh_token", issued.refreshToken());
        return body;
    }

    @Post("/token/revoke") @Public
    public void revoke(Form form, Request request, Response response) {
        https.check(request);
        tokens.revoke(form.field("refresh_token").orElse(""));
        response.status(Status.NO_CONTENT);
    }
}
