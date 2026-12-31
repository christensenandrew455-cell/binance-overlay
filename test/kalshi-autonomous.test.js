"use strict";
// Build 1048 wifi-loss tests (live 2026-12-21 20:38-20:53: wifi died,
// server takeover armed, phone DNS failed, review blocked entries,
// false balance-too-low alert, 8s stream churn). Leave-10 update:
// one buy per market, no sells/repeats chain.
const test=require("node:test"),assert=require("node:assert/strict");
const {serializeFastArm,serializeSellArm,rolloverFastArm}=require("../lib/kalshi-autonomous");
const disarmLib=require("../lib/kalshi-disarm");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");

const close=Date.parse("2026-12-05T00:15:00Z");
const claim={ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0};

const dz=require("../lib/kalshi-deadzone");
const open=close-900000;
const clsSeed={side:"YES",hitAtMs:open+241000};

test("buy arm serializes lock seed for autonomous chain, round-trips",()=>{
  const arm=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,
    seed:clsSeed,mode:"initial",strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  const body=serializeFastArm(arm);
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(body.side,"YES");assert.equal(body.hitAtMs,open+241000);
  assert.equal(body.wagerCents,300);assert.equal(body.autoSell,true);
  assert.equal(body.autoRepeat,false);assert.equal(body.mode,"initial");
  assert.equal(body.classification.classified,false);
  assert.equal(body.classification.hit20AtMs,open+241000);
  const arm2=new DeadZoneFastArm({claim,anchorCents:body.anchorCents,
    wagerCents:body.wagerCents,percent:body.percent,cycle:body.cycle,
    seed:{side:body.side,hitAtMs:body.hitAtMs,crossed30Before:body.crossed30Before},
    mode:body.mode,strategyVersion:body.strategyVersion,kalshi:async()=>{}});
  assert.equal(arm2.side,"YES");assert.equal(arm2.idleReason,null);
  // Fired arm (buy attempted) never chains a second buy.
  arm.fired=true;assert.equal(serializeFastArm(arm),null);
  // Unlocked arm chains fresh (server detects hit10 itself).
  const fresh=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,
    strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  assert.equal(serializeFastArm(fresh).side,undefined);
});

test("sell arm chains with token; repeat mode dead",()=>{
  const sell=new DeadZoneSellArm({claim,side:"YES",qty:"2.00",cycle:1,attempt:1,
    strategyVersion:dz.VERSION,kalshi:async()=>{}});
  assert.equal(serializeSellArm(sell,null),null); // no token, no chain
  const body=serializeSellArm(sell,"signed-token");
  assert.equal(body.position,"signed-token");assert.equal(body.qty,"2");
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.throws(()=>new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,
    cycle:3,seed:clsSeed,mode:"repeat",strategyVersion:dz.VERSION,
    now:()=>close-60000,kalshi:async()=>{}}),/FAST_ARM_PARAMS/);
});

test("rollover arm is fresh cycle 1 leave-10, rejects bad stake",()=>{
  const body=rolloverFastArm({anchorCents:6000,wagerCents:300,percent:5});
  assert.equal(body.cycle,1);assert.equal(body.mode,"initial");
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(body.autoSell,true);assert.equal(body.autoRepeat,false);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:300,percent:50,dailyNetCents:200000}),null);
  assert.ok(rolloverFastArm({anchorCents:6000,wagerCents:300,percent:50,dailyNetCents:999999,firstDay:true}));
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:10,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:30401,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:0,wagerCents:300,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:30400,percent:5}).wagerCents,30400);
});

test("STOP disarm registry is session-scoped",()=>{
  disarmLib._clear();
  const req={headers:{authorization:"Bearer "+"a".repeat(60)}};
  const other={headers:{authorization:"Bearer "+"b".repeat(60)}};
  assert.equal(disarmLib.isDisarmed(req),false);
  assert.equal(disarmLib.disarm(req),true);
  assert.equal(disarmLib.isDisarmed(req),true);
  assert.equal(disarmLib.isDisarmed(other),false); // next START session unaffected
  assert.equal(disarmLib.disarm({headers:{}}),false);
  disarmLib._clear();
});

