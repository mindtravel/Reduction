// Layout is a tree of splits and tab groups. Panel bodies stay mounted while their rectangles move.
const group = id => ({tabs: [id], active: id});
const split = (axis, first, second) => ({axis, ratio: 0.5, first, second});
const clamp = n => Math.min(0.85, Math.max(0.15, n));

function groups(node) {
  return !node ? [] : node.tabs ? [node] : [...groups(node.first), ...groups(node.second)];
}
function replace(node, target, next) {
  if (node === target) return next;
  if (!node || node.tabs) return node;
  node.first = replace(node.first, target, next);
  node.second = replace(node.second, target, next);
  return node.first && node.second ? node : node.first || node.second;
}
function restore(node, available, seen = new Set(), depth = 0) {
  if (!node || depth > 64) return null;
  if (Array.isArray(node.tabs)) {
    const tabs = node.tabs.filter(id => {
      if (typeof id !== 'string' || !available(id) || seen.has(id)) return false;
      seen.add(id);
      return true;
    });
    return tabs.length ? {tabs, active: tabs.includes(node.active) ? node.active : tabs[0]} : null;
  }
  if (!['x', 'y'].includes(node.axis)) return null;
  const first = restore(node.first, available, seen, depth + 1);
  const second = restore(node.second, available, seen, depth + 1);
  return first && second ? {...split(node.axis, first, second), ratio: clamp(Number(node.ratio) || 0.5)} : first || second;
}
function position(el, {x,y,w,h}) {
  Object.assign(el.style, {left:x+'px', top:y+'px', width:Math.max(0,w)+'px', height:Math.max(0,h)+'px'});
}
function button(label, title) {
  const el = document.createElement('button');
  el.type = 'button';
  el.textContent = label;
  el.title = title;
  el.setAttribute('aria-label', title);
  return el;
}

export class DockWorkspace {
  constructor(host, {storageKey, available, title, mount}) {
    this.host = host;
    this.storageKey = storageKey;
    this.available = available;
    this.title = title;
    this.mount = mount;
    this.views = new Map();
    this.headers = new Map();
    this.dividers = new Map();
    this.rects = new Map();
    this.chrome = document.createElement('div');
    this.preview = document.createElement('div');
    this.preview.className = 'dock-preview';
    this.preview.hidden = true;
    host.append(this.chrome, this.preview);
    try { this.root = restore(JSON.parse(String(localStorage.getItem(storageKey))), available); }
    catch { this.root = null; }
    this.rebuild();
    new ResizeObserver(() => this.arrange()).observe(host);
    host.addEventListener('pointermove', e => this.movePointer(e));
    host.addEventListener('pointerup', e => this.endPointer(e, true));
    host.addEventListener('pointercancel', e => this.endPointer(e, false));
    host.addEventListener('lostpointercapture', e => this.endPointer(e, false));
    host.addEventListener('keydown', e => { if (e.key === 'Escape' && this.drag) {
      e.preventDefault(); this.endPointer({pointerId:this.drag.pointer}, false);
    } });
  }

  open(id) {
    if (!this.available(id)) return;
    const existing = groups(this.root).find(g => g.tabs.includes(id));
    if (existing) { existing.active = id; this.focus = existing; }
    else {
      const next = group(id), anchor = this.focus || groups(this.root)[0];
      const axis = this.host.clientWidth < 620 ? 'y' : 'x';
      this.root = anchor ? replace(this.root, anchor, split(axis, anchor, next)) : next;
      this.focus = next;
    }
    this.commit();
  }

  remove(id) {
    const g = groups(this.root).find(v => v.tabs.includes(id));
    if (!g) return;
    this.detach(g, id);
    this.commit();
  }

  detach(g, id) {
    const i = g.tabs.indexOf(id);
    g.tabs.splice(i, 1);
    if (g.active === id) g.active = g.tabs[Math.min(i, g.tabs.length-1)];
    if (!g.tabs.length) this.root = replace(this.root, g, null);
  }

