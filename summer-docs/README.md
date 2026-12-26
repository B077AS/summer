# The documentation

One Markdown file per page, in `pages/`. The website shows them as they are on `master`.

A page starts with what it is:

```
---
title: Configuration
group: Start
position: 40
description: One sentence, shown under the title and by search engines.
---
```

- `position` orders all pages; a group stands where its first page does. Leave gaps.
- The file's name is the end of its address. The folders are only for order.
- Link to other pages as files, `[Routes](../web/routes.md#the-body)`, so that the links work on GitHub too.
- `> [!NOTE]`, `> [!TIP]` and `> [!WARNING]` make a box.

**Java code with a file name is compiled by the build**, together with the other files of its page:

    ```java NotesController.java

A file that comes again replaces the one before. Imports of Summer, Lombok, JUnit and the usual packages of Java (`java.util`, `java.time`, `java.io`, ...) are added; where two classes share a
name, such as `Length`, write the import. Code without a file name is not compiled: use it for pieces of a line or two.

Templates (`html templates/orders.html`) and texts (`properties messages.properties`) with a file name are read by the build together with the classes.

A class whose name ends with `Test` is run as well. It has an empty database in memory.

`reference/settings.md` and `reference/*-annotations.md` are compared with the code: a new setting or annotation needs its line there.

`mvn -pl summer-docs test` compiles the examples and follows the links.
