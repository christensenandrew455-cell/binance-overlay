"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm,autoRepeatArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
const open=close-900000; // window opens sec600 (5 min left)
let seq=0;
// YES ask sample at second sec into market.
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:ask-100,yesAsk:ask});
// NO ask sample: yesBid=10000-noAsk.
const nq=(noAsk,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:10000-noAsk,yesAsk:10100-noAsk});
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,
    strategyVersion:dz.VERSION,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      if(path.startsWith("/portfolio/positions"))return{market_positions:[],cursor:""};
      if(method==="DELETE")return{};
      // Resting receipt: unfilled, all remaining.
      return{order:{order_id:"order-0001",client_order_id:body.client_order_id,
        fill_count:"0.00",remaining_count:body.count,status:"resting"}};},
    readFunds:async()=>({equityCents:6000,cashCents:6000,exchangeCashCents:6000}),
    now:()=>close-60000,...extra});
  return{a,calls};
}
// Hit10 lock YES at sec241, stays under 30c before the window.
function driveLock(a){
  assert.equal(a.observe(q(1500,240)),null);
  assert.equal(a.observe(q(1000,241)),null); // hit10 locks YES
  assert.equal(a.side,"YES");assert.equal(a.hitAtMs,open+241000);
  assert.equal(a.observe(q(2000,400)),null);
  assert.equal(a.observe(q(2900,599)),null); // under 30 before window
}

test("hit10 lock, fire once in window ask<30, resting 30c GTC post-only",async()=>{
  const{a,calls}=arm();driveLock(a);
  const attempt=a.observe(q(2500,600)); // first window sample
  assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
  assert.equal(attempt.rule.triggerUnits,3000);assert.equal(attempt.rule.resting,true);
  assert.equal(a.observe(q(2600,601)),null); // once per market
  const record=await a.submit(attempt);
  const post=calls.find(c=>c[0]==="POST");
  assert.ok(post);const order=post[2];
  assert.equal(order.side,"bid");assert.equal(order.price,"0.3000");
  assert.equal(order.count,"10.00"); // floor(300/30)
  assert.equal(order.time_in_force,"good_till_canceled");
  assert.equal(order.post_only,true);
  assert.equal(order.expiration_time,Math.floor(close/1000));
  assert.equal(order.reduce_only,false);
  assert.equal(record.receipt.filled,"0.00");
  assert.equal(record.receipt.remaining,"10.00");
  assert.equal(record.receipt.resting,true);
  assert.equal(record.classification.eligible,true);
  assert.equal(record.classification.hit40AtMs,open+600000);
});

test("crossed 30 before window: ineligible, idle, never buys",()=>{
  const{a}=arm();
  a.observe(q(1500,240));a.observe(q(900,241));
  assert.equal(a.observe(q(3000,599)),null); // >=30 before 5 min left
  assert.equal(a.crossed30Before,true);assert.equal(a.eligible,false);
  assert.equal(a.idleReason,"MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW");
  assert.equal(a.observe(q(2000,600)),null); // back under 30 in window: still no
  assert.equal(a.observe(q(2000,800)),null);
});

test("ask>=30 at first window observation: missed, no buy",()=>{
  const{a}=arm();driveLock(a);
  assert.equal(a.observe(q(3000,600)),null);
  assert.equal(a.idleReason,"MAKER30_MISSED_WINDOW_ASK_GE_30");
  assert.equal(a.observe(q(2500,601)),null); // dip back under: still no
});

test("no lock without hit10 cross; already-<=10 first sample stands down",()=>{
  const{a}=arm();
  assert.equal(a.observe(q(900,300)),null); // no prior: history unknown
  assert.equal(a.side,null);
  assert.equal(a.observe(q(800,601)),null); // still no cross observed
  assert.equal(a.side,null);
});

test("lock inside window fires on the lock sample",()=>{
  const{a}=arm();
  assert.equal(a.observe(q(1500,650)),null);
  const attempt=a.observe(q(1000,651)); // hit10 in window, ask<30
  assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
});

test("NO side orientation: resting ask-side price 0.7000",async()=>{
  const{a,calls}=arm();
  assert.equal(a.observe(nq(1500,240)),null);
  assert.equal(a.observe(nq(1000,241)),null);
  assert.equal(a.side,"NO");
  assert.equal(a.observe(nq(2000,500)),null);
  const attempt=a.observe(nq(2500,600));
  assert.ok(attempt);assert.equal(attempt.rule.mirrored,true);
  await a.submit(attempt);
  const order=calls.find(c=>c[0]==="POST")[2];
  assert.equal(order.side,"ask");assert.equal(order.price,"0.7000");
});

