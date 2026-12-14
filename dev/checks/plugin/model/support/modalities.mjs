import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const {machine}=await readDocumentedMachine(
  new URL('../../../../../docs/plugin/model/model-modalities.md',import.meta.url),{
    section:'请求状态与验收',
    labels:{IO01:'获得有效选择',IO02:'登录或设备不可用',IO03:'材料与要求核验通过',IO04:'能力不足或材料不完整',
      IO05:'发送前配置过期',IO06:'返回完整内容',IO07:'交还完整工具请求',IO08:'服务失败或回复残缺',
      IO09:'用户取消并确认释放',IO10:'未能确认释放'}
  });
console.log(machine.verifyCoverage(JSON.parse(await readFile(process.argv[2],'utf8'))));
