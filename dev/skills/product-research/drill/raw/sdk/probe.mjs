import {MiniappSession, MockTransport, HardwareType} from '@mentra/miniapp';
const s = new MiniappSession({transport:new MockTransport()});
console.log('import=ok');
console.log('HardwareType='+Object.values(HardwareType).join(','));
console.log('modules='+['display','camera','mic','speaker','glasses','input','led','imu','stream','transcription','translation','location','navigation','meeting'].filter(k=>k in s).join(','));
console.log('displayMethods='+Object.getOwnPropertyNames(Object.getPrototypeOf(s.display)).filter(x=>x!=='constructor').join(','));
console.log('cameraMethods='+Object.getOwnPropertyNames(Object.getPrototypeOf(s.camera)).filter(x=>x!=='constructor').join(','));
