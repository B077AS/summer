// summer-pages: modals for <a sm-modal> and <button sm-close>, and htmx defaults. No inline code, so a strict policy allows it.
(() => {
  if (window.htmx) {
    window.htmx.config.defaultSwap = "outerHTML"; // a fragment comes with its own element
    window.htmx.config.noSwap = [204, 304, "4xx", "5xx"]; // an error page does not belong inside this one
    window.htmx.config.history = "reload"; // back loads the page: its scripts run on a new one, not a second time on this one
  }

  let dialog;

  function open() {
    if (dialog) return dialog;
    dialog = document.createElement("dialog");
    dialog.className = "sm-modal";
    dialog.addEventListener("close", () => { dialog.replaceChildren(); });
    document.body.append(dialog);
    return dialog;
  }

  async function load(url, options) {
    // the address is where a login leads back to, if one is needed
    const headers = { "Summer-Modal": "1", "HX-Current-URL": location.href };
    const response = await fetch(url, { ...options, headers, credentials: "same-origin" });
    // a redirect may have led to another site, and what that says is not put into this page
    if (new URL(response.url).origin !== location.origin) { location.assign(response.url); return; }
    const redirect = response.headers.get("HX-Redirect");
    if (redirect) { location.assign(redirect); return; }
    if (response.status === 204) {
      dialog?.close();
      // preventDefault() on this event to refresh something yourself instead of the page
      if (document.dispatchEvent(new CustomEvent("sm:done", { cancelable: true }))) location.reload();
      return;
    }
    const target = open();
    if ((response.headers.get("Content-Type") || "").startsWith("text/html")) {
      target.innerHTML = await response.text();
      window.htmx?.process(target);
    } else {
      const message = document.createElement("p");
      message.textContent = `That did not work (${response.status}).`;
      const close = document.createElement("button");
      close.textContent = "Close";
      close.dataset.smClose = "";
      target.replaceChildren(message, close);
    }
    if (!target.open) target.showModal();
  }

  document.addEventListener("click", event => {
    if (event.target.closest("[data-sm-close]")) { dialog?.close(); return; }
    const link = event.target.closest("a[data-sm-modal]");
    if (!link || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey) return;
    if (link.origin !== location.origin) return;
    event.preventDefault();
    load(link.href, {});
  });

  document.addEventListener("submit", event => {
    const form = event.target;
    if (!dialog || !dialog.contains(form) || event.defaultPrevented) return;
    // the button's formaction, formmethod and formenctype come first. Not form.method: a field named "method" hides it
    const told = name => event.submitter?.getAttribute("form" + name) ?? form.getAttribute(name) ?? "";
    const method = told("method").toLowerCase();
    if (form.hasAttribute("hx-post") || method === "dialog") return;
    const url = new URL(told("action") || location.href, location.href);
    if (url.origin !== location.origin) return;
    event.preventDefault();
    const data = new FormData(form, event.submitter);
    if (method !== "post") {
      url.search = new URLSearchParams(data).toString();
      load(url, {});
    } else {
      load(url, { method: "POST", body: told("enctype").toLowerCase() === "multipart/form-data" ? data : new URLSearchParams(data) });
    }
  });
})();
