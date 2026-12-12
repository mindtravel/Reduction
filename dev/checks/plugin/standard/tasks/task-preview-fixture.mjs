// The current phone task UI reads an authorized workspace snapshot. It does not consume legacy activity events.
export function installTaskPreviewFixture() {
  const fixture = window.previewTaskFixture = {activity:null, completed:false, reads:[]};
  window.Android.taskRead = (id, action, raw) => {
    const args = JSON.parse(raw);
    fixture.reads.push({action,args});
    const sample = fixture.activity?.runs[0];
    let value;
    if (action === 'questions') value = [];
    else if (action === 'directory') value = [{id:'preview',bound:true,scope:'scope-preview'}];
    else {
      if (!sample || args.project !== 'preview' || args.scope !== 'scope-preview')
        throw new Error('Task preview requires its captured workspace and sample');
      if (action === 'tasks') value = {items:[{kind:'task',number:sample.number,target:'task/'+sample.number,
        title:sample.title,status:fixture.completed?'完成':sample.status}],total:1,offset:0,topicCounts:{},internalLabels:[]};
      else if (action === 'record' && args.kind === 'task' && args.number === sample.number)
        value = {task:sample.title,result:fixture.completed?'核对完成':'仍在核对',dispatchError:''};
      else throw new Error('Unexpected task preview operation: '+action);
    }
    queueMicrotask(() => window.Native.onTaskRead(id,JSON.stringify({value})));
  };
}
