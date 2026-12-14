import assert from 'node:assert/strict';
import http from 'node:http';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';
import {execFileSync} from 'node:child_process';
import {setTimeout as delay} from 'node:timers/promises';
import {randomUUID} from 'node:crypto';
import submitReply from '../../support/model/submit-reply-packet.cjs';

export async function checkPetCapture(phone,adb,until,pkg) {
  assert.match(adb('get-serialno'), /^emulator-\d+$/, 'Use a disposable emulator');
  assert.equal(adb('shell','getprop','ro.kernel.qemu'),'1');
  const pattern=pkg+'.test/com.mindtravel.reduction.platform.android.PetCapturePatternActivity';
  let receipt, failure, requests=0;
  const model=http.createServer(async(req,res)=>{
    try {
      assert.equal(req.url,'/v1/chat/completions');
      const chunks=[];for await(const c of req)chunks.push(c);
      const body=JSON.parse(Buffer.concat(chunks));
      const last=body.messages.filter(m=>m.role==='user').at(-1);
      assert(Array.isArray(last.content));
      const images=last.content.filter(p=>p.type==='image_url');
      assert.equal(images.length,1);requests++;
      const source=images[0].image_url.url;
      assert(source.startsWith('data:image/jpeg;base64,'));
      const bytes=Buffer.from(source.split(',')[1],'base64');
      const verify=[
        'from PIL import Image',
        'import io,sys',
        'im=Image.open(io.BytesIO(sys.stdin.buffer.read())).convert("RGB")',
        'for point,wanted in zip(((.25,.25),(.75,.25),(.25,.75),(.75,.75)),((255,0,0),(0,255,0),(0,0,255),(255,255,0))):',
        ' value=im.getpixel((int(im.width*point[0]),int(im.height*point[1])))',
        ' assert max(abs(a-b) for a,b in zip(wanted,value))<45,(point,wanted,value)',
        'print(str(im.width)+"x"+str(im.height))'
      ].join('\n');
      const size=execFileSync('python3',['-c',verify],{input:bytes,encoding:'utf8'}).trim();
      const reply=submitReply.frame(randomUUID(),'截图已收到。','fixture capture received');
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end(reply);
      receipt={size,length:bytes.length};
    } catch(e){
      const focus=adb('shell','dumpsys','window','windows').split('\n').filter(line=>/mCurrentFocus|mFocusedApp/.test(line));
      const task=adb('shell','dumpsys','activity','activities').split('\n').filter(line=>line.includes('topResumedActivity'));
      console.error('Synthetic capture foreground',focus,task);
      const activityEvents=adb('logcat','-b','events','-d','-t','300').split('\n').filter(line=>
        /wm_(?:finish_activity|create_activity|resume_activity|task_to_front|set_resumed_activity)/.test(line) &&
        /PetCapturePatternActivity|PetCaptureActivity|MainActivity/.test(line));
      console.error(activityEvents.join('\n'));
      failure=e;res.writeHead(400).end();
    }
  });
  await new Promise(resolve=>model.listen(0,'127.0.0.1',resolve));
  const port=model.address().port;
  function uiNodes() {
    adb('shell','uiautomator','dump','/data/local/tmp/reduction-consent.xml');
    const xml=adb('shell','cat','/data/local/tmp/reduction-consent.xml');
    return [...xml.matchAll(/<node\b([^>]*)>/g)].map(m=>Object.fromEntries(
      [...m[1].matchAll(/([\w-]+)="([^"]*)"/g)].map(a=>[a[1],a[2]])));
  }
  const center=node=>{
    const [a,b,c,d]=node.bounds.match(/\d+/g).map(Number);
    return [String(Math.floor((a+c)/2)),String(Math.floor((b+d)/2))];
  };
  const tap=node=>adb('shell','input','tap',...center(node));
  try {
    adb('reverse','tcp:'+port,'tcp:'+port);
    const api={baseUrl:'http://127.0.0.1:'+port+'/v1',model:'fixture-vision',key:''};
    assert(await phone('(()=>{const s=JSON.parse(Android.loadSettings());s.autoSpeak=false;s.roleModels.assistant.plugin="deepseek";s.roleModels.assistant.deepseek='+JSON.stringify(api)+';return Android.saveSettings(JSON.stringify(s))})()'));
    adb('shell','am','start','-W','-n',pattern);
    await until('foreground test pattern',()=>adb('shell','dumpsys','activity','activities').split('\n').some(s=>s.includes('ResumedActivity')&&s.includes('PetCapturePatternActivity')));
    await delay(450);
    const density=Number(adb('shell','wm','density').match(/(\d+)\s*$/)[1])/160;
    const overlay=(width,height)=>{
      for(const w of adb('shell','dumpsys','window','windows').split(/^  Window #\d+/m).slice(1)){
        if(!w.split('\n')[0].includes('u0 '+pkg+'}:'))continue;
        const frame=/Frames: [^\n]*? frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(w);
        if(!frame)continue;
        const [x,y,r,b]=frame.slice(1).map(Number);
        if(Math.abs(r-x-width*density)<3 && Math.abs(b-y-height*density)<3)return [x,y,r,b];
      }
    };
    const [,screenWidth,screenHeight]=adb('shell','wm','size').match(/(\d+)x(\d+)\s*$/).map(Number);
    const motion=(action,point)=>adb('shell','cmd','input','motionevent',action,...point);
    const chooseCapture = async stabilize => {
      const [x,y,r,b]=await until('settled pet on foreground test pattern',async()=>{
        const first=overlay(68*.38,68);
        if(!first)return;
        await delay(350);
        if(JSON.stringify(first)===JSON.stringify(overlay(68*.38,68)))return first;
      },15);
      assert(r > screenWidth * .85 && r <= screenWidth, 'Pet must park on the right side');
      assert(b <= screenHeight - 20*density, 'Pet must clear the bottom navigation area');
      const pet=[(Math.max(0,x)+Math.min(screenWidth,r))>>1,(y+b)>>1];
      motion('DOWN',pet);
      let released = false;
      try {
        motion('MOVE',[Math.round(pet[0]-24*density),pet[1]]);
        const [left,top,right,bottom]=await until('screenshot menu choice',()=>overlay(168,54),15);
        const fraction=pet[0]>screenWidth/2 ? .25 : .75;
        const target=[Math.round(left+(right-left)*fraction),(top+bottom)>>1];
        if (stabilize) {
          motion('MOVE',target);
          await delay(350);
          assert(!captureServiceActive(), 'Holding the capture choice started capture before release');
          motion('UP',target);
        } else {
          const [x,y]=target;
          const injector=fileURLToPath(new URL('./pet-microphone.py',import.meta.url));
          const tool=join(process.env.ANDROID_SDK_ROOT,'platform-tools/adb');
          const took=execFileSync('python3',[injector,'--adb',tool,'--serial',adb('get-serialno'),
            '--inject-early-release',String(x),String(y)],{encoding:'utf8',timeout:60000});
          console.log(took.trim());
        }
        released = true;
      } finally {
        if(!released) motion('CANCEL',pet);
      }
    };
    const captureServiceActive = () => adb('shell','dumpsys','activity','services',
      pkg+'/com.mindtravel.reduction.platform.android.ui.overlay.PetCaptureService').includes('isForeground=true');
    const dialog=()=>uiNodes().filter(n=>n.package==='com.android.systemui');
    const consentShowing=()=>dialog().some(n=>n['resource-id']==='android:id/button1' || /single app|entire screen/i.test(n.text));
    await chooseCapture(false);
    await delay(900);
    assert(!consentShowing() && !captureServiceActive() && requests === 0,
      'Early release should not open a capture consent dialog or reach the local fixture model');
    await chooseCapture(true);
    await until('system capture consent',consentShowing,20);
    adb('shell','input','keyevent','KEYCODE_BACK');
    await until('PV10 dismissed consent restores pet', () => overlay(68*.38,68), 15);
    assert(!consentShowing() && !captureServiceActive() && requests === 0 && !failure,
      'pet-voice.md PV10 rejected consent must not submit or retain the foreground service');
    await chooseCapture(true);
    await until('system capture consent after rejection',consentShowing,20);
    const single=dialog().find(n=>/single app|one app/i.test(n.text));
    if(single){
      tap(single);
      const whole=await until('entire test screen',()=>dialog().find(n=>/entire screen|whole screen/i.test(n.text)),15);
      tap(whole);
    }
    const approve=await until('system confirmation',()=>dialog().find(n=>n['resource-id']==='android:id/button1' || /^(start now|share screen|start recording)$/i.test(n.text)),15);
    tap(approve);
    await until('local screenshot handoff',()=>receipt || failure,30);
    if(failure)throw failure;
    assert.equal(requests,1);
    console.log('PASS early release did not capture; system-approved capture reached the local model once; all four foreground colors matched; JPEG',receipt.size,receipt.length,'bytes');
  } finally {
    try{adb('reverse','--remove','tcp:'+port);}finally{model.closeAllConnections();await new Promise(resolve=>model.close(resolve));}
  }
}
