export function isEmbeddedPoster(value) {
  return typeof value === 'string' && /^data:image\/(?:png|jpe?g|webp|gif|avif|bmp);base64,[a-z0-9+/]+=*$/i.test(value);
}

/** Print and image exports use the same representation of a player on every host. */
export function prepareStaticMedia(root) {
  const doc = root.ownerDocument || root;
  for (const player of root.querySelectorAll('audio,video')) {
    const caption = player.closest('figure')?.querySelector('figcaption')?.textContent;
    const label = doc.createElement('span');
    label.textContent = caption || (player.localName === 'video' ? '视频' : '音频');
    if (isEmbeddedPoster(player.getAttribute('poster'))) {
      const poster = doc.createElement('img');
      poster.src = player.poster;
      player.before(poster);
    }
    player.replaceWith(label);
  }
}
