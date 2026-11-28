import { componentForFile, releaseAttachment } from './attachment-insertion.js';

export function bindImagePaste(frame, source, fields, pictures, commit) {
  frame.addEventListener('paste', async event => {
    const types = {'image/png':'png','image/jpeg':'jpg','image/gif':'gif','image/webp':'webp'};
    const files = [...(event.clipboardData?.files || [])].filter(f => types[f.type]);
    if (!files.length) return;
    event.preventDefault();
    const selected = frame.activeElement?.closest('[data-card-picture]');
    const picture = selected && pictures[Number(selected.dataset.cardPicture)];
    const selection = frame.getSelection();
    const range = selection.rangeCount ? selection.getRangeAt(0) : null;
    const handle = frame.activeElement?.closest('[data-reduction-field]');
    const node = handle && fields[Number(handle.dataset.reductionField)];
    let start, end;
    if (!picture) {
      if (!node || !range || !handle.contains(range.startContainer) || !handle.contains(range.endContainer)) {
        window.alert('请把光标放在插图位置，或先选中一张图片。');
        return;
      }
      const prefix = range.cloneRange();
      prefix.selectNodeContents(handle);
      prefix.setEnd(range.startContainer,range.startOffset);
      start = prefix.toString().length;
      end = start + range.toString().length;
    }
    const snapshot = source.documentElement.outerHTML;
    const stagedIds = [];
    try {
      if (files.some(file => file.size > 20 * 1024 * 1024)) throw Error('附件超过 20 MB');
      const buffers = await Promise.all(files.map(file => file.arrayBuffer()));
      if (!frame.defaultView?.frameElement?.isConnected || source.documentElement.outerHTML !== snapshot) return;
      const fragment = source.createDocumentFragment();
      let lastImage;
      buffers.forEach((bytes,i) => {
        const file = files[i];
        const name = file.name || '粘贴的图片.' + types[file.type];
        const component = componentForFile({name,type:file.type}, bytes);
        stagedIds.push(component.id);
        const template = source.createElement('template');
        template.innerHTML = component.html;
        lastImage = template.content.querySelector('img[data-attachment]');
        if (!lastImage) throw Error('附件无法作为图片插入');
        fragment.append(lastImage);
      });
      if (picture) {
        const figure = picture.closest('figure');
        if (figure && figure.closest('card-private,[data-card-privacy]') === picture.closest('card-private,[data-card-privacy]') &&
            figure.querySelectorAll('img,svg,audio,video').length === 1) {
          const next = source.createElement('figure');
          next.append(fragment);
          figure.after(next);
        } else picture.after(fragment);
      } else {
        const insertion = source.createRange();
        insertion.setStart(node,start);
        insertion.setEnd(node,end);
        insertion.deleteContents();
        insertion.insertNode(fragment);
      }
      commit([...source.querySelectorAll('img,svg')].indexOf(lastImage));
    } catch (error) {
      for (const id of stagedIds) {
        if (!source.querySelector('[data-attachment="media:' + id + '"]')) releaseAttachment(id);
      }
      window.alert('粘贴失败：' + error.message);
    }
  });
}
