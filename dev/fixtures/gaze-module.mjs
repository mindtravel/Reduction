function name(value) { return [value.length,...Buffer.from(value)]; }
export function section(id, payload) { return [id,payload.length,...payload]; }
function body(instructions) { return [instructions.length+2,0,...instructions,11]; }
function constant(value) { const bytes=Buffer.alloc(8); bytes.writeDoubleLE(value); return [68,...bytes]; }
export function gazeModule(module = 'host') {
  return Uint8Array.from([
    0,97,115,109,1,0,0,0,
    ...section(1,[3,96,3,127,124,124,0,96,0,1,127,96,0,1,124]),
    ...section(2,[1,...name(module),...name('pixels'),2,1,4,4]),
    ...section(3,[4,0,1,2,2]),
    ...section(7,[4,...name('calibrate'),0,0,...name('track'),0,1,...name('x'),0,2,...name('y'),0,3]),
    ...section(10,[4,...body([]),...body([65,0,45,0,0]),...body(constant(.25)),...body(constant(.5))])
  ]).buffer;
}