test("stake cap: wager 25000 -> 833 contracts; wager bounds definite",async()=>{
  const{a,calls}=arm({wagerCents:25000});driveLock(a);
  const attempt=a.observe(q(2500,600));
  await a.submit(attempt);
  assert.equal(calls.find(c=>c[0]==="POST")[2].count,"833.00");
  assert.throws(()=>arm({wagerCents:25001}),/FAST_ARM_PARAMS/);
  assert.throws(()=>arm({wagerCents:29}),/FAST_ARM_PARAMS/);
  assert.throws(()=>arm({percent:3}),/FAST_ARM_PARAMS/);
});

test("old version and repeat mode rejected definite",()=>{
  assert.throws(()=>arm({strategyVersion:"btc-slowbulk-minutes-hours-nopurple-v15"}),/FAST_ARM_VERSION/);
  assert.throws(()=>arm({mode:"repeat"}),/FAST_ARM_PARAMS/);
  assert.equal(arm({mode:"slowbulk"}).a.mode,"initial"); // 1062 phone alias
});

test("seeded crossed30Before: born idle, never fires",()=>{
  const{a}=arm({seed:{side:"YES",hitAtMs:open+241000,crossed30Before:true}});
  assert.equal(a.idleReason,"MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW");
  assert.equal(a.observe(q(2000,600)),null);
  const{b}=(()=>{const r=arm({seed:{side:"YES",hitAtMs:open+241000,eligible:false}});return{b:r.a};})();
  assert.equal(b.idleReason,"MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW");
});

test("disarm/stop after placement cancels unfilled resting order",async()=>{
  const{a,calls}=arm();driveLock(a);
  await a.submit(a.observe(q(2500,600)));
  a.disarm();
  await a.cancelPromise;
  const del=calls.find(c=>c[0]==="DELETE");
  assert.ok(del);assert.equal(del[1],"/portfolio/events/orders/order-0001?exchange_index=0");
  // Second stop does not cancel twice.
  a.stop();await a.cancelPromise;
  assert.equal(calls.filter(c=>c[0]==="DELETE").length,1);
});

test("rotation re-arm same cycle adopts resting order, no cancel/re-place",async()=>{
  const{a,calls}=arm();a.register();driveLock(a);
  await a.submit(a.observe(q(2500,600)));
  // Overlapping rotation: new stream arm registers before old stops.
  const{a:b}=arm({seed:{side:"YES",hitAtMs:open+241000}});
  b.register();
  assert.equal(b.fired,true);assert.equal(b.restingOrder.orderId,"order-0001");
  assert.equal(b.observe(q(2000,700)),null); // no second placement
  assert.equal(calls.filter(c=>c[0]==="DELETE").length,0);
  b.stop();await b.cancelPromise; // STOP on adopted arm cancels
  // cancel goes through b's kalshi, not a's calls; just ensure no throw
  assert.equal(b.cancelSent,true);
});

test("cached open position blocks placement definite",async()=>{
  const{a}=arm();driveLock(a);
  a.cache={positions:[{ticker:claim.ticker}],funds:{equityCents:0,cashCents:0,exchangeCashCents:0}};
  a.cacheAt=close-60000;
  const attempt=a.observe(q(2500,600));
  await assert.rejects(a.submit(attempt),/OPEN_POSITION_EXISTS/);
});

test("definite post-only rejection propagates definite, no retry",async()=>{
  const calls=[];
  const{a}=arm({kalshi:async(method,path,body)=>{calls.push([method,path]);
    if(path.startsWith("/portfolio/positions"))return{market_positions:[],cursor:""};
    throw Object.assign(new Error("KALSHI_ORDER_REJECTED_400_POST_ONLY"),{status:400});}});
  driveLock(a);
  const attempt=a.observe(q(2500,600));
  await assert.rejects(a.submit(attempt),/KALSHI_ORDER_REJECTED_400_POST_ONLY/);
  assert.equal(calls.filter(c=>c[0]==="POST").length,1);
});

test("no auto-repeat: autoRepeatArm always null",()=>{
  assert.equal(autoRepeatArm({claim,record:{reason:dz.SELL_REASON,eligible:true,
    receipt:{filled:"2.00"},rule:{side:"YES"}},cycle:1}),null);
  assert.equal(autoRepeatArm({}),null);
});