  dock(id, target, edge, before) {
    const from = groups(this.root).find(g => g.tabs.includes(id));
    if (!from || !target || (from === target && (from.tabs.length === 1 || before === id))) return;
    this.detach(from, id);
    if (edge === 'center') {
      const at = target.tabs.indexOf(before);
      target.tabs.splice(at < 0 ? target.tabs.length : at, 0, id);
      target.active = id;
      this.focus = target;
    } else {
      const next = group(id);
      const leading = edge === 'left' || edge === 'top';
      const axis = edge === 'left' || edge === 'right' ? 'x' : 'y';
      this.root = replace(this.root, target, split(axis, leading ? next : target, leading ? target : next));
      this.focus = next;
    }
    this.commit();
  }

  commit() {
    localStorage.setItem(this.storageKey, JSON.stringify(this.root));
    this.rebuild();
  }

  rebuild() {
    const all = groups(this.root);
    if (!all.includes(this.focus)) this.focus = all[0];
    const ids = new Set(all.flatMap(g => g.tabs));
    for (const [id, body] of this.views) if (!ids.has(id)) { body.remove(); this.views.delete(id); }
    this.chrome.replaceChildren();
    this.headers = new Map();
    this.dividers = new Map();
    const make = node => {
      if (!node) return;
      if (!node.tabs) {
        const bar = document.createElement('div');
        bar.className = 'dock-divider ' + node.axis;
        bar.tabIndex = 0;
        bar.setAttribute('role','separator');
        bar.setAttribute('aria-label','调整分屏大小');
        bar.setAttribute('aria-orientation',node.axis === 'x' ? 'vertical' : 'horizontal');
        bar.onpointerdown = e => this.beginPointer(e, {divider:node, initial:node.ratio});
        bar.onkeydown = e => {
          const keys = node.axis === 'x' ? ['ArrowLeft','ArrowRight'] : ['ArrowUp','ArrowDown'];
          if (!keys.includes(e.key)) return;
          e.preventDefault(); e.stopPropagation();
          node.ratio = clamp(node.ratio + (e.key === keys[0] ? -0.05 : 0.05));
          localStorage.setItem(this.storageKey, JSON.stringify(this.root)); this.arrange();
        };
        this.dividers.set(node, bar); this.chrome.append(bar);
        make(node.first); make(node.second); return;
      }
      const header = document.createElement('div');
      header.className = 'dock-header';
      for (const id of node.tabs) {
        let body = this.views.get(id);
        if (!body) {
          body = document.createElement('section');
          body.className = 'dock-body'; body.setAttribute('aria-label', this.title(id));
          this.views.set(id, body); this.host.insertBefore(body, this.chrome);
          this.mount(id, body);
        }
        // Keep an inactive iframe's viewport intact so WebView preserves its reading position.
        const inactive = id !== node.active;
        body.inert = inactive;
        body.style.visibility = inactive ? 'hidden' : '';
        body.setAttribute('aria-hidden', String(inactive));
        const tab = button(this.title(id), this.title(id) + ' · 拖动以重组窗口');
        tab.dataset.view = id;
        tab.className = 'dock-tab'; tab.setAttribute('aria-pressed', String(id === node.active));
        tab.onpointerdown = e => this.beginPointer(e, {id, from:node});
        tab.onclick = e => { if (e.detail === 0) this.open(id); };
        header.append(tab);
      }
      const close = button('×', '关闭 ' + this.title(node.active));
      close.className = 'dock-close'; close.onclick = () => this.remove(node.active);
      header.append(close);
      this.headers.set(node, header); this.chrome.append(header);
    };
    make(this.root);
    this.arrange();
  }

