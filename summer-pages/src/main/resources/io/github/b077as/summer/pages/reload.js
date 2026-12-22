
// Development only (pages.dev): reload the page when the application has been started again.
(() => {
  let boot;
  setInterval(async () => {
    try {
      const response = await fetch("/summer/boot", { cache: "no-store" });
      if (!response.ok) return;
      const now = await response.text();
      if (boot && boot !== now) location.reload();
      boot = now;
    } catch { /* the application is restarting */ }
  }, 1000);
})();
