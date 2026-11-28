// A package receives grayscale pixels in bounded memory. No host functions are imported.
let memory, exports;
function checkSections(bytes) {
  let offset = 8;
  function length() {
    let n = 0;
    for (let shift = 0; shift < 35 && offset < bytes.length; shift += 7) {
      const b = bytes[offset++];
      n += (b & 127) * 2 ** shift;
      if (!(b & 128)) return n;
    }
    throw Error('WASM 长度无效');
  }
  while (offset < bytes.length) {
    const section = bytes[offset++];
    const size = length();
    if (offset + size > bytes.length || [4, 5, 8, 9].includes(section)) throw Error('WASM 超出眼动接口');
    offset += size;
  }
}
self.onmessage = async ({data}) => {
  try {
    if (data.module) {
      const bytes = new Uint8Array(data.module);
      checkSections(bytes);
      const module = await WebAssembly.compile(bytes);
      const imports = WebAssembly.Module.imports(module);
      if (imports.length !== 1 || imports[0].module !== 'host' || imports[0].name !== 'pixels' || imports[0].kind !== 'memory') throw Error('眼动模块须使用 host.pixels 内存');
      memory = new WebAssembly.Memory({initial:4, maximum:4});
      exports = (await WebAssembly.instantiate(module, {host:{pixels:memory}})).exports;
      for (const name of ['calibrate','track','x','y']) if (typeof exports[name] !== 'function') throw Error('缺少眼动接口 ' + name);
      postMessage({ready:true});
    } else {
      new Uint8Array(memory.buffer,0,64*48).set(new Uint8Array(data.frame));
      if (data.target) {
        exports.calibrate(data.target.step,data.target.x,data.target.y);
        postMessage({calibrated:data.target.step});
      } else if (exports.track()) postMessage({x:exports.x(),y:exports.y()});
      else postMessage({lost:true});
    }
  } catch (error) { postMessage({error:error.message}); }
};
