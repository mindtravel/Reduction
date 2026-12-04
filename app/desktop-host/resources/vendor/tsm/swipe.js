import * as ort from './ort.wasm.min.mjs';

export async function openSwipeModel() {
  ort.env.wasm.numThreads = 1;
  ort.env.wasm.wasmPaths = new URL('./', import.meta.url).href;
  const session = await ort.InferenceSession.create(new URL('./jester.onnx', import.meta.url).href, { executionProviders: ['wasm'] });
  const feeds = {};
  for (const input of session.inputMetadata) {
    const length = input.shape.reduce((a,b) => a*b, 1);
    feeds[input.name] = new ort.Tensor('float32', new Float32Array(length), input.shape);
  }
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = 224;
  const ctx = canvas.getContext('2d', {willReadFrequently:true});
  const plane = 224*224;
  const means = [0.485,0.456,0.406], scales = [0.229,0.224,0.225];
  let previous = -1, count = 0, lastEvent = -Infinity, lastFrame = -Infinity;
  return {
    close: () => session.release(),
    async predict(video) {
      const time = video.currentTime;
      if (time-lastFrame < 0.095) return;
      if (time-lastFrame > 0.5) {
        previous = -1;
        for (const name of session.inputNames.slice(1)) feeds[name].data.fill(0);
      }
      lastFrame = time;
      const size = Math.min(video.videoWidth,video.videoHeight)*224/256;
      ctx.drawImage(video,(video.videoWidth-size)/2,(video.videoHeight-size)/2,size,size,0,0,224,224);
      const pixels = ctx.getImageData(0,0,224,224).data;
      // Match the BGR channel order of the evaluated streaming model.
      for (let c=0;c<3;c++) {
        for (let i=0;i<plane;i++) feeds.frame.data[c*plane+i]=(pixels[4*i+2-c]/255-means[c])/scales[c];
      }
      const out = await session.run(feeds);
      for (let i=0;i<10;i++) feeds['memory'+i]=out['next'+i];
      const scores = out.logits.data;
      const label = scores.indexOf(Math.max(...scores));
      count = label === previous ? count+1 : 1;
      previous = label;
      if (count === 2 && time-lastEvent >= 1.2 && (label === 16 || label === 17)) {
        lastEvent=time;
        return label === 16 ? 'wave-left' : 'wave-right';
      }
    }
  };
}
