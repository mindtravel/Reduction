const marker = '<script type="application/json" id="card-pages">';
const svgNS = 'http://www.w3.org/2000/svg';
const tags = new Set('svg g rect circle ellipse path line text polyline polygon image'.split(' '));
const attributes = new Set(('viewBox x y x1 y1 x2 y2 cx cy r rx ry width height d points transform opacity '+
 'font-size font-weight text-anchor stroke-width stroke-linecap stroke-linejoin preserveAspectRatio').split(' '));

export function artwork(html) {
  const start = html.lastIndexOf(marker);
  if (start < 0) return {};
  const end = html.indexOf('</script>',start);
  if (end < 0 || end-start > 2_000_000) throw Error('演示画面数据不完整');
  const {drawings,start:first} = JSON.parse(html.slice(start+marker.length,end));
  if(!Array.isArray(drawings)||!drawings.every(s=>typeof s==='string'))throw Error('画面数据格式不正确');
  let images;
  return {drawings,first,image:key=>{
    if(!images){
      const assets = html.match(/\bconst assets=(\{[^\r\n]*\});/);
      images=assets?JSON.parse(assets[1]):{};
    }
    return Object.hasOwn(images,key)?images[key]:undefined;
  }};
}

// Construct fresh SVG elements. Never import the source DOM, CSS, URLs or event handlers.
export function drawing(doc,source,image,labels,choose) {
  const parsed = new DOMParser().parseFromString(source,'image/svg+xml');
  if (parsed.documentElement.localName!=='svg') throw Error('无法读取此页画面');
  function copy(node,parent,depth) {
    if (!tags.has(node.localName) || depth>24) return;
    const el = doc.createElementNS(svgNS,node.localName);
    if(node.localName==='g'&&node.getAttribute('id')==='mark')el.dataset.motion='';
    for (const {name,value} of node.attributes) {
      if (attributes.has(name) || (['fill','stroke'].includes(name) && /^(?:#[a-f0-9]{3,8}|[a-z]+)$/i.test(value)))
        el.setAttribute(name,value);
    }
    if (node.style?.mixBlendMode==='difference') el.style.mixBlendMode='difference';
    if (node.localName==='image') {
      const data=image(node.getAttribute('data-image'));
      if (typeof data!=='string'||!/^data:image\/(png|jpeg|webp);base64,/i.test(data)) return;
      el.setAttribute('href',data);
    } else if (node.localName==='text') {
      const slot=node.getAttribute('data-slot');
      const label = slot!==null && /^\d+$/.test(slot) && labels[Number(slot)];
      el.textContent=label ? label.text : node.textContent;
      if(label && choose) {
        el.dataset.slot=slot;
        el.style.cursor='text';
        el.setAttribute('tabindex','0');
        el.onclick=()=>choose(label);
        el.onkeydown=e=>{if(e.key==='Enter')choose(label);};
      }
    } else for (const child of node.children) copy(child,el,depth+1);
    parent.append(el);
    return el;
  }
  const svg=copy(parsed.documentElement,doc.createDocumentFragment(),0);
  svg.style.cssText='display:block;width:100%;height:auto;background:#101010;font-family:"Microsoft YaHei",sans-serif';
  return svg;
}
