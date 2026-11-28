let stopPrevious;

export function onRouteDidUpdate({location}) {
  stopPrevious?.();
  if (!location.hash) return;

  const id = decodeURIComponent(location.hash.slice(1));
  const heading = document.getElementById(id);
  const article = heading?.closest('article');
  if (!article) return;

  // Mermaid inserts its SVGs after navigation. Keep the selected heading in
  // view as preceding diagrams grow, until the reader starts moving the page.
  const observer = new ResizeObserver(() => {
    heading.scrollIntoView({block: 'start'});
  });
  const inputs = new AbortController();
  const stop = () => {
    observer.disconnect();
    inputs.abort();
    clearTimeout(timeout);
  };
  const timeout = setTimeout(stop, 4000);
  for (const event of ['wheel', 'touchmove', 'keydown', 'pointerdown']) {
    window.addEventListener(event, stop, {capture: true, signal: inputs.signal});
  }
  observer.observe(article);
  stopPrevious = stop;
}
