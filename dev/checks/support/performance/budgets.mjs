const freeze=value=>{if(value&&typeof value==='object'){Object.values(value).forEach(freeze);Object.freeze(value);}return value;};

export const PERFORMANCE_BUDGETS=freeze({
 P1:{handlerP95Ms:2,debounceMs:400,extraDraftCalls:2,syncBridgeCalls:0,chatPageStateCalls:0},
 P2:{handlerP95Ms:4,hashByteMultiplier:2,debounceMs:400,extraStorageCalls:2},
 P3:{maxTaskMs:50,nodesPerChunk:16,textByteMultiplier:2,textBytesPerChunk:128,processedCodeUnitMultiplier:4,linearConstantsDerived:true},
 P4:{newNodes:0,digestsPerMessage:1},
 P5:{handlerP95Ms:4,forcedLayoutMaxMs:2,forcedLayoutMeasurement:'per-key union of forced style and layout intervals'},
 P6:{rowsPerChangedItem:1,bridgeCalls:1},
 P7:{flushCalls:1,indexWrites:1,smallEvents:100,largeEvents:10000,perEventRatio:2,evidenceFilesPerEvent:1,ratioDerived:true},
 P8:{smallHistory:20,largeHistory:100,ratio:2,historyJsonCalls:0,historyEncodes:0,bodyDigestCalls:1},
 P9:{loadCalls:2,saveCalls:1},
 P10:{regressionRatio:1,frozenReferenceRequired:true},
 P11:{maxPending:2,containerPayloadMultiplier:1,metadataOverheadBytes:1024},
 P12:{syncBridgeCalls:0,fsyncCalls:0},
 P13:{resizeHandlerCallsPerStep:2,pdfResizeHandlerCallsPerStep:4,viewportFitCallsPerStep:1,viewportFitCallsSlack:2,
   toggleHandlerCallsPerToggle:2,toggleLayoutCountPerToggle:2,toggleLayoutCountSlack:2,chatPageStateCalls:0,
   maxTaskMs:80,longTaskMs:120}
});

export const PERFORMANCE_COVERAGE=freeze([
 {id:'P1',facets:['browser'],metrics:['handlerMs','syncBridgeCalls','draftCalls','chatPageStateCalls'],bound:'p95(handlerMs) < 2; syncBridgeCalls = 0; draftCalls <= ceil(plannedDurationMs / 400) + 2; chatPageStateCalls = 0'},
 {id:'P2',facets:['browser'],metrics:['handlerMs','hashBytes','storageReads','storageWrites'],bound:'p95(handlerMs) < 4; hashBytes <= 2 * finalUtf8Bytes; each Storage count <= ceil(plannedDurationMs / 400) + 2'},
 {id:'P3',facets:['browser'],metrics:['taskMs','addedNodes','removedNodes','mutationTextBytes','processedCodeUnits','scrollHeightReads (observation)'],bound:'max(taskMs) <= 50; addedNodes + removedNodes <= 16 * chunks; mutationTextBytes <= 2 * finalUtf8Bytes + 128 * chunks; processedCodeUnits <= 4 * appendedCodeUnits',derived:'The node/text coefficients are fixed engineering allowances, declared before measurement.'},
 {id:'P4',facets:['browser'],metrics:['newNodes','digestCalls'],bound:'newNodes = 0; digestCalls <= workload.messages'},
 {id:'P5',facets:['browser'],metrics:['handlerMs','forcedLayoutMs'],bound:'p95(handlerMs) < 4; max(forcedStyleAndLayoutDuration union per key, normalized as forcedLayoutMs) < 2'},
 {id:'P6',facets:['browser'],metrics:['changedRows','bridgeCalls'],bound:'changedRows <= workload.changed; bridgeCalls = 1'},
 {id:'P7',facets:['native'],requiredScenarios:['batch-100','batch-10000','draft-save'],metrics:['batchNs (batch facet only)','evidenceFilesCreated','appForceCalls','appFdSyncCalls','osFsyncCalls','osFdatasyncCalls','indexWritesCompleted'],bound:'real draft-save episode: application flush total <= 1; native fsync/fdatasync attempt total <= 1; indexWritesCompleted <= 1; batch syscall counts are observations; evidenceFilesCreated <= events + fixedStartupEvidenceFiles; p95(ns/event) at 10000 events / p95(ns/event) at 100 events <= 2',derived:'The 100-to-10000 per-event ratio <= 2 is an additional finite-scale engineering budget, not a user-supplied absolute latency.'},
 {id:'P8',facets:['native'],metrics:['ackNs','historyJsonCalls','historyEncodes','bodyDigestCalls'],bound:'p95(ack at history 100) / p95(ack at history 20) < 2; same bodyUtf8Bytes; historyJsonCalls = 0; historyEncodes = 0; max(bodyDigestCalls per operation) <= 1 (cache hit 0 is allowed)'},
 {id:'P9',facets:['browser'],metrics:['loadCalls','saveCalls'],bound:'loadCalls <= 2; saveCalls = 1'},
 {id:'P10',facets:['browser'],metrics:['readyInputMs (gate)','other paired observations (diagnostic)'],bound:'p95(readyInputMs) <= frozen reference; startup bridge/long-task and other observations are diagnostic, not extra zero-baseline gates'},
 {id:'P11',facets:['browser','native'],metrics:['containerBytes (browser)','pendingEvents (browser and native)'],bound:'containerBytes <= planned payloadUtf8Bytes + 1024; max(browser and native pendingEvents) <= 2; metadata allowance is constant and never multiplied by key count'},
 {id:'P12',facets:['browser','native'],metrics:['syncBridgeCalls/flushCalls (browser)','fsyncCalls (native)'],bound:'same-task synchronous bridge calls = 0; same-task real native fsync calls = 0; native observation and task attribution are required'},
 {id:'P13',facets:['browser'],metrics:['handlerCalls','viewportFitCalls','chatPageStateCalls','layoutCount (toggle)','maxTaskMs and longTaskMs (resize and toggle)'],bound:'resize handler calls <= 2 per step (4 with the PDF reader); viewport fit calls <= 1 per step + 2; chatPageState calls = 0; toggle layouts <= 2 per toggle + 2; resize/toggle max main-thread task < 80 ms and long tasks <= 120 ms; PDF timings stay diagnostic',derived:'The per-step and per-toggle coefficients are fixed engineering allowances declared before measurement.'}
]);
