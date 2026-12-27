---
title: htmx
group: Pages
position: 215
description: Change parts of a page without writing JavaScript. How htmx works, its attributes, and how Summer's templates and routes answer it.
---

With [htmx](https://htmx.org), any element can ask the server for something and put the answer into the page. You write what should happen as attributes in the HTML:

```html
<button hx-post="/votes" hx-target="#votes">Vote</button>
```

"On a click, send `POST /votes`, and replace the element `votes` with the answer." The answer is **HTML, not JSON**, and it comes from the templates you already have.
There is no second program in the browser that has to know your data.

Summer brings htmx 4.0.2 with it. There is nothing to download.

## Switch it on

Add `Pages.class` to your [modules](../start/application.md), and both scripts to the `<head>` of your layout, in this order:

```html
<script src="/summer/htmx.js" defer></script>
<script src="/summer/pages.js" defer></script>
```

The first is htmx itself. The second sets it up for Summer:

| In Summer | So that |
|---|---|
| the answer replaces the target itself | a [part](#how-summer-finds-the-part) comes with its own element. htmx alone would put it inside |
| an answer with an error (4xx, 5xx) changes nothing | an error page does not land in the middle of your page |
| "back" loads the page again | its scripts start on a fresh page |

It also opens [windows over the page](page-forms.md#a-window-over-the-page).

## A first example

A list of tasks. You can add one and remove one, and the rest of the page stays as it is.

```java Task.java
public record Task(long id, String text) {
}
```

```java NewTask.java
import io.github.b077as.summer.web.Length;

public record NewTask(@Length(min = 2, max = 80) String text) {
}
```

```java Tasks.java
@Component
public class Tasks {
    private final Map<Long, Task> tasks = new ConcurrentSkipListMap<>();
    private final AtomicLong ids = new AtomicLong();

    public void add(String text) {
        save(new Task(ids.incrementAndGet(), text));
    }

    public void save(Task task) {
        tasks.put(task.id(), task);
    }

    public void remove(long id) {
        tasks.remove(id);
    }

    public Task find(long id) {
        Task task = tasks.get(id);
        if (task == null) {
            throw new NotFound("there is no task " + id);
        }
        return task;
    }

    public List<Task> search(String word) {
        return tasks.values().stream().filter(t -> t.text().contains(word)).toList();
    }

    public int count() {
        return tasks.size();
    }
}
```

```java TasksPage.java
@View("tasks")
@Getter
@Setter
public class TasksPage {
    private List<Task> tasks;
    private Input<NewTask> form;
}
```

```html templates/tasks.html
<!doctype html>
<html lang="en">
<head>
    <title>Tasks</title>
    <script src="/summer/htmx.js" defer></script>
    <script src="/summer/pages.js" defer></script>
</head>
<body>
    <h1>Tasks</h1>
    <section id="tasks" sm-fragment>
        <form hx-post="/tasks" hx-target="#tasks">
            <input name="text" value="{form.text('text')}">
            <button>Add</button>
            <p class="error" sm-if="error(form, 'text')">{error(form, 'text')}</p>
        </form>
        <ul>
            <li sm-each="task : tasks">
                {task.text}
                <button hx-delete="/tasks/{task.id}" hx-target="#tasks">Remove</button>
            </li>
            <li sm-empty>Nothing to do.</li>
        </ul>
    </section>
</body>
</html>
```

```java TasksController.java
@Controller("/tasks")
@RequiredArgsConstructor
public class TasksController {
    private final Tasks tasks;

    @Get
    TasksPage all(Optional<String> word) {
        return show(word.orElse(""), Input.empty());
    }

    @Post
    TasksPage add(Input<NewTask> form) {
        if (!form.ok()) {
            return show("", form);
        }
        tasks.add(form.value().text());
        return show("", Input.empty());
    }

    @Delete("/{id}")
    TasksPage remove(long id) {
        tasks.remove(id);
        return show("", Input.empty());
    }

    private TasksPage show(String word, Input<NewTask> form) {
        TasksPage page = new TasksPage();
        page.setTasks(tasks.search(word));
        page.setForm(form);
        return page;
    }
}
```

What happens when somebody adds a task:

1. htmx stops the form from loading a new page, and sends `POST /tasks` with its fields.
2. Your route returns the whole page, as every route does.
3. Summer sees that htmx asked for `tasks`, and sends only that element.
4. htmx replaces the old one with it.

If the text is too short, the same thing happens: the part comes back with the mistake and with what was typed. No line of this is JavaScript.

After a normal form you need a [redirect](page-forms.md#shown-once-or-always), or a reload would send it again. Here you do not: the address of the page has not changed.

> [!TIP]
> Write `<form method="post" action="/tasks" hx-post="/tasks" hx-target="#tasks">`, and the form also works for somebody without JavaScript. They get the whole page.

## The four questions

Nearly everything in htmx answers one of these:

| Question | Attribute | If you leave it out |
|---|---|---|
| **What** is asked for? | `hx-get`, `hx-post`, `hx-put`, `hx-patch`, `hx-delete` | nothing is sent |
| **When?** | `hx-trigger` | a click; for a form when it is sent; for a field when it has changed |
| **Where** does the answer go? | `hx-target` | to the element itself |
| **How** is it put there? | `hx-swap` | it replaces the target |

They go on any element. The [reference](../reference/htmx-attributes.md) has all attributes and all their values.

### What: the request

```html
<button hx-get="/tasks/7">Show</button>
<button hx-delete="/tasks/{task.id}">Remove</button>
```

The value is the address of a route, and `@Get`, `@Post`, `@Put`, `@Patch` and `@Delete` are its other side. What is sent along:

| Element | Sends |
|---|---|
| a form | its fields |
| a field with a `name` | itself: `?word=milk` |
| a button in a form, with `hx-post`, `hx-put` or `hx-patch` | the fields of the form |
| a button in a form, with `hx-get` or `hx-delete` | only itself. For the fields too, add `hx-include="closest form"` |

For something else that is always the same, use `hx-vals`:

```html
<button hx-post="/tasks" hx-target="#tasks" hx-vals="text:Milk">Add milk</button>
```

In the route, take the fields as an [`Input`](page-forms.md#a-form-with-checks) or a [`Form`](../web/forms-and-files.md#forms), and the values of a `GET` as
[parameters](../web/routes.md). A plain record would be read as JSON.

### When: the trigger

```html
<input name="word" hx-get="/tasks" hx-trigger="input changed delay:300ms" hx-target="#list">
```

First the event, then how to handle it, with spaces between. Several triggers are separated by commas.

| Write | Runs |
|---|---|
| `click`, `change`, `mouseenter`, `keyup` ... | with this event of the browser |
| `load` | as soon as the element is there |
| `revealed` | when it is scrolled into view |
| `every 5s` | every five seconds |
| `input delay:300ms` | when nothing more was typed for 300 ms |
| `input changed` | only if the value is another one than before |
| `click once` | only the first time |
| `click throttle:1s` | at most once a second |
| `tasks-changed from:body` | when this event happens somewhere on the page |

### Where: the target

```html
<button hx-get="/tasks" hx-target="#tasks">Reload</button>
<button hx-get="/tasks/7/edit" hx-target="closest li">Change</button>
```

A CSS selector, or a place seen from the element: `this`, `closest li`, `find p`, `next section`, `previous section`.

### How: the swap

| `hx-swap` | The answer |
|---|---|
| `outerHTML` | replaces the target. This is what happens in Summer without `hx-swap` |
| `innerHTML` | replaces what is in the target |
| `beforeend`, `afterbegin` | is added in the target, at the end or at the start |
| `beforebegin`, `afterend` | is added before or after the target |
| `outerMorph` | is worked into the target. Only what is different changes, so that a video goes on playing |
| `delete` | does not matter: the target is removed |
| `none` | is not shown |

## How Summer finds the part

**The target decides.** htmx sends the target along with each request. If it is an element with `sm-fragment` and an `id`, Summer sends only this element:

```html
<section id="tasks" sm-fragment>
```

So your routes return the same page for everybody, and the part and the whole page cannot become different. Good to know:

- **The `id` is a fixed text.** `id="task-{task.id}" sm-fragment` does not compile. For single rows, see [below](#change-one-row).
- **Parts can be in parts.** Each one can be asked for alone.
- **The whole template runs**, and then only the part is sent. An `sm-if` around it counts, so what somebody may not see is not sent either.
- **A layout does not matter.** A part in a page with a layout works the same.

> [!WARNING]
> If the target is **not** a fragment, the whole page is sent, and lands in the middle of your page. If your heading is suddenly there twice, this is why. Put
> `sm-fragment` on the target, or let the route return a page of its own for this place.

To take something else from a whole page, name it with `hx-select`:

```html
<button hx-get="/news" hx-target="#newest" hx-select="#newest">Reload</button>
```

### Values in attributes

`{...}` works in the attributes of htmx too:

```html
<button hx-delete="/tasks/{task.id}" hx-target="#tasks" hx-confirm="Remove {task.text}?">Remove</button>
```

In an address, a value is written so that it stays one piece of it. htmx can run code from some attributes, and there a value from a visitor could become code. So the
build refuses `{...}` in `hx-on`, `hx-trigger`, `hx-vals`, `hx-headers`, `hx-config`, `hx-status` and `hx-boost`. Put the value into the address or a hidden field:

```html
<button hx-post="/tasks/{task.id}/move?to={column.id}" hx-target="#tasks">Move</button>
```

A `{` always begins a value in a template. That is why this page writes `hx-vals="kind:open, size:3"` and not JSON: htmx reads both.

### Redirects

`new Redirect("/orders")` works as always. The browser goes there with the whole page, and a text given with [`once`](page-forms.md#shown-once-or-always) is shown.

### Routes without an answer

A route that returns nothing answers 204, and then htmx changes nothing, **not even with `hx-swap="delete"`**. To take something off the page, return the part
without it, as `remove` does above.

### Mistakes and errors

- **A form with mistakes** is an ordinary answer. Return the page with the `Input`, and the mistakes are shown.
- **If the login has expired**, a `GET` leads the browser to the [login page](../security/login.md), and after it back to the page they were on. Everything else gets a 401, because what was sent would be lost on the way.
- **An error**, such as a `NotFound`, a bug or that 401, changes nothing on the page. Say so in one place, for all pages:

```js
document.addEventListener('htmx:response:error', event => {
    if (event.detail.ctx.response.status === 401) {
        location.href = '/login';
        return;
    }
    alert('That did not work.');
});
```

`htmx:error` is the event for when there was no answer at all, for example because the network is gone.

To show the answer of one status, name it at the element. It has to be the exact number, since Summer sets `4xx` and `5xx` already:

```html
<form hx-post="/orders" hx-target="#order" hx-status:422="target:#problems">
```

### Is it safe?

Yes, as for any other form. Requests from other websites are refused, and you need no token in your forms. The rules of your [routes](../security/permissions.md) count for htmx as for everybody.

## Recipes

### Search while typing

The list gets its own part, so that the field is not replaced while somebody types in it:

```html
<input type="search" name="word" hx-get="/tasks" hx-trigger="input changed delay:300ms" hx-target="#list">

<ul id="list" sm-fragment>
    <li sm-each="task : tasks">{task.text}</li>
</ul>
```

`TasksPage all(Optional<String> word)` above already is the route for it. To have the search in the address too, so that it can be sent to somebody, add
`hx-replace-url="true"`.

### Change one row

A click turns the row into a form, and saving turns it back. The row is a [component](templates.md#components-and-layouts), so that the list and the single row
are the same file:

```html templates/components/task-row.html
<params task/>
<li>
    {task.text}
    <button hx-get="/tasks/{task.id}/edit" hx-target="closest li">Change</button>
    <button hx-delete="/tasks/{task.id}" hx-target="#tasks" hx-confirm="Remove {task.text}?">Remove</button>
</li>
```

```html templates/tasks.html
<!doctype html>
<html lang="en">
<head>
    <title>Tasks</title>
    <script src="/summer/htmx.js" defer></script>
    <script src="/summer/pages.js" defer></script>
</head>
<body>
    <h1>Tasks</h1>
    <input type="search" name="word" hx-get="/tasks" hx-trigger="input changed delay:300ms" hx-target="#list">
    <section id="tasks" sm-fragment>
        <form hx-post="/tasks" hx-target="#tasks">
            <input name="text" value="{form.text('text')}">
            <button>Add</button>
            <p class="error" sm-if="error(form, 'text')">{error(form, 'text')}</p>
        </form>
        <ul id="list" sm-fragment>
            <sm-task-row sm-each="task : tasks" task="{task}"/>
            <li sm-empty>Nothing to do.</li>
        </ul>
    </section>
</body>
</html>
```

For a single row there is a small page of its own, without a layout. It is either the row or the form:

```java TaskRow.java
@View("task-row")
@Getter
@Setter
public class TaskRow {
    private Task task;
    private boolean editing;
    private Input<NewTask> form;
}
```

```html templates/task-row.html
<li sm-if="editing">
    <form hx-put="/tasks/{task.id}" hx-target="closest li">
        <input name="text" value="{form.text('text') or task.text}" autofocus>
        <button>Save</button>
        <button type="button" hx-get="/tasks/{task.id}" hx-target="closest li">Cancel</button>
        <p class="error" sm-if="error(form, 'text')">{error(form, 'text')}</p>
    </form>
</li>
<sm-task-row sm-else task="{task}"/>
```

```java TaskRowsController.java
@Controller("/tasks/{id}")
@RequiredArgsConstructor
public class TaskRowsController {
    private final Tasks tasks;

    @Get
    TaskRow row(long id) {
        return show(id, false, Input.empty());
    }

    @Get("/edit")
    TaskRow edit(long id) {
        return show(id, true, Input.empty());
    }

    @Put
    TaskRow save(long id, Input<NewTask> form) {
        if (!form.ok()) {
            return show(id, true, form);
        }
        tasks.save(new Task(id, form.value().text()));
        return row(id);
    }

    private TaskRow show(long id, boolean editing, Input<NewTask> form) {
        TaskRow row = new TaskRow();
        row.setTask(tasks.find(id));
        row.setEditing(editing);
        row.setForm(form);
        return row;
    }
}
```

The target is `closest li`, which has no `id`. That is right here: the route returns nothing but the row, so there is no part to choose.

### Change two places at once

The number of tasks stands at the top of the page, and the list further down. There are three ways, the simplest first.

**One part around both.** Often this is enough.

**An event.** The route says that something has happened, and each place that wants to know asks again:

```java TasksController.java
@Controller("/tasks")
@RequiredArgsConstructor
public class TasksController {
    private final Tasks tasks;

    @Get
    TasksPage all(Optional<String> word) {
        return show(word.orElse(""), Input.empty());
    }

    @Get("/count")
    TaskCount count() {
        TaskCount page = new TaskCount();
        page.setCount(tasks.count());
        return page;
    }

    @Post
    TasksPage add(Input<NewTask> form, Response response) {
        if (!form.ok()) {
            return show("", form);
        }
        tasks.add(form.value().text());
        response.header("HX-Trigger", "tasks-changed");
        return show("", Input.empty());
    }

    @Delete("/{id}")
    TasksPage remove(long id, Response response) {
        tasks.remove(id);
        response.header("HX-Trigger", "tasks-changed");
        return show("", Input.empty());
    }

    private TasksPage show(String word, Input<NewTask> form) {
        TasksPage page = new TasksPage();
        page.setTasks(tasks.search(word));
        page.setForm(form);
        return page;
    }
}
```

```java TaskCount.java
@View("task-count")
@Getter
@Setter
public class TaskCount {
    private int count;
}
```

```html templates/task-count.html
<b hx-get="/tasks/count" hx-trigger="tasks-changed from:body">{count}</b>
```

On the page itself, this loads it the first time:

```html
<b hx-get="/tasks/count" hx-trigger="load"></b>
```

**One answer with several pieces.** `<hx-partial>` says for each piece where it goes. What stands outside of them goes to the target of the request. The route returns a page of
its own for this, without `sm-fragment`:

```html
<p id="total">{total}</p>
<hx-partial hx-target="#cart-size">
    <b id="cart-size">{size}</b>
</hx-partial>
```

### Show that something is going on

An element with the class `htmx-indicator` is invisible until the request runs. `hx-disable` switches elements off for that time, so that nobody clicks twice:

```html
<button hx-post="/report" hx-target="#report" hx-indicator="#wait" hx-disable="this">Create the report</button>
<span id="wait" class="htmx-indicator">One moment ...</span>
```

While it runs, the element also has the class `htmx-request`, for your own CSS.

### Load the slow part later

The page is there at once, and the slow part follows:

```html
<section id="numbers" hx-get="/dashboard/numbers" hx-trigger="load">Loading ...</section>
```

Let `/dashboard/numbers` return a page of its own with only this section, **without** the `hx-trigger="load"`. Otherwise it would load itself for ever.

### Keep something up to date

```html
<section id="orders" sm-fragment hx-get="/orders" hx-trigger="every 10s">
    ...
</section>
```

The element is its own target. For news within a second, use [server-sent events](../web/live-updates.md#server-sent-events) instead.

### More of a long list

`<sm-pager of="{orders}" target="orders"/>` makes the links to the [other pages](templates.md#pages-of-a-long-list), and with `target` they change only this part. The address in the
browser changes too.

Or a button at the end that adds the next ones. It is the last row of the list, and is replaced by the rows of the next page and their button:

```html
<ul id="orders">
    <li sm-each="order : orders">{order.customer}</li>
    <li sm-if="orders.hasNext()">
        <button hx-get="/orders?page={orders.number + 1}" hx-target="closest li" hx-select="#orders > li">More</button>
    </li>
</ul>
```

### Upload a file

```html
<form hx-post="/photos" hx-target="#photos" enctype="multipart/form-data">
    <input type="file" name="photo">
    <button>Send</button>
</form>
```

The route takes an [`Upload`](../web/forms-and-files.md#uploads), as without htmx.

### Several buttons, one target

An attribute counts only for its own element. With `:inherited` it also counts for everything inside:

```html
<nav hx-target:inherited="#content">
    <button hx-get="/help/start">Start</button>
    <button hx-get="/help/prices">Prices</button>
</nav>
```

### All links without a reload

`hx-boost` turns ordinary links and forms into requests of htmx, which replace the body of the page:

```html
<body hx-boost:inherited="true">
```

> [!WARNING]
> The page is never really left then, so its scripts run in the same window again. A `const` in a script of the page, as with [`// @page`](templates.md#values-for-javascript), fails the second time.
> Put `hx-boost="false"` on links to such pages. Summer's pages are small and load quickly, so most sites do not need this at all.

## With your own JavaScript

htmx reports what it does as events, such as `htmx:after:swap` when something new is on the page. `event.detail.ctx` knows the rest:

```js
document.addEventListener('htmx:after:swap', event => {
    console.log('new content from', event.detail.ctx.request.action);
});
```

For a line or two there is `hx-on` with the name of the event:

```html
<button hx-on:click="this.classList.toggle('open')">Menu</button>
```

To start a request from a script, name the element it is for as the `source`. htmx then tells Summer that this is the target, and the right part is sent:

```js
htmx.ajax('GET', '/tasks', { source: '#tasks' });
```

If a script of yours adds HTML with `hx-` attributes to the page, call `htmx.process(element)`, so that htmx looks at it. For what htmx or a
[window](page-forms.md#a-window-over-the-page) brings, that is already done.

## In a test

A test asks for a part the way htmx does, with two headers. `HX-Target` is the name of the element and its `id`:

```java Main.java
@App
@Use({ServerModule.class, Pages.class})
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java TasksTest.java
@SummerTest(Main.class)
class TasksTest {

    @Test
    void htmxGetsOnlyTheList(TestClient client) {
        String part = client.post("/tasks")
                .header("HX-Request", "true")
                .header("HX-Target", "section#tasks")
                .form(Map.of("text", "Buy milk"))
                .send()
                .expect(200)
                .text();

        assertTrue(part.startsWith("<section id=\"tasks\">"));
        assertTrue(part.contains("Buy milk"));
    }
}
```

## If it does not work

Write `htmx.config.logAll = true` into the console of the browser, and htmx tells what it does. The network tab shows what was asked for, and what came back.

| You see | Look at |
|---|---|
| nothing at all | Are both scripts in the page? Is something red in the console? Is the status 4xx or 5xx? |
| the whole page in a part of it | The target has no [`sm-fragment`](#how-summer-finds-the-part), or no `id` |
| the button itself was replaced | `hx-target` is missing, or stands on an outer element without `:inherited` |
| it works once, and then no more | The answer does not contain the target's `id` any more, so the next request finds nothing |
| the row stays after removing it | The route returns nothing. [Return the part](#routes-without-an-answer) |
| the fields of the form are missing | With `hx-get` and `hx-delete`, a button needs `hx-include="closest form"` |
| JSON in the page | The route says it returns `Object` or an interface. It has to name the class with `@View` |
| status 415 | The route takes a plain record, which is JSON. Take an `Input` of it |
| "could run as code" from the build | A [value](#values-in-attributes) in an attribute that htmx can run |
