---
title: React and Vue
group: Web
position: 160
description: A React or Vue front end on Summer, as one application or two. Vite, login, TypeScript types and deploying.
---

Your front end talks to Summer through ordinary [routes](routes.md) that answer [JSON](json.md). The examples use [Vite](https://vite.dev), which both React and Vue projects are
made with. Keep the front end in a folder `web/` beside the `pom.xml`, and start the addresses of your routes with `/api`, so that they cannot clash with those of the front end.

```java InfoController.java
@Controller("/api/info")
public class InfoController {

    @Get
    @Public
    Info info() {
        return new Info("My shop", Optional.empty());
    }
}
```

```java Info.java
public record Info(String name, Optional<String> notice) {
}
```

## While you develop

Run the application as usual, and `npm run dev` in `web/`. Vite passes on to Summer what is not its own:

```js
// web/vite.config.js
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react' // or vue

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/login': 'http://localhost:8080',
      '/logout': 'http://localhost:8080',
    },
  },
  build: { outDir: '../src/main/resources/static', emptyOutDir: true },
})
```

The browser sees one address, so there is nothing to set up for CORS.

For a [WebSocket](live-updates.md), write the entry in full. Summer lets only its own address open one, so the proxy has to leave `Host` as it is, which this form does:

```js
'/ws': { target: 'http://localhost:8080', ws: true },
```

## One application

`npm run build` puts the front end into `src/main/resources/static` (the `outDir` above), and `mvn package` packs it into the jar. Then add one line:

```properties
web.spa=true
```

`emptyOutDir` removes everything in that folder first. Keep nothing else there, and leave it out of Git.

With it:

- **Addresses of the front end work.** Somebody who opens or reloads `/users/5` gets `index.html`, and your router takes over. This is only for a browser going to an address: `fetch`
  still gets an error (404, or 401 without a login), and so does a file that is not there. An address with a dot in its last part, such as `/users/john.doe`, counts as a file.
- **The front end is public,** also with [`summer-security`](../security/login.md). Your routes still need what they say. To close some files, give their address a
  [rule](../security/permissions.md#whole-areas).
- **Files in `assets/` are kept by the browser for a year.** Vite puts a number in their names which changes with the content. Do not put files of your own into `web/public/assets/`,
  which keep their name. For other tools, say which folders are like that: `web.static.immutable=/static/**`.

Static files are sent compressed, with or without `web.spa`. If your build makes `.br` or `.gz` files beside them, those are sent.

After a new version, a page that is still open may ask for a file which is gone. Load the page again then:

```js
window.addEventListener('vite:preloadError', () => window.location.reload())
```

## Two applications

The front end is on a server of its own, such as `https://app.example.com`, and Summer on `https://api.example.com`:

```properties
web.cors.origins=https://app.example.com
web.cors.credentials=true
```

`credentials` lets that site's scripts call with the login cookie, and act for the user. Name only sites of your own. In JavaScript:

```js
fetch('https://api.example.com/api/orders', { credentials: 'include' })
```

The cookie only travels between addresses of the same domain, as here. If yours are different, such as `myshop.com` and `myshop-api.net`, use
[tokens](../security/api-logins.md#tokens-for-your-app). For a WebSocket from another address, override [`allowOrigin`](live-updates.md#who-may-connect).

## Login

[`FormLogin`](../security/login.md) takes form fields, and answers a script with 204 or 401:

```js
const response = await fetch('/login', { method: 'POST', body: new URLSearchParams({ login, password }) })
if (response.ok) { /* logged in */ }

await fetch('/logout', { method: 'POST' })
```

The browser keeps the cookie and sends it along by itself. Your scripts cannot read it, so a script that somebody slips into your page cannot steal it. Do not keep tokens in
`localStorage`, where it can. There are no CSRF tokens to send.

A route says who is logged in. Without a login it answers 401:

```java MeController.java
@Controller("/api/me")
public class MeController {

    @Get
    @Allow
    Me me() {
        return new Me(Auth.id());
    }
}
```

```java Me.java
public record Me(String id) {
}
```

## TypeScript types

With [`summer-openapi`](api-description.md), the build writes `target/openapi.json`. Make types from it, without starting anything:

```text
cd web
npm install -D openapi-typescript typescript@5
npx openapi-typescript ../target/openapi.json -o src/api.d.ts
```

```ts
import type { components } from './api'

type Info = components['schemas']['Info']   // { name: string; notice?: string | null }
```

Rename or remove something in Java, run it again, and TypeScript shows what broke.

## Values that change per server

Vite writes its `VITE_*` values into the files when it builds. For values that differ between test and production, ask a route, such as `/api/info` above, and read them from your
[settings](../start/configuration.md). Then one build runs everywhere. Never send a secret to the browser.
