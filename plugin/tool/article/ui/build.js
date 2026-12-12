// Both the live preview and the self-contained builder supply the reader's CARD components.
export function createArticleBuild({attachmentId, normalizeAttachmentReferences, sanitizeCard, renderCardContents}) {
  var WIDTH = 540, SCALE = 2;

  function escape(text) {
    return String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }

  var PICTURE = /^(jpg|jpeg|png|webp|gif|svg)$/;

  /** Use an initial level-one heading as the title and resolve attachments for this destination. */
  function parts(source, media) {
    const text = String(source || '');
    const parser = new DOMParser();
    let doc;
    if (/^\s*<(?:!doctype\s+html\b|(?:html|head|body)(?=[\s>]))/i.test(text)) {
      doc = parser.parseFromString(sanitizeCard(text, true, window.DOMPurify).outerHTML, 'text/html');
    } else {
      doc = parser.parseFromString(window.ReductionMarkdown.render(text, {prepare:normalizeAttachmentReferences}), 'text/html');
    }
    renderCardContents(doc, {resolveAttachment:media, scrollTables:false, staticMedia:true});
    for (const image of doc.body.querySelectorAll('img[data-attachment]:not([src])')) {
      const id = attachmentId(image.dataset.attachment);
      if (!id) continue;
      var kind = id.split('.').pop();
      var note = doc.createElement('div');
      note.className = 'attachment';
      note.textContent = (kind === 'pdf' ? 'PDF：' : /^(mp4|mov)$/.test(kind) ? '视频：' : !id.includes('.') || PICTURE.test(kind) ? '图片（没有取到）：' : '录音：') + (image.getAttribute('alt') || id);
      var block = image.parentElement && image.parentElement.tagName === 'P' && image.parentElement.childNodes.length === 1 ? image.parentElement : image;
      block.replaceWith(note);
    }
    Array.prototype.forEach.call(doc.body.querySelectorAll('a'), function (link) { link.removeAttribute('target'); });
    const first = doc.body.firstElementChild;
    let title = '', heading = '';
    if (first?.tagName === 'H1') {
      if (first.childElementCount) heading = first.innerHTML;
      for (const formula of first.querySelectorAll('.katex')) {
        const tex = formula.querySelector('annotation[encoding="application/x-tex"]');
        if (tex) formula.replaceWith(tex.textContent);
      }
      first.querySelectorAll('annotation,[aria-hidden="true"]').forEach(node => node.remove());
      title = first.textContent.trim();
      first.remove();
    }
    return { title, heading, body: doc.body.innerHTML };
  }

  /** The whole page: the template with its styles, title and body filled in. */
  function page(source, options) {
    var template = options.template;
    [['{{style}}', 1], ['{{body}}', 1], ['{{title}}', 2]].forEach(function (place) {
      if (template.split(place[0]).length - 1 !== place[1]) throw new Error('模板里 ' + place[0] + ' 应该出现 ' + place[1] + ' 次');
    });
    var made = parts(source, options.media || function () { return ''; });
    // The stylesheets go in as text and must not close the <style> they sit in.
    const base = [options.katexStyle, options.markdownStyle].filter(Boolean).join('\n');
    const styles = ('@layer markdown {\n' + base + '\n}\n' + options.style).replace(/<\/style/gi, '<\\/style');
    const fields = {style: styles, title: escape(made.title), body: made.body};
    if (made.heading && !template.includes('{{renderedHeading}}')) {
      const document = new DOMParser().parseFromString(template, 'text/html');
      const headings = Array.from(document.body.querySelectorAll('h1')).filter(element =>
        element.childNodes.length === 1 && element.firstChild.nodeType === 3 && element.textContent.trim() === '{{title}}');
      if (headings.length === 1) {
        headings[0].textContent = '{{renderedHeading}}';
        const serializer = new XMLSerializer();
        template = Array.from(document.childNodes, node =>
          node === document.documentElement ? node.outerHTML : serializer.serializeToString(node)).join('');
        fields.renderedHeading = made.heading;
      }
    }
    return template.replace(/\{\{(style|title|body|renderedHeading)\}\}/g, (slot, key) => fields[key] ?? slot);
  }

  return {page, parts, WIDTH, SCALE};
}
