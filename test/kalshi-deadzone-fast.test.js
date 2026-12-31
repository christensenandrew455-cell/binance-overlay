"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm,autoRepeatArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime,targetUsd:100000};
const {BtcSeries}=require("../lib/kalshi-btc");
// Passing BTC: within $34 of target, rising (YES not falling),
// 5-min range tiny. dir=-1 for NO side.
function passingBtc(dir=1){const b=new BtcSeries();
  for(let t=close-1200000;t<=close-140000;t+=1000)
    b.push(t,100000+dir*((t-(close-1200000))/1000)*0.01);
  return b;}
const open=close-900000; // window opens sec750 (150s left)
let seq=0;
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:ask-100,yesAsk:ask});
const nq=(noAsk,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:10000-noAsk,yesAsk:10100-noAsk});
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:50,cycle:1,
    strategyVersion:dz.VERSION,btc:passingBtc(),
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      if(path.startsWith("/portfolio/positions"))return{market_positions:[],cursor:""};
      if(method==="DELETE")return{};
      return{order:{order_id:"order-0001",client_order_id:body.client_order_id,
        fill_count:body.count,remaining_count:"0.00",status:"executed"}};},
    readFunds:async()=>({equityCents:6000,cashCents:6000,exchangeCashCents:6000}),
    now:()=>close-60000,...extra});
  return{a,calls};
}
// Server watches from market start: hit10 locks YES at sec241, then
// the arm keeps watching the locked side for the leave crossing.
function driveLock(a){
  assert.equal(a.observe(q(1500,240)),null);
  assert.equal(a.observe(q(1000,241)),null); // hit10 locks YES
  assert.equal(a.side,"YES");assert.equal(a.hitAtMs,open+241000);
  assert.equal(a.observe(q(900,400)),null); // still under, watching
  assert.equal(a.observe(q(1200,500)),null); // leave too early (>150s): no buy
  assert.equal(a.observe(q(900,749)),null); // back under before window
}

test("hit10 lock, server watches, leave in last 150s fires once IOC 99c",async()=>{
  const{a,calls}=arm();driveLock(a);
  const attempt=a.observe(q(1430,751)); // leave 9c -> 14.3c, 149s left
  assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
  assert.equal(attempt.rule.triggerUnits,1430);assert.equal(attempt.rule.resting,false);
  assert.equal(a.observe(q(900,752)),null);
  assert.equal(a.observe(q(1500,753)),null); // once per market
  const record=await a.submit(attempt);
  const order=calls.find(c=>c[0]==="POST")[2];
  assert.equal(order.side,"bid");assert.equal(order.price,"0.9900");
  assert.equal(order.count,"20.00"); // floor(300/14.3)
  assert.equal(order.time_in_force,"immediate_or_cancel");
  assert.equal(order.post_only,undefined);
  assert.equal(order.reduce_only,false);
  assert.equal(record.receipt.filled,"20.00");
  assert.equal(record.receipt.remaining,"0.00");
  assert.equal(record.resting,false);
  assert.equal(record.classification.eligible,true);
});

test("never leaves back up: no buy through market end",()=>{
  const{a}=arm();driveLock(a);
  assert.equal(a.observe(q(800,800)),null);
  assert.equal(a.observe(q(500,899)),null);
  assert.equal(a.fired,false);
});

test("leave crossing before 150s left does not buy; later leave in window does",()=>{
  const{a}=arm();
  a.observe(q(1500,240));a.observe(q(900,241));
  assert.equal(a.observe(q(2000,749)),null); // 151s left
  assert.equal(a.observe(q(900,750)),null);
  const attempt=a.observe(q(1100,751)); // 149s left
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,1100);
});

test("no max buy price: leave jump to 60c still fires",()=>{
  const{a}=arm();driveLock(a);
  const attempt=a.observe(q(6000,751));
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,6000);
});

test("no lock without hit10 cross; already-<=10 first sample stands down",()=>{
  const{a}=arm();
  assert.equal(a.observe(q(900,300)),null);
  assert.equal(a.side,null);
  assert.equal(a.observe(q(800,801)),null);
  assert.equal(a.side,null);
});

test("first side to hit 10 locks; other side ignored after",()=>{
  const{a}=arm();
  a.observe(q(1500,240));a.observe(q(900,241)); // YES locks
  // NO ask now crashes through 10 (yesBid rises): locked side stays YES.
  assert.equal(a.observe({ticker:claim.ticker,closeTime,exchangeIndex:0,
    observedAt:open+300000,streamId:"s",streamSeq:++seq,yesBid:9200,yesAsk:9300}),null);
  assert.equal(a.side,"YES");
});

test("NO side orientation: IOC ask-side price 0.0100 (99c NO limit)",async()=>{
  const{a,calls}=arm({btc:passingBtc(-1)});
  assert.equal(a.observe(nq(1500,240)),null);
  assert.equal(a.observe(nq(1000,241)),null);
  assert.equal(a.side,"NO");
  assert.equal(a.observe(nq(900,749)),null);
  const attempt=a.observe(nq(1430,751));
  assert.ok(attempt);assert.equal(attempt.rule.mirrored,true);
  await a.submit(attempt);
  const order=calls.find(c=>c[0]==="POST")[2];
  assert.equal(order.side,"ask");assert.equal(order.price,"0.0100");
  assert.equal(order.count,"20.00");
});

