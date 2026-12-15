// This classic script also runs inside the self-contained article builder.
(function (root) {
  'use strict';

  /** @type {Array<[string, string, boolean]>} */
  const mathDelimiters = [
    ['$$', '$$', true], ['\\[', '\\]', true],
    ['$', '$', false], ['\\(', '\\)', false]
  ];
  const formulaAttribute = 'data-reduction-formula';
  const svgTokens = /<!--[\s\S]*?-->|<!\[CDATA\[[\s\S]*?\]\]>|<\/?svg(?=[\s/>])(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi;
  const unsafeTags = ['script', 'style', 'meta', 'base', 'link', 'iframe', 'frame', 'embed', 'object',
    'form', 'button', 'select', 'textarea', 'foreignObject'];
  let parser;
  let katexAttempted = false;

  // Fetch KaTeX the first time a formula is drawn. A synchronous request keeps the renderer's
  // return-an-HTML-string contract, so the formula appears in the same paint as its Markdown.
  function loadKatex() {
    if (root.katex) return true;
    if (katexAttempted) return false;
    katexAttempted = true;
    try {
      const request = new root.XMLHttpRequest();
      request.open('GET', new root.URL('vendor/katex/katex.min.js', root.document.baseURI).href, false);
      request.send(null);
      if (request.status >= 200 && request.status < 300) (0, root.eval)(request.responseText);
    } catch (_) {}
    return Boolean(root.katex);
  }

  function escapeHtml(text) {
    return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  function parseMath(source, block = false) {
    for (const [open, close, display] of mathDelimiters) {
      if ((block && !display) || !source.startsWith(open)) continue;
      const start = open.length;
      for (let end = start; end < source.length; end++) {
        if (source.startsWith(close, end)) {
          const tex = source.slice(start, end);
          const after = source.slice(end + close.length);
          if (!tex.trim() || open === '$' && (/^\s|\s$/.test(tex) || /^[$\d]/.test(after))) return {token: null};
          const trailing = block ? /^[ \t]*(?:\n|$)/.exec(after) : null;
          if (block && !trailing) return {token: null};
          return {
            token: {
              type: block ? 'displayFormula' : 'formula',
              raw: source.slice(0, end + close.length + (trailing ? trailing[0].length : 0)),
              tex: tex.trim(),
              display
            }
          };
        }
        if (!display && source[end] === '\n') return {token: null};
        if (open !== close && source.startsWith(open, end)) return {token: null};
        if (source[end] === '\\') end++;
      }
      return {token: null, pending: true};
    }
    return {token: null};
  }

  function readMath(source, block = false) {
    return parseMath(source, block).token;
  }

  function pendingBlockFormula(raw) {
    const indent = /^(?: {0,3})(?=\S)/.exec(raw)?.[0] || '';
    return parseMath(raw.slice(indent.length), true).pending === true;
  }

  function readSvg(source) {
    if (!/^<svg(?=[\s/>])/i.test(source)) return;
    let depth = 0;
    for (const match of source.matchAll(svgTokens)) {
      if (!depth && match.index !== 0) return;
      const tag = match[0];
      if (tag.startsWith('<!')) continue;
      if (tag.startsWith('</')) depth--;
      else if (!tag.endsWith('/>')) depth++;
      if (depth === 0) return source.slice(0, match.index + tag.length);
    }
  }

  function blockToken(source, read) {
    const indent = /^(?: {0,3})(?=\S)/.exec(source)?.[0] || '';
    const token = read(source.slice(indent.length));
    if (token) token.raw = indent + token.raw;
    return token;
  }

  function drawing(svg, block) {
    const tag = block ? 'figure' : 'span';
    return '<' + tag + ' class="drawing">' + svg + '</' + tag + '>';
  }

  function createParser() {
    return new root.marked.Marked({
      extensions: [
        {
          name: 'displayFormula', level: 'block',
          start: source => source.search(/(?:^|\n) {0,3}(?=\$\$|\\\[|<svg[\s/>])/i),
          tokenizer: source => blockToken(source, text => readMath(text, true)),
          renderer: token => formulaPlaceholder(token)
        },
        {
          name: 'formula', level: 'inline',
          // Marked calls every hint over the remaining source. Scan once for the next extension.
          start: source => source.search(/\$|\\[\[(]|<svg[\s/>]/i),
          tokenizer(source) {
            if (!this.lexer.state.inRawBlock) return readMath(source);
          },
          renderer: token => formulaPlaceholder(token)
        },
        {
          name: 'drawingBlock', level: 'block',
          tokenizer: source => blockToken(source, text => {
            const svg = readSvg(text);
            if (!svg) return;
            const ending = /^[ \t]*(?:\n|$)/.exec(text.slice(svg.length));
            if (ending) return {type: 'drawingBlock', raw: svg + ending[0], svg};
          }),
          renderer: token => drawing(token.svg, true)
        },
        {
          name: 'drawingInline', level: 'inline',
          tokenizer(source) {
            if (this.lexer.state.inRawBlock) return;
            const svg = readSvg(source);
            if (svg) return {type: 'drawingInline', raw: svg};
          },
          renderer: token => drawing(token.raw, false)
        }
      ],
      renderer: {
        code(token) {
          if (!/^svg(?:\s|$)/i.test(token.lang || '')) return false;
          const svg = token.text.trim();
          return readSvg(svg) === svg ? drawing(svg, true) : false;
        }
      }
    });
  }

  // This markup comes from Marked tokens only. Author-provided attributes cannot select a formula.
  function formulaPlaceholder(token) {
    return '<span ' + formulaAttribute + '="' + token.placeholder + '"></span>';
  }

  function cleanFragment(html, prepare) {
    const document = root.document;
    if (prepare) {
      const doc = new root.DOMParser().parseFromString(html, 'text/html');
      prepare(doc);
      html = doc.body.innerHTML;
    }
    const result = root.DOMPurify.sanitize(html, {
      USE_PROFILES: {html: true, mathMl: true, svg: true, svgFilters: true},
      FORBID_TAGS: unsafeTags,
      FORBID_ATTR: ['style'],
      RETURN_DOM_FRAGMENT: true
    });
    for (const input of result.querySelectorAll('input')) {
      if (input.type === 'checkbox') input.disabled = true;
      else input.remove();
    }
    const holder = document.createElement('div');
    holder.append(result);
    return holder;
  }

  function wrapTables(holder) {
    for (const table of holder.querySelectorAll('table:not([data-chart])')) {
      if (table.parentElement?.closest('table, .text-table-scroll')) continue;
      const viewport = holder.ownerDocument.createElement('div');
      viewport.className = 'text-table-scroll';
      table.before(viewport);
      viewport.append(table);
    }
  }

  function clean(html, prepare) {
    if (!root.DOMPurify) return escapeHtml(String(html));
    const holder = cleanFragment(html, prepare);
    for (const el of holder.querySelectorAll('[' + formulaAttribute + ']')) el.removeAttribute(formulaAttribute);
    wrapTables(holder);
    return holder.innerHTML;
  }

  /** @param {string} source @param {{breaks?: boolean, prepare?: (doc: Document) => void, copyTargets?: any}} [options] */
  function render(source, {breaks = false, prepare, copyTargets} = {}) {
    const text = String(source ?? '');
    if (!text) return '';
    const fallback = () => escapeHtml(text).replace(/\r\n?|\n/g, '<br>');
    if (!root.marked?.Marked || !root.DOMPurify) return fallback();
    try {
      parser ??= createParser();
      const prefix = Math.random().toString(36).slice(2) + '-';
      const formulas = new Map();
      let hooks, renderer;
      if (copyTargets) {
        hooks = new root.marked.Hooks();
        hooks.processAllTokens = tokens => copyTargets.markdownTokens(tokens, text.replace(/\r\n?|\n/g, '\n'));
        renderer = Object.create(parser.defaults.renderer || new root.marked.Renderer());
        for (const method of ['paragraph','heading','code','blockquote','list','listitem','table']) {
          const previous = renderer[method];
          renderer[method] = function(token) {
            const value = previous.call(this,token);
            return token.copyOrigin && typeof value === 'string' ? copyTargets.firstTag(value,token.copyOrigin) : value;
          };
        }
      }
      const html = parser.parse(text, {
        gfm: true, breaks, async: false,
        ...(copyTargets ? {hooks,renderer} : {}),
        walkTokens(token) {
          if (token.type !== 'formula' && token.type !== 'displayFormula') return;
          token.placeholder = prefix + formulas.size;
          formulas.set(token.placeholder, token);
        }
      });
      const holder = cleanFragment(html, prepare);
      const math = root.document.createElement('template');
      for (const element of holder.querySelectorAll('[' + formulaAttribute + ']')) {
        const token = formulas.get(element.getAttribute(formulaAttribute));
        element.removeAttribute(formulaAttribute);
        if (!token) continue;
        formulas.delete(token.placeholder);
        if (!root.katex && !loadKatex()) {
          element.replaceWith(token.raw.trim());
          continue;
        }
        try {
          math.innerHTML = root.katex.renderToString(token.tex, {
            displayMode: token.display, output: 'htmlAndMathml', throwOnError: false, trust: false
          });
          if (copyTargets && token.display && token.copyOrigin) {
            const wrapper = root.document.createElement('template');
            wrapper.innerHTML = copyTargets.firstTag('<figure>' + math.innerHTML + '</figure>',token.copyOrigin);
            element.replaceWith(wrapper.content);
            continue;
          }
          element.replaceWith(math.content);
        } catch {
          element.replaceWith(token.raw.trim());
        }
      }
      wrapTables(holder);
      return holder.innerHTML;
    } catch (error) {
      root.console.warn('Markdown render failed', error);
      return fallback();
    }
  }

  // Top-level block boundaries as Marked already sees them: a blank line inside a fence,
  // a list's continuation lines and an unclosed formula stay inside one token. A block that
  // starts with a display formula opening but has no closing delimiter yet is marked pending.
  function blocks(source) {
    const text = String(source ?? '');
    if (!text || !root.marked?.Marked) return [];
    try {
      parser ??= createParser();
      return parser.lexer(text).map(token => {
        const raw = String(token.raw ?? '');
        const pending = token.type !== 'displayFormula' && raw.trim() !== '' && pendingBlockFormula(raw);
        return {raw, pending};
      });
    } catch (error) {
      root.console.warn('Markdown block scan failed', error);
      return [{raw: text, pending: false}];
    }
  }

  root.ReductionMarkdown = {render, clean, blocks};
})(globalThis);
