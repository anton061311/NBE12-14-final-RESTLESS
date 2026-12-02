const fs=require('fs'),vm=require('vm'),assert=require('assert/strict');
let source=fs.readFileSync('perf/scenarios/ticketing/reservation-retry.js','utf8').replace("import http from 'k6/http';",'').replace("import { sleep } from 'k6';",'').replace('export function reserveWithRetry','function reserveWithRetry');
for(const sequence of [[502,201],[503,201],[0,201],[502,502,502,502,502,502],[409]]){
 const sent=[],logs=[],delays=[];let i=0;
 const ctx={http:{post:(url,body,opts)=>{sent.push({url,body,headers:opts.headers});const status=sequence[i++];return {status,headers:{},json:()=>status===201?{reservationId:71}:{code:'SERVER_BUSY'}};}},sleep:x=>delays.push(x),console:{log:x=>logs.push(JSON.parse(x))},Date,Math};
 vm.runInNewContext(source+';this.run=reserveWithRetry;',ctx);const result=ctx.run({base:'http://example',userId:1,performanceId:2,seatIds:[3],key:'same-key',requestHeaders:{'Idempotency-Key':'same-key',Authorization:'secret'}});
 assert.equal(result.status,sequence.at(-1));assert.equal(sent.length,sequence.length);assert.equal(new Set(sent.map(x=>x.body)).size,1);assert.ok(sent.every(x=>x.headers['Idempotency-Key']==='same-key'));assert.equal(logs.length,sequence.length);assert.ok(!JSON.stringify(logs).includes('secret'));assert.equal(logs.at(-1).retry,false);assert.equal(delays.length,sequence.length-1);
 console.log(sequence.join(' -> ')+' PASS');
}
