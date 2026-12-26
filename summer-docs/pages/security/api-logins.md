---
title: Tokens, keys and other logins
group: Security
position: 430
description: "Logins for apps and programs: tokens, API keys, Basic and certificates, or a login with Google or Keycloak."
---

Not everybody comes with a browser. Take what fits, and add it to your modules. You can have several at once.

| Add | For | You write |
|---|---|---|
| `FormLogin.class` | people with a browser | `UserStore`, a [login page](login.md) |
| `TokenLogin.class` | your mobile app | `UserStore` |
| `ApiKeys.class` | other programs | `ApiKeyStore` |
| `OpenIdLogin.class` | "Log in with Google" | `OpenIdUsers`, `UserStore` |
| `TrustedIssuer.class` | tokens from Keycloak, Auth0 and the like | nothing |
| `BasicAuth.class` | simple tools and scripts | `UserStore` |
| `CertificateAuth.class` | machines with a certificate | `CertificateUsers` |

Your routes stay the same: `@Allow`, `@Can` and `Auth.user()` work with all of them.

All but the certificates want HTTPS. On `localhost` it works without.

## Tokens for your app

`TokenLogin` has three routes, which take form fields:

| Route | Fields | Gives |
|---|---|---|
| `POST /token` | `login`, `password`, and `code` with a second factor | both tokens |
| `POST /token/refresh` | `refresh_token` | two new ones |
| `POST /token/revoke` | `refresh_token` | logs out |

The app sends the access token with each request:

```text
Authorization: Bearer eyJhbGciOi...
```

It works for 5 minutes. Then the app gets a new pair with the refresh token. Each refresh token works once. If an old one is used again, somebody has a copy, and the login ends.

```properties
security.jwt.secret=${JWT_SECRET}
security.store=database
```

Without a secret, a new one is made at each start, and `security.store` keeps the refresh tokens over a restart.

## API keys

For programs that call you. Make a key, show it once, and keep only its hash:

```java Partner.java
public record Partner(String id, Set<String> permissions) implements User {
}
```

```java Partners.java
@Component
public class Partners implements ApiKeyStore {
    private final Map<String, Partner> byHash = new ConcurrentHashMap<>();

    public String add(String name) {
        ApiKeys.Key key = ApiKeys.generate();
        byHash.put(key.hash(), new Partner(name, Set.of("order:read")));
        return key.key();
    }

    @Override
    public Optional<Partner> byKeyHash(String hash) {
        return Optional.ofNullable(byHash.get(hash));
    }
}
```

The program sends it as `X-API-Key`. To take a key away from somebody, delete its hash.

## Log in with Google, Microsoft or Keycloak

```properties
security.openid.issuer=https://accounts.google.com
security.openid.client-id=...
security.openid.client-secret=${GOOGLE_SECRET}
security.openid.redirect-uri=https://example.com/login/openid/callback
```

You get the id and the secret from the provider, where you also enter the last address. A link to `/login/openid` starts the login.

You say who that is in your application, and make an account the first time:

```java Member.java
public record Member(String id, String email) implements User {
}
```

```java Members.java
@Component
public class Members implements OpenIdUsers, UserStore {
    private final Map<String, Member> members = new ConcurrentHashMap<>();

    @Override
    public Optional<Member> byIdentity(Map<String, Object> claims) {
        String id = claims.get("iss") + " " + claims.get("sub");
        return Optional.of(members.computeIfAbsent(id, key -> new Member(key, String.valueOf(claims.get("email")))));
    }

    @Override
    public Optional<Member> byId(String id) {
        return Optional.ofNullable(members.get(id));
    }

    @Override
    public Optional<Member> byLogin(String login) {
        return Optional.empty();
    }
}
```

> [!WARNING]
> Recognize people by `iss` and `sub` together, not by their mail address. An address can belong to somebody else later.

After that it is an ordinary session.

This was tried with Keycloak 26. Others follow the same standard, but have not been tried yet.

## Tokens from somebody else

If a server such as Keycloak gives out the tokens and your application only checks them:

```properties
security.issuer.url=https://login.example.com/realms/shop
security.issuer.audience=shop-api
security.issuer.roles-claim=realm_access.roles
```

The scopes in the token are permissions for `@Can`. If you want your own users instead, write an `IssuerUsers`.

## Basic

`BasicAuth` is what browsers and `curl -u` can do by themselves: the password comes with every request. It is good for a small tool. Users with a second factor cannot use it.

## Certificates

The server asks the client for a certificate, and `CertificateUsers` says who that is:

```java Machines.java
@Component
public class Machines implements CertificateUsers {

    @Override
    public Optional<User> byCertificate(java.security.cert.X509Certificate certificate) {
        return Optional.of(User.of(certificate.getSubjectX500Principal().getName(), "machine"));
    }
}
```

```properties
server.tls.client-auth=want
server.tls.trust-certificates=our-company.pem
```

HTTPS has to end in your application, and not at a proxy.
