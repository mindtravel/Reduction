export function dependencyGraph(plan) {
  const nodes = plan.nodes || [];
  if (nodes.some(node => typeof node.id !== 'string' || (node.deps != null && !Array.isArray(node.deps)))) return null;
  if (!nodes.some(node => node.deps?.length)) return null;
  const byId = new Map(nodes.map(node => [node.id, node]));
  const depths = new Map();
  // place each node one layer beyond its furthest predecessor; leave malformed cycles in the list.
  for (let pass = 0; pass < nodes.length; pass++) {
    const prior = depths.size;
    for (const node of nodes) {
      const deps = node.deps || [];
      if (!depths.has(node.id) && deps.every(id => depths.has(id)))
        depths.set(node.id, 1 + Math.max(-1,...deps.map(id => depths.get(id))));
    }
    if (depths.size === prior) break;
  }
  if (depths.size !== nodes.length) return null;
  const longEdges = nodes.reduce((total, node) => total + (node.deps || [])
    .filter(id => depths.get(node.id) - depths.get(id) > 1).length, 0);
  const header = longEdges ? 12 + longEdges * 5 : 0;
  const counts = new Map(), positions = new Map();
  for (const node of nodes) {
    const col = depths.get(node.id), row = counts.get(col) || 0;
    counts.set(col,row + 1);
    positions.set(node.id,{x:4 + col * 94, y:header + 6 + row * 38});
  }
  function svg(tag, attrs) {
    const child = document.createElementNS('http://www.w3.org/2000/svg',tag);
    for (const [key,value] of Object.entries(attrs)) child.setAttribute(key,value);
    return child;
  }
  const width = Math.max(...counts.keys()) * 94 + 74;
  const height = header + Math.max(...counts.values()) * 38 + 6;
  const graph = svg('svg',{viewBox:'0 0 '+width+' '+height,width,height,role:'img','aria-label':(plan.title || plan.id)+'的依赖图，箭头指向后续节点'});
  graph.style.minWidth = (counts.size * 46) + 'px';
  let lane = 0;
  for (const target of nodes) for (const id of target.deps || []) {
    const a = positions.get(id), b = positions.get(target.id);
    const left = a.x + 62, right = b.x - 3, y = b.y + 12, ay = a.y + 12, mid = (left + right)/2;
    let route;
    if (depths.get(target.id) - depths.get(id) > 1) {
      const rail = 5 + lane++ * 5;
      route = 'M '+left+' '+ay+' h 7 V '+rail+' H '+(right-7)+' V '+y+' H '+right;
    } else route = 'M '+left+' '+ay+' C '+mid+' '+ay+' '+mid+' '+y+' '+right+' '+y;
    const edge = svg('path',{class:'run-edge',d:route+' m -4 -3 l 4 3 -4 3'});
    const title = svg('title',{}); title.textContent = byId.get(id).title+' → '+target.title;
    edge.append(title); graph.append(edge);
  }
  for (const node of nodes) {
    const {x,y} = positions.get(node.id);
    const box = svg('g',{}), title = svg('title',{}), text = svg('text',{x:x+31,y:y+16,'text-anchor':'middle'});
    title.textContent = [node.label,node.id,node.title].filter(Boolean).join(' ')+'，'+node.status;
    text.textContent = node.label || (node.id.length > 8 ? node.id.slice(0,7) + '…' : node.id);
    box.append(title,svg('rect',{x,y,width:62,height:24,rx:5}),text);
    graph.append(box);
  }
  const scroll = document.createElement('div');
  scroll.className = 'run-graph';
  scroll.append(graph);
  return scroll;
}