  arrange() {
    this.rects = new Map();
    const place = (node, box) => {
      if (!node) return;
      this.rects.set(node, box);
      if (node.tabs) {
        const h = Math.min(36, box.h);
        position(this.headers.get(node), {...box,h});
        position(this.views.get(node.active), {...box,y:box.y+h,h:box.h-h});
        return;
      }
      const column = node.axis === 'x';
      const length = column ? 'w' : 'h', origin = column ? 'x' : 'y';
      const gap = Math.min(7, box[length]);
      const size = Math.round((box[length] - gap) * node.ratio);
      place(node.first, {...box,[length]:size});
      position(this.dividers.get(node), {...box,[origin]:box[origin]+size,[length]:gap});
      place(node.second, {...box,[origin]:box[origin]+size+gap,[length]:box[length]-gap-size});
    };
    place(this.root, {x:0,y:0,w:this.host.clientWidth,h:this.host.clientHeight});
  }

  beginPointer(e, info) {
    if (e.button !== 0 || this.drag) return;
    e.preventDefault();
    this.host.tabIndex = -1;
    this.host.focus({preventScroll:true});
    this.host.setPointerCapture(e.pointerId);
    this.drag = {...info,pointer:e.pointerId,startX:e.clientX,startY:e.clientY};
    this.host.classList.add('dock-moving');
  }
  movePointer(e) {
    const drag = this.drag;
    if (!drag || drag.pointer !== e.pointerId) return;
    const host = this.host.getBoundingClientRect(), x=e.clientX-host.left, y=e.clientY-host.top;
    if (drag.divider) {
      const box = this.rects.get(drag.divider), column = drag.divider.axis === 'x';
      drag.divider.ratio = clamp(column ? (x-box.x)/Math.max(1,box.w) : (y-box.y)/Math.max(1,box.h));
      this.arrange(); return;
    }
    if (!drag.moved && Math.hypot(e.clientX-drag.startX,e.clientY-drag.startY) < 6) return;
    drag.moved = true;
    drag.target = null; this.preview.hidden = true;
    for (const [g, header] of this.headers) {
      const b = this.rects.get(g);
      if (x<b.x || y<b.y || x>b.x+b.w || y>b.y+b.h) continue;
      if (g === drag.from && g.tabs.length === 1) return;
      const dx = (x-b.x)/b.w, dy = (y-b.y)/b.h;
      /** @type {Array<[string, number]>} */
      const edges = [
        ['left', dx],
        ['right', 1 - dx],
        ['top', dy],
        ['bottom', 1 - dy],
      ];
      edges.sort((a, b) => a[1] - b[1]);
      const onHeader = y-b.y < header.offsetHeight;
      const edge = !onHeader && edges[0][1] < 0.28 ? edges[0][0] : 'center';
      const before = onHeader && [...header.querySelectorAll('[data-view]')].find(tab => e.clientX < tab.getBoundingClientRect().right)?.dataset.view;
      Object.assign(drag,{target:g,edge,before});
      const overlay = {...b};
      if (edge === 'left' || edge === 'right') { overlay.w /= 2; if (edge === 'right') overlay.x += overlay.w; }
      if (edge === 'top' || edge === 'bottom') { overlay.h /= 2; if (edge === 'bottom') overlay.y += overlay.h; }
      position(this.preview,overlay); this.preview.hidden = false;
      this.preview.textContent = edge === 'center' ? '合并为标签' : '分屏';
      return;
    }
  }
  endPointer(e, accept) {
    const d = this.drag;
    if (!d || d.pointer !== e.pointerId) return;
    this.drag = null;
    if (this.host.hasPointerCapture(d.pointer)) this.host.releasePointerCapture(d.pointer);
    this.host.classList.remove('dock-moving'); this.preview.hidden = true;
    if (d.divider) {
      if (!accept) d.divider.ratio = d.initial;
      localStorage.setItem(this.storageKey,JSON.stringify(this.root)); this.arrange();
    } else if (accept && !d.moved) this.open(d.id);
    else if (accept && d.target) this.dock(d.id,d.target,d.edge,d.before);
  }
}