test("stake cap: wager 30400 at 14.3c -> 2125 contracts; bounds definite",async()=>{
  const{a,calls}=arm({wagerCents:30400});driveLock(a);
  await a.submit(a.observe(q(1430,751)));
  assert.equal(calls.find(c=>c[0]==="POST")[2].count,"2125.00");
  assert.throws(()=>arm({wagerCents:30401}),/FAST_ARM_PARAMS/);
  assert.throws(()=>arm({wagerCents:10}),/FAST_ARM_PARAMS/);
  assert.throws(()=>arm({percent:51}),/FAST_ARM_PARAMS/); // max 50% ever
});

test("old version and repeat mode rejected definite",()=>{
  assert.throws(()=>arm({strategyVersion:"btc-maker30-hit10-5min-v16"}),/FAST_ARM_VERSION/);
  assert.throws(()=>arm({mode:"repeat"}),/FAST_ARM_PARAMS/);
});

test("seeded locked side: server watches for leave from hit onward",()=>{
  const{a}=arm({seed:{side:"YES",hitAtMs:open+241000}});
  assert.equal(a.observe(q(900,749)),null);
  const attempt=a.observe(q(1430,751));
  assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
});

test("rotation re-arm same cycle after firing: no second buy",async()=>{
  const{a}=arm();a.register();driveLock(a);
  await a.submit(a.observe(q(1430,751)));
  const{a:b}=arm({seed:{side:"YES",hitAtMs:open+241000}});
  b.register();
  assert.equal(b.fired,true);
  assert.equal(b.observe(q(900,760)),null);
  assert.equal(b.observe(q(1500,761)),null); // once per market
  b.stop();
});

test("cached open position blocks placement definite",async()=>{
  const{a}=arm();driveLock(a);
  a.cache={positions:[{ticker:claim.ticker}],funds:{equityCents:0,cashCents:0,exchangeCashCents:0}};
  a.cacheAt=close-60000;
  await assert.rejects(a.submit(a.observe(q(1430,751))),/OPEN_POSITION_EXISTS/);
});

test("definite rejection propagates definite, no retry",async()=>{
  const calls=[];
  const{a}=arm({kalshi:async(method,path)=>{calls.push([method,path]);
    if(path.startsWith("/portfolio/positions"))return{market_positions:[],cursor:""};
    throw Object.assign(new Error("KALSHI_ORDER_REJECTED_400_INVALID_ORDER"),{status:400});}});
  driveLock(a);
  await assert.rejects(a.submit(a.observe(q(1430,751))),/KALSHI_ORDER_REJECTED_400_INVALID_ORDER/);
  assert.equal(calls.filter(c=>c[0]==="POST").length,1);
});

test("no auto-repeat: autoRepeatArm always null",()=>{
  assert.equal(autoRepeatArm({claim,record:{reason:dz.SELL_REASON,eligible:true,
    receipt:{filled:"2.00"},rule:{side:"YES"}},cycle:1}),null);
  assert.equal(autoRepeatArm({}),null);
});

test("filters: BTC too far / falling / wide range / cutoff = no buy (24h, no time gate)",()=>{
  const {BtcSeries}=require("../lib/kalshi-btc");
  const mk=(btc,extra={})=>{const{a}=arm({btc,...extra});driveLock(a);return a;};
  // too far from target
  let b=new BtcSeries();for(let t=close-1200000;t<=close-140000;t+=1000)b.push(t,100100);
  let a=mk(b);assert.equal(a.observe(q(1430,751)),null);
  assert.equal(a.idleReason,"FILTERED_BTC_TOO_FAR_FROM_TARGET");
  assert.equal(a.observe(q(900,752)),null);assert.equal(a.observe(q(1500,753)),null);
  // falling prior 60s (YES)
  a=mk(passingBtc(-1));assert.equal(a.observe(q(1430,751)),null);
  assert.equal(a.idleReason,"FILTERED_BTC_FALLING_60S");
  // 5-min range >= $190
  b=new BtcSeries();for(let t=close-1200000;t<=close-140000;t+=1000)
    b.push(t,(t>close-440000&&t<close-430000)?99800:100000);
  a=mk(b);assert.equal(a.observe(q(1430,751)),null);
  assert.equal(a.idleReason,"FILTERED_BTC_RANGE_5M_TOO_WIDE");
  // no BTC data fails closed
  a=mk(new BtcSeries());assert.equal(a.observe(q(1430,751)),null);
  assert.equal(a.idleReason,"FILTERED_BTC_DATA_MISSING");
  // $2000/day cutoff, and first-day exemption
  a=mk(passingBtc(),{dailyNetCents:200000});assert.equal(a.observe(q(1430,751)),null);
  assert.equal(a.idleReason,"DAILY_PROFIT_CUTOFF_2000");
  a=mk(passingBtc(),{dailyNetCents:999999,firstDay:true});
  assert.ok(a.observe(q(1430,751)));
});
