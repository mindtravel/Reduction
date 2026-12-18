// Single owner of the slide HTML format: one parser for import detection, editing and viewing.
const marker = '<script type="application/json" id="card-pages">';
// Read the slide data only. Never evaluate a drawing function in the card host.
export function parseSlideDeck(html) {
  const header = /\bconst\s+slides\s*=\s*(?=\[)/g;
  if (!header.test(html)) throw Error('没有找到可编辑的分页数据');
  const start = header.lastIndex, end = html.indexOf('\n', start);
  const data = html.slice(start, end < 0 ? undefined : end).match(/^(\[.*\])\s*;/);
  if (!data) throw Error('不支持这种演示格式');
  const slides = JSON.parse(data[1]);
  if (!slides.length || !slides.every(s => typeof s?.draw === 'string')) throw Error('分页数据不完整');
  return {slides, start, end: start + data[1].length};
}
export function isSlideDocument(html) { try { parseSlideDeck(html); return true; } catch { return false; } }
export function slideLabels(draw) {
  const tokens = [];
  for (const match of draw.matchAll(/\b(?:node|label|paragraph)\(\s*('(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*")/g)) {
    const raw = match[1], start = match.index + match[0].length - raw.length;
    const text = raw[0] === '"' ? JSON.parse(raw) : raw.slice(1,-1).replace(/\\(['\\])/g,'$1');
    tokens.push({start,end:start+raw.length,text});
  }
  return tokens;
}
export function parseArtwork(html) {
  const start = html.lastIndexOf(marker);
  if (start < 0) return {};
  const end = html.indexOf('</script>',start);
  if (end < 0 || end-start > 2_000_000) throw Error('演示画面数据不完整');
  const {drawings,start:first} = JSON.parse(html.slice(start+marker.length,end));
  if(!Array.isArray(drawings)||!drawings.every(s=>typeof s==='string'))throw Error('画面数据格式不正确');
  let images;
  return {drawings,first,image:key=>{
    if(!images){ const assets = html.match(/\bconst assets=(\{[^\r\n]*\});/); images=assets?JSON.parse(assets[1]):{}; }
    return Object.hasOwn(images,key)?images[key]:undefined;
  }};
}
export function parseSlideDocument(html) { const {slides, start, end} = parseSlideDeck(html); return {slides, start, end, ...parseArtwork(html)}; }
