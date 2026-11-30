// Mermaid tooltips use selection.transition(); preserve its prototype registration in production builds.
import 'd3-transition';

let stopPrevious;

export function onRouteDidUpdate({location}) {
  stopPrevious?.();
  if (!location.hash) return;

  const id = decodeURIComponent(location.hash.slice(1));
  const heading = document.getElementById(id);
  const article = heading?.closest('article');
  if (!article) return;

  // Native fragment scrolling can open details without expanding Docusaurus'
  // React-controlled Collapsible. Use its summary handler to update both states.
  const disclosures = [];
  for (let parent = heading.parentElement; parent && parent !== article; parent = parent.parentElement) {
    if (parent.tagName === 'DETAILS') disclosures.unshift(parent);
  }
  for (const details of disclosures) {
    const summary = details.querySelector(':scope > summary');
    if (!summary || summary.contains(heading)) continue;
    const collapsed = details.getAttribute('data-collapsed');
    if (collapsed === 'true' || (collapsed === null && !details.open)) summary.click();
  }

  // Mermaid inserts its SVGs after navigation. Keep the selected heading in
  // view as preceding diagrams grow, until the reader starts moving the page.
  const observer = new ResizeObserver(() => {
    if (heading.getClientRects().length) heading.scrollIntoView({block: 'start'});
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
