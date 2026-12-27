---
title: htmx attributes
group: Reference
position: 965
description: Every htmx attribute with its values, the triggers, targets, swaps, headers and events, and what Summer's templates allow in them.
---

This is htmx 4.0.2, as it comes with `summer-pages`. How to use it, with examples: [htmx](../pages/htmx.md).

The column **Value** says whether a template may write `{...}` into the attribute. Where it says "fixed", the build refuses it, because htmx could run it as code.
`data-hx-get` is the same as `hx-get`, and so on for all.

## Requests

| Attribute | Value | Effect |
|---|---|---|
| `hx-get` | `{...}` allowed | sends a `GET` to this address |
| `hx-post` | `{...}` allowed | sends a `POST` |
| `hx-put` | `{...}` allowed | sends a `PUT` |
| `hx-patch` | `{...}` allowed | sends a `PATCH` |
| `hx-delete` | `{...}` allowed | sends a `DELETE` |
| `hx-action`, `hx-method` | `{...}` allowed | address and method in two attributes |
| `hx-boost` | fixed | `true` lets links and forms load their page through htmx |

`hx-query` sends the new method `QUERY`, for which Summer has no routes.

## When

| Attribute | Value | Effect |
|---|---|---|
| `hx-trigger` | fixed | [what starts the request](#triggers) |
| `hx-confirm` | `{...}` allowed, always shown as text | asks first |
| `hx-sync` | `{...}` allowed | what to do when [another request](#several-requests-at-once) is still running |
| `hx-validate` | `{...}` allowed | whether the browser checks the fields first. `true` for a form, `false` for others |

## What is sent

| Attribute | Value | Effect |
|---|---|---|
| `hx-include` | `{...}` allowed | also sends the fields that this [selector](#selectors) finds, such as `closest form` |
| `hx-vals` | fixed | also sends these [values](#values), such as `kind:open, size:3` |
| `hx-headers` | fixed | also sends these headers |
| `hx-encoding` | `{...}` allowed | `multipart/form-data` for files. Not needed if the form has it as `enctype` |
| `hx-config` | fixed | settings of the request, such as `timeout:5s`. Without it, a request ends after 60 seconds |

## Where and how

| Attribute | Value | Effect |
|---|---|---|
| `hx-target` | `{...}` allowed | the [element](#selectors) the answer is for |
| `hx-swap` | `{...}` allowed | [how the answer is put there](#swaps) |
| `hx-select` | `{...}` allowed | takes only this piece of the answer |
| `hx-select-oob` | `{...}` allowed | takes these pieces out of the answer, and puts them where the page has the same `id` |
| `hx-swap-oob` | `{...}` allowed | on an element **in the answer**: `true` puts it where the page has the same `id`, and not into the target |
| `hx-status:404` | fixed | something else for this status: `target:`, `swap:`, `select:`, `push:`, `replace:`. Only exact numbers work for errors, or `40x` |
| `hx-preserve` | no value | an element with this and an `id` stays as it is when its surroundings are replaced, such as a running video |

The element `<hx-partial hx-target="#cart" hx-swap="innerHTML">` in an answer is a piece with a target of its own.

## While it runs

| Attribute | Value | Effect |
|---|---|---|
| `hx-indicator` | `{...}` allowed | these elements get the class `htmx-request`. One with the class `htmx-indicator` is visible only then |
| `hx-disable` | `{...}` allowed | these elements are switched off, such as `this` or `find button` |

## The address in the browser

| Attribute | Value | Effect |
|---|---|---|
| `hx-push-url` | `{...}` allowed | `true` shows the address of the request, and "back" returns. Or another address |
| `hx-replace-url` | `{...}` allowed | the same, without a step for "back" |

## Others

| Attribute | Value | Effect |
|---|---|---|
| `hx-on:click` | fixed | runs JavaScript on an event. `hx-on::after:swap` is short for `hx-on:htmx:after:swap` |
| `hx-ignore` | no value | htmx leaves this element alone, and all inside |
| `hx-morph-skip` | no value | `innerMorph` and `outerMorph` leave this element as it is |
| `hx-morph-skip-children` | no value | they change its attributes, but not what is inside |

## For elements inside

An attribute counts for its own element. With an ending it reaches further:

| Write | Effect |
|---|---|
| `hx-target:inherited="#list"` | counts for all elements inside, unless they have their own |
| `hx-include:append="#extra"` | adds to what the outer element says, and does not replace it |

The addresses (`hx-get` and the like) and `hx-trigger` are never inherited.

## Triggers

```html
<input name="word" hx-get="/tasks" hx-trigger="input changed delay:300ms, search">
```

Without `hx-trigger`, a form waits for `submit`, a field for `change`, and everything else for `click`. The event is one of the browser, one of your own, or one of these:

| Event | When |
|---|---|
| `load` | the element is on the page |
| `revealed` | it is scrolled into view, once |
| `intersect` | it comes into view, each time. `threshold:0.5` waits for half of it |
| `every 5s` | again and again |

After the event:

| Write | Effect |
|---|---|
| `once` | only the first time |
| `changed` | only when the value of the field is another one |
| `delay:300ms` | waits, and begins again with each new event |
| `throttle:1s` | the first event counts at once, the next one after a second |
| `from:body` | listens on another element: a [selector](#selectors), `document`, `window`, or `outside` for everything but this element |
| `target:button` | only if the event happened on such an element |
| `prevent`, `stop`, `halt` | the browser does nothing more, outer elements do not see the event, or both |
| `click[ctrlKey]` | only if the JavaScript in the brackets is true |

Times are `300ms`, `5s` or `2m`. A selector with spaces is written in quotes: `from:'#a button'`.

## Selectors

For `hx-target`, `hx-include`, `hx-indicator`, `hx-disable` and `from:`

| Write | Finds |
|---|---|
| `#tasks`, `.row` | as in CSS, on the whole page |
| `this` | the element with the attribute |
| `closest li` | the next one outwards |
| `find input` | the first one inside |
| `findAll input` | all inside |
| `next`, `next section` | the next element, or the next one of this kind further down the page |
| `previous`, `previous section` | the same upwards |
| `body`, `document`, `window` | these |

For Summer to send [only a part](../pages/htmx.md#how-summer-finds-the-part), what is found needs an `id` and `sm-fragment`.

## Swaps

| `hx-swap` | Effect |
|---|---|
| `outerHTML` | the answer replaces the target. **The default in Summer**; htmx alone has `innerHTML` |
| `innerHTML` | it replaces what is in the target |
| `beforebegin`, or `before` | it is put before the target |
| `afterbegin`, or `prepend` | into the target, at the start |
| `beforeend`, or `append` | into the target, at the end |
| `afterend`, or `after` | after the target |
| `outerMorph`, `innerMorph` | it is worked in, and only what is different changes. What was typed into fields stays |
| `outerSync` | the element stays, and takes over the attributes and the content |
| `textContent` | only as text |
| `delete` | the target is removed, whatever the answer is |
| `none` | nothing is changed. Headers and `hx-swap-oob` still count |

After it, with spaces between:

| Write | Effect |
|---|---|
| `swap:200ms` | waits before the change. The target has the class `htmx-swapping` in this time, for an animation |
| `settle:200ms` | elements that were there before, with the same `id`, get their new attributes this much later, so that CSS can blend them |
| `transition:true` | the browser blends from old to new |
| `scroll:top`, `scroll:bottom` | scrolls inside the target |
| `show:top`, `show:bottom` | scrolls the page to the target |
| `ignoreTitle:true` | a `<title>` in the answer does not count |
| `strip:true` | leaves out the outermost element of the answer |

`hx-swap="transition:true"` alone keeps the usual way of swapping.

## Several requests at once

If an element sends a request while its last one is running, one waits, and any further ones are left out. With `hx-sync`:

| Write | Effect |
|---|---|
| `drop` | the new one is left out |
| `replace` | the running one is given up, and the new one starts. Good for a search |
| `abort` | the new one is left out, and this one gives way to any other |
| `queue last` | only the newest waits |
| `queue all` | all wait |
| `closest form:replace` | the same, together with all elements that name this form |

## Values

`hx-vals`, `hx-headers`, `hx-config` and `hx-status` take pairs: `kind:open, size:3`. A text with spaces is written in quotes: `title:'New task'`. JSON would work too, but in a template a `{` begins a
value of yours, so it is `\{` there.

After `js:` stands JavaScript that is run for each request: `hx-vals="js:width:window.innerWidth"`.

> [!NOTE]
> `js:`, `hx-on` and `click[...]` need JavaScript that is made from text. If you set `security.headers.csp` with a `script-src`, they only work with `'unsafe-eval'` in it.
> Everything else on this page works without.

## Headers

htmx sends these. Summer reads the first two by itself:

| Header | Value |
|---|---|
| `HX-Request` | `true` |
| `HX-Target` | the target, as `section#tasks`, or `li` if it has no `id` |
| `HX-Source` | the element that asked, in the same way |
| `HX-Current-URL` | the address of the page |
| `HX-Request-Type` | `full` if the target is the body or there is an `hx-select`, else `partial` |
| `HX-Boosted` | `true` for a link or a form with `hx-boost` |

Your route can answer with these: `response.header("HX-Trigger", "tasks-changed")`.

| Header | Effect |
|---|---|
| `HX-Trigger` | this event happens on the page. Several with commas |
| `HX-Push-Url`, `HX-Replace-Url` | the address the browser shows |
| `HX-Redirect` | the browser goes there. `new Redirect(...)` sends it for you |
| `HX-Location` | goes there too, but through htmx, without loading the page |
| `HX-Refresh` | `true` loads the page again |
| `HX-Retarget`, `HX-Reswap`, `HX-Reselect` | another target, swap or piece than the element says. Summer has chosen the part before |

## Events

For `document.addEventListener` and `hx-on`. All have `event.detail.ctx`, unless something else is said.

| Event | When |
|---|---|
| `htmx:confirm` | before an element with `hx-confirm` asks. After `preventDefault()`, your own window can ask, and call `event.detail.issueRequest()` or `dropRequest()` |
| `htmx:config:request` | the request can still be changed: `ctx.request.headers`, `ctx.request.body`, `ctx.request.action` |
| `htmx:before:request`, `htmx:after:request` | around the request. `preventDefault()` on the first one stops it |
| `htmx:response:error` | the answer has a status of 400 or more: `ctx.response.status`, `ctx.text` |
| `htmx:error` | something failed, such as the network: `event.detail.error` |
| `htmx:before:swap`, `htmx:after:swap` | around the change of the page. `preventDefault()` on the first one stops it |
| `htmx:finally:request` | the request is over, whatever happened |
| `htmx:after:process` | htmx has looked at new HTML. Has no `ctx`: `event.target` is the element |

`htmx.trigger('#report', 'htmx:abort')` is the other way round: it gives up the running request of this element.

## Functions

| Function | Effect |
|---|---|
| `htmx.ajax('GET', '/tasks', { source: '#tasks' })` | sends a request for this element |
| `htmx.process(element)` | looks at HTML that your own script has added |
| `htmx.trigger('#tasks', 'reload')` | lets an event happen on an element |
| `htmx.on('htmx:after:swap', event => { ... })` | listens to an event |
| `htmx.find('#tasks')`, `htmx.findAll('.row')` | finds elements |

## Settings

In the `<head>`, before the scripts:

```html
<meta name="htmx-config" content="transitions:true, defaultTimeout:10000">
```

| Setting | Default | Meaning |
|---|---|---|
| `defaultTimeout` | `60000` | milliseconds until a request is given up |
| `transitions` | `false` | blend from old to new, for all swaps |
| `logAll` | `false` | write every event to the console |
| `implicitInheritance` | `false` | outer attributes count without `:inherited` |
| `includeIndicatorCSS` | `true` | bring the CSS for `htmx-indicator` |

`defaultSwap`, `noSwap` and `history` are set by `/summer/pages.js`. To change one of them, do it in a script of your own after that one: `htmx.config.history = true`.

## Extensions

htmx has extensions, for example for server-sent events. They are not in Summer. To use one, put its file into your `static` folder, and load it after `/summer/htmx.js`. For most
live pages, the [ways Summer has](../web/live-updates.md) are enough.
