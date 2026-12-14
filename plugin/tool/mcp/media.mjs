// Only provider-owned picture fields may initiate a download. Never follow links in prose.
const limit = 1536 * 1024;
function image(bytes, index) {
  if (!bytes.length || bytes.length > limit) return;
  const magic = bytes.subarray(0,12).toString('hex');
  const type = magic.startsWith('ffd8ff') ? 'jpeg' : magic.startsWith('89504e470d0a1a0a') ? 'png'
    : magic.startsWith('47494638') ? 'gif' : /^52494646.{8}57454250/.test(magic) ? 'webp' : null;
  if (type) return {name:'配图 '+(index+1),mediaType:'image/'+type,base64:bytes.toString('base64')};
}

async function picture(entry,index,request) {
  if (entry.type==='image') {
    if (typeof entry.data==='string' && entry.data.length <= limit*4/3)
      return image(Buffer.from(entry.data,'base64'),index);
    return;
  }
  const url=new URL(entry.urlDefault || entry.urlPre);
  if (!['https:','http:'].includes(url.protocol) || url.username || url.password || url.port ||
      !/^sns-webpic(?:-[a-z0-9]+)?\.xhscdn\.com$/.test(url.hostname)) return;
  url.protocol='https:';
  const res=await request(url,{redirect:'error',signal:AbortSignal.timeout(6500)});
  if (!res.ok || Number(res.headers.get('content-length'))>limit) {
    await res.body?.cancel();
    return;
  }
  const parts=[];
  let size=0;
  for await (const part of res.body) {
    size+=part.length;
    if (size>limit) return;
    parts.push(part);
  }
  return image(Buffer.concat(parts),index);
}

export async function mediaReply(id,method,content,text,first=1,request=fetch) {
  if (!Number.isSafeInteger(first) || first<1) throw Error('Invalid picture index');
  const entries=content.filter(item=>item.type==='image');
  if (id==='xhs' && method==='get_feed_detail') {
    for (const part of content.filter(item=>item.type==='text')) {
      let list;
      try { list=JSON.parse(part.text)?.data?.note?.imageList; } catch { continue; }
      if (Array.isArray(list)) entries.push(...list.map(item=>({urlDefault:item?.urlDefault,urlPre:item?.urlPre})));
    }
  }
  const images=(await Promise.all(entries.slice(first-1,first+3)
    .map((item,i)=>picture(item,first-1+i,request).catch(()=>null)))).filter(Boolean);
  if (entries.length) {
    text+='\n工具配图共 '+entries.length+' 张，已附 '+images.length+' 张。未附的图片内容无法核实。';
    if (id==='xhs' && first+4<=entries.length) text+=' 继续看图可传 picture_start='+(first+4)+'。';
  }
  return 'RD_MEDIA_V1\n'+JSON.stringify({text,images});
}