test("armed autonomous stream survives client disconnect and chains at rotation",async()=>{
  // Mock ws + res: client drops mid-stream (wifi), arm must stay live
  // and chain() must receive serialized state at STREAM_ROTATE.
  const Module=require("node:module");
  const origLoad=Module._load;
  let wsInstance=null;
  class FakeWS{
    constructor(){wsInstance=this;this.readyState=1;}
    on(ev,fn){(this.handlers??={})[ev]=fn;}
    send(){}
    terminate(){this.terminated=true;}
  }
  FakeWS.OPEN=1;
  Module._load=function(req,...rest){
    if(req==="ws")return FakeWS;
    return origLoad.call(this,req,...rest);
  };
  try{
    delete require.cache[require.resolve("../lib/kalshi-pattern-live-stream")];
    const {streamPatternQuotes}=require("../lib/kalshi-pattern-live-stream");
    const {EventEmitter}=require("node:events");
    const res=new EventEmitter();
    res.status=()=>{};res.setHeader=()=>{};res.flushHeaders=()=>{};
    res.write=()=>true;res.end=()=>{res.writableEnded=true;};
    res.writableEnded=false;res.destroyed=false;res.writableNeedDrain=false;
    const arm=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,
      cycle:1,seed:clsSeed,mode:"initial",strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
    let chained=null;
    const done=streamPatternQuotes({},res,[claim],{},()=>{},s=>({}),
      null,true,arm,r=>({token:"t"}),null,r=>({token:"t"}),null,null,
      {enabled:true,chain:async state=>{chained=state;return true;}});
    // Phone wifi dies: response closes while arm is live.
    res.emit("close");
    assert.equal(wsInstance.terminated,undefined); // stream NOT killed
    assert.equal(arm.disarmed,false);
    // Upstream then closes -> server-only: chain on upstream fault
    // too, never wait for the phone (Andrew 2026-12-31).
    wsInstance.handlers.close();
    await done;
    assert.ok(chained);assert.equal(chained.reason,"UPSTREAM_CLOSED");
    assert.equal(chained.fastArm.side,"YES");
  }finally{
    Module._load=origLoad;
    delete require.cache[require.resolve("../lib/kalshi-pattern-live-stream")];
  }
});

test("newer stream supersedes disconnected zombie; no duplicate chain",()=>{
  disarmLib._clear();
  const req={headers:{authorization:"Bearer "+"x".repeat(40)}};
  const first=disarmLib.noteStreamOpen(req,1000);
  assert.equal(disarmLib.superseded(req,first),false);
  // Planned rotation / phone reconnect opens a newer stream.
  const second=disarmLib.noteStreamOpen(req,2000);
  assert.equal(disarmLib.superseded(req,first),true);
  assert.equal(disarmLib.superseded(req,second),false);
  // Different session unaffected.
  const other={headers:{authorization:"Bearer "+"y".repeat(40)}};
  assert.equal(disarmLib.superseded(other,first),false);
});

test("rollover sizing moves by equity delta, day reset clears cap state",()=>{
  const {etDayKey}=require("../lib/kalshi-autonomous");
  const now=Date.parse("2026-12-31T23:00:00Z"); // 18:00 ET Dec 31
  const day=etDayKey(now);assert.equal(day,"2026-12-31");
  // Custom $10 at 5%, real equity +$5 since anchor: anchor $15,
  // wager 75c, daily net +500c.
  const body=rolloverFastArm({anchorCents:1000,wagerCents:50,percent:5,
    sizingMode:"custom",equityAnchorCents:6583,equityCents:7083,
    dayKey:day,dailyNetCents:0,firstDay:true,nowMs:now});
  assert.equal(body.anchorCents,1500);assert.equal(body.wagerCents,75);
  assert.equal(body.dailyNetCents,500);assert.equal(body.equityAnchorCents,7083);
  // Full mode: anchor tracks equity, 50% below $3,000 capped $304.
  const full=rolloverFastArm({anchorCents:6000,wagerCents:3000,percent:50,
    sizingMode:"full",equityAnchorCents:6000,equityCents:100000,
    dayKey:day,dailyNetCents:0,firstDay:false,nowMs:now});
  assert.equal(full.anchorCents,100000);assert.equal(full.wagerCents,30400);
  // New ET day: daily net resets, first-day exemption ends, and
  // yesterday's equity delta does not pollute today's net.
  const next=rolloverFastArm({anchorCents:1000,wagerCents:50,percent:5,
    sizingMode:"custom",equityAnchorCents:6583,equityCents:7083,
    dayKey:"2026-12-30",dailyNetCents:999999,firstDay:true,nowMs:now});
  assert.equal(next.dailyNetCents,0);assert.equal(next.firstDay,false);
  assert.equal(next.dayKey,day);
});

test("STOP disarm keys by session chain across token refresh",()=>{
  disarmLib._clear();
  const tok=authAt=>{const data=Buffer.from(JSON.stringify(
    {scope:"kalshi-orders-v1",issuedAt:authAt,expiresAt:authAt+28800000,authAt}))
    .toString("base64url");return "Bearer "+data+".sig";};
  const phone={headers:{authorization:tok(1000000)}};
  const refreshed={headers:{authorization:tok(1000000)}};
  // Same chain, different issuedAt: still same disarm identity.
  const data2=Buffer.from(JSON.stringify({scope:"kalshi-orders-v1",
    issuedAt:2000000,expiresAt:2000000+28800000,authAt:1000000})).toString("base64url");
  refreshed.headers.authorization="Bearer "+data2+".othersig";
  assert.equal(disarmLib.disarm(phone),true);
  assert.equal(disarmLib.isDisarmed(refreshed),true);
  const other={headers:{authorization:tok(3000000)}};
  assert.equal(disarmLib.isDisarmed(other),false);
  disarmLib._clear();
});
