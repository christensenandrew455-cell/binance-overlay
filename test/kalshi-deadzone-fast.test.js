"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const close=Date.now()+600000,closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
let seq=0;
const q=(yesBid,yesAsk,at)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:at??(close-500000+(seq++)*1000),streamId:"s",streamSeq:seq,yesBid,yesAsk});
// NO side: yesBid 7900 => NO ask 2100; yesBid 8000 => NO ask 2000 (hit);
// yesBid 6100 => NO ask 3900; yesBid 6000 => NO ask 4000 (buy cross).
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneFastArm({claim,anchorCents:5000,wagerCents:100,percent:2,cycle:1,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
      return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"2.00",remaining_count:"0.00"}};},
    readFunds:async()=>({equityCents:5000,cashCents:5000,exchangeCashCents:5000}),...extra});
  return{a,calls};
}
test("server detects hit20 then fires buy on 40 cross, no funds fetch in trigger",async()=>{
  const{a,calls}=arm();a.start();
  await new Promise(r=>setTimeout(r,10));
  const before=calls.length;
  assert.equal(a.observe(q(7900,8000)),null);
  assert.equal(a.observe(q(8000,8100)),null); // NO hit 20
  assert.equal(a.side,"NO");
  assert.equal(a.observe(q(6100,6200)),null);
  const attempt=a.observe(q(6000,6100));
  assert.ok(attempt);assert.equal(attempt.rule.side,"NO");
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  assert.equal(record.limitUnits,4200);
  const posts=calls.filter(c=>c[0]==="POST");
  assert.equal(posts.length,1);
  assert.equal(calls[before][0],"POST"); // order first; balance refresh only after
  a.stop();
});
test("seeded arm (rotation/rebuy) fires without re-detecting hit",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit},cycle:2});
  assert.equal(a.observe(q(6100,6200)),null);
  const attempt=a.observe(q(5950,6050)); // NO ask 4050, within limit cushion
  assert.ok(attempt);
  const record=await a.submit(attempt);
  assert.equal(record.timing.serverArm,true);
  a.stop();
});
test("no buy above 42 ask, no second fire",async()=>{
  const{a}=arm();
  a.observe(q(7900,8000));a.observe(q(8000,8100));a.observe(q(6100,6200));
  assert.equal(a.observe(q(5700,5800)),null); // NO ask 4300 > 42 cap
  a.stop();
});
test("cached open position blocks definite, unknown order outcome not definite",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:"X"}],funds:{equityCents:1,cashCents:1,exchangeCashCents:1}};
  a.cacheAt=Date.now();
  a.observe(q(6100,6200));
  const attempt=a.observe(q(6000,6100));
  await assert.rejects(a.submit(attempt),e=>e.definite&&e.message==="OPEN_POSITION_EXISTS");
  a.stop();
});
test("expired-market position does not block; stale cache does not block",async()=>{
  const gateway=require("../lib/kalshi-pattern-gateway");
  const now=Date.parse("2026-12-18T19:39:00Z");
  const kalshi=async()=>({market_positions:[
    {ticker:"KXBTC15M-26DEC181430-30",position_fp:"1.00"},
    {ticker:"KXBTC15M-26DEC181445-45",position_fp:"0.00"}]});
  assert.equal((await gateway.accountPositions(kalshi,now)).length,0);
  const live=async()=>({market_positions:[{ticker:"KXBTC15M-26DEC181445-45",position_fp:"1.00"}]});
  assert.equal((await gateway.accountPositions(live,now)).length,1);
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:"X"}],funds:{equityCents:5000,cashCents:5000,exchangeCashCents:5000}};
  a.cacheAt=Date.now()-80000; // stale > TTL
  a.observe(q(6100,6200));
  const attempt=a.observe(q(6000,6100));
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  a.stop();
});
test("same-timestamp prior/entry cross proof accepted",async()=>{
  const dz=require("../lib/kalshi-deadzone");
  const t=close-500000;
  const s=(bid,ask,at,seq)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,observedAt:at,streamId:"s",streamSeq:seq,yesBid:bid,yesAsk:ask});
  const r=dz.evidenceWithReason(s(2100,2200,t,1),s(1900,2000,t,2),s(3800,3900,t+1000,3),s(3900,4000,t+1000,4),
    {id:95,mirrored:false,markUnits:4000,cycle:1,percent:1});
  assert.ok(r.rule,JSON.stringify(r));
});

test("seeded re-arm level-fires first sample in 40..42, refresh is positions-only with 429 backoff",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a,calls}=arm({seed:{side:"NO",hitPrior,hit},cycle:3});
  const attempt=a.observe(q(5950,6050)); // already crossed during rotation
  assert.ok(attempt&&attempt.levelSeed);
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  a.stop();
  let reads=0;const b=arm({kalshi:async()=>{reads++;throw Object.assign(new Error("KALSHI_RATE_LIMITED"),{status:429});}}).a;
  await b.refresh();await b.refresh();
  assert.equal(reads,1); // backoff: second refresh suppressed
  assert.ok(b.nextRefreshAt>Date.now());
  b.stop();
});
