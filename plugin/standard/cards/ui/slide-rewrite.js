import { waitForCardJob } from './card-job.js';

export async function rewrite(input,signal) {
  const result = await waitForCardJob({
    start: 'startCardRewrite',
    cancel: 'cancelCardRewrite',
    input,
    signal,
    unavailable: '改写服务未就绪',
    timeoutMessage: '改写超时，原文已保留',
    invalid: '未能改写，请重试',
  });
  if (result.error) throw Error(result.error);
  if (typeof result.text !== 'string') throw Error('未能改写，请重试');
  return result.text;
}
