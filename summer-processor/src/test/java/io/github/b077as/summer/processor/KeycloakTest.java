package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Against a real Keycloak, when one is named: {@code -Dsummer.test.keycloak=http://127.0.0.1:58080} with the admin user
 * {@code admin}/{@code admin}. The test makes its own realm.
 */
@EnabledIfSystemProperty(named = "summer.test.keycloak", matches = ".+")
class KeycloakTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; import io.github.b077as.summer.starter.*; ";

    private final HttpClient http = HttpClient.newHttpClient();
    private final String keycloak = System.getProperty("summer.test.keycloak");

    /** Keeps what it is given and sends all of it back, as a browser on localhost does with Secure cookies. */
    private final class Browser {
        private final Map<String, String> cookies = new LinkedHashMap<>();

        HttpResponse<String> get(String url) throws Exception { return send(HttpRequest.newBuilder(URI.create(url))); }

        HttpResponse<String> post(String url, String form) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)));
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            if (!cookies.isEmpty()) {
                request.header("Cookie", String.join("; ", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList()));
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            for (String set : response.headers().allValues("Set-Cookie")) {
                String pair = set.split(";", 2)[0];
                int at = pair.indexOf('=');
                if (pair.length() == at + 1) cookies.remove(pair.substring(0, at));
                else cookies.put(pair.substring(0, at), pair.substring(at + 1));
            }
            return response;
        }
    }

    private static String enc(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private static String member(String json, String name) {
        var found = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(json);
        assertTrue(found.find(), name + " in " + json);
        return found.group(1);
    }

    private String token(String realm, String form) throws Exception {
        var response = new Browser().post(keycloak + "/realms/" + realm + "/protocol/openid-connect/token", form);
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private String createRealm(int port) throws Exception {
        String realm = "summer" + System.nanoTime();
        String admin = member(token("master", "grant_type=password&client_id=admin-cli&username=admin&password=admin"), "access_token");
        String client = "\"redirectUris\":[\"http://127.0.0.1:" + port + "/login/openid/callback\"],\"standardFlowEnabled\":true,"
                + "\"directAccessGrantsEnabled\":true,\"attributes\":{\"pkce.code.challenge.method\":\"S256\"}";
        String audience = "\"protocolMappers\":[{\"name\":\"api\",\"protocol\":\"openid-connect\",\"protocolMapper\":\"oidc-audience-mapper\","
                + "\"config\":{\"included.custom.audience\":\"shop-api\",\"access.token.claim\":\"true\",\"id.token.claim\":\"false\"}}]";
        String body = "{\"realm\":\"" + realm + "\",\"enabled\":true,\"roles\":{\"realm\":[{\"name\":\"admin\"}]},\"clients\":["
                + "{\"clientId\":\"shop\",\"publicClient\":false,\"secret\":\"s3cr:t &+%more\"," + client + "," + audience + "},"
                + "{\"clientId\":\"spa\",\"publicClient\":true," + client + "}],"
                + "\"users\":[{\"username\":\"ann\",\"enabled\":true,\"email\":\"ann@example.com\",\"emailVerified\":true,"
                + "\"firstName\":\"Ann\",\"lastName\":\"Lee\",\"realmRoles\":[\"admin\"],"
                + "\"credentials\":[{\"type\":\"password\",\"value\":\"secret\",\"temporary\":false}]}]}";
        var created = http.send(HttpRequest.newBuilder(URI.create(keycloak + "/admin/realms")).header("Authorization", "Bearer " + admin)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, created.statusCode(), created.body());
        return realm;
    }

    @SuppressWarnings("try")   // the application only has to be running
    @Test void logsInThroughKeycloakAndAcceptsItsTokens() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        String realm = createRealm(port);
        String issuer = keycloak + "/realms/" + realm;
        String app = "http://127.0.0.1:" + port;
        Compile c = new Compile(dir.resolve("kc")).sources("t",
                IMPORTS + "@App @Use({OpenIdLogin.class, TrustedIssuer.class, ServerModule.class}) public class Main { }",
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.id(); }"
                        + " @Get(\"/admin\") @Allow(\"admin\") String admin() { return \"admin\"; } }",
                IMPORTS + "@Component public class Store implements UserStore, OpenIdUsers {"
                        + " public Optional<User> byId(String id) { return Optional.of(User.of(id)); }"
                        + " public Optional<User> byLogin(String login) { return Optional.empty(); }"
                        + " public Optional<User> byIdentity(Map<String, Object> claims) {"
                        + "   return Optional.of(User.of(\"local-\" + claims.get(\"preferred_username\"))); } }").expectSuccess();
        for (String[] client : new String[][]{{"shop", "s3cr:t &+%more"}, {"spa", ""}}) {
            try (Container running = c.app("t.MainWiring").property("server.port", String.valueOf(port))
                    .property("security.openid.issuer", issuer).property("security.openid.client-id", client[0])
                    .property("security.openid.client-secret", client[1])
                    .property("security.issuer.url", issuer).property("security.issuer.audience", "shop-api")
                    .property("security.issuer.roles-claim", "realm_access.roles").start()) {
                Browser browser = new Browser();
                var away = browser.get(app + "/login/openid?next=%2Fme");
                assertEquals(303, away.statusCode(), away.body());
                var form = browser.get(away.headers().firstValue("Location").orElseThrow());
                assertEquals(200, form.statusCode(), form.body());
                var action = Pattern.compile("action=\"([^\"]+)\"").matcher(form.body());
                assertTrue(action.find(), form.body());
                var answered = browser.post(action.group(1).replace("&amp;", "&"), "username=ann&password=secret&credentialId=");
                assertEquals(302, answered.statusCode(), answered.body());
                var done = browser.get(answered.headers().firstValue("Location").orElseThrow());
                assertEquals(303, done.statusCode(), client[0] + " " + done.body());
                assertEquals("/me", done.headers().firstValue("Location").orElseThrow());
                assertEquals("local-ann", browser.get(app + "/me").body());

                if (client[1].isEmpty()) continue;
                String tokens = token(realm, "grant_type=password&scope=openid&username=ann&password=secret&client_id=shop&client_secret="
                        + enc(client[1]));
                String access = member(tokens, "access_token");
                var me = http.send(HttpRequest.newBuilder(URI.create(app + "/admin")).header("Authorization", "Bearer " + access).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, me.statusCode(), me.body());
                // the ID token is for the client, not for the API
                var id = http.send(HttpRequest.newBuilder(URI.create(app + "/me")).header("Authorization", "Bearer " + member(tokens, "id_token"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(401, id.statusCode(), id.body());
            }
        }
    }
}
