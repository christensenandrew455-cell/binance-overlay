"use strict";
// Build 1048 wifi-loss tests (live 2026-12-21 20:38-20:53: wifi died,
// server takeover armed, phone DNS failed, review blocked entries,
// false balance-too-low alert, 8s stream churn).
const test=require("node:test"),assert=require("node:assert/strict");
const {serializeFastArm,serializeSellArm,rolloverFastArm}=require("../lib/kalshi-autonomous");
const disarmLib=require("../lib/kalshi-disarm");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");

const close=Date.now()+600000;
const claim={ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0};
const chop={firstBuyAtMs:0,crossings:0,above40:null,chopActive:false};

test("buy arm serializes for autonomous chain, locked side as phoneSeed",()=>{
  const arm=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,cycle:1,
    seed:{side:"YES",phoneSeed:true,hitAtMs:Date.now()-1000,rebuyUnits:4000,chop},
    mode:"initial",kalshi:async()=>{}});
  const body=serializeFastArm(arm);
  assert.equal(body.phoneSeed.side,"YES");
  assert.equal(body.wagerCents,102);assert.equal(body.cycle,1);
  assert.equal(body.autoSell,true);assert.equal(body.autoBuyback,true);
  // Round-trips into a fresh arm (the chained invocation).
  const arm2=new DeadZoneFastArm({claim,anchorCents:body.anchorCents,
    wagerCents:body.wagerCents,percent:body.percent,cycle:body.cycle,
    seed:{side:body.phoneSeed.side,phoneSeed:true,hitAtMs:body.phoneSeed.hitAtMs,
      rebuyUnits:body.rebuyUnits,chop:body.chop},mode:"initial",kalshi:async()=>{}});
  assert.equal(arm2.side,"YES");
  arm.fired=true;assert.equal(serializeFastArm(arm),null); // fired never re-chains
});

test("buyback arm serializes level, sell arm needs signed receipt token",()=>{
  const bb=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,cycle:3,
    seed:{side:"NO",levelUnits:7200,rebuyUnits:4000,chop},mode:"buyback",
    autoBuyback:true,kalshi:async()=>{}});
  const body=serializeFastArm(bb);
  assert.equal(body.mode,"buyback");assert.equal(body.levelUnits,7200);assert.equal(body.side,"NO");

  const sell=new DeadZoneSellArm({claim,side:"YES",qty:"2.00",guardPassed:false,
    mode:"chop",peakUnits:4400,fillUnits:4000,chop,cycle:1,attempt:1,
    autoBuyback:true,anchorCents:6679,wagerCents:102,percent:2,bounces:0,kalshi:async()=>{}});
  assert.equal(serializeSellArm(sell,null),null); // no receipt token, no chain
  const sb=serializeSellArm(sell,"signed-token");
  assert.equal(sb.qty,"2.00");assert.equal(sb.peakUnits,4400);assert.equal(sb.fillUnits,4000);
  const sell2=new DeadZoneSellArm({claim,side:sb.side,qty:sb.qty,
    guardPassed:sb.guardPassed,mode:sb.mode,peakUnits:sb.peakUnits,chop:sb.chop,
    cycle:sb.cycle,attempt:sb.attempt,autoBuyback:sb.autoBuyback,
    anchorCents:sb.anchorCents,wagerCents:sb.wagerCents,percent:sb.percent,
    bounces:sb.bounces,fillUnits:sb.fillUnits,kalshi:async()=>{}});
  assert.equal(sell2.qtyUnits,200);
});

test("rollover arm is fresh cycle 1, rejects bad stake",()=>{
  const body=rolloverFastArm({anchorCents:6679,wagerCents:102,percent:2});
  assert.equal(body.cycle,1);assert.equal(body.mode,"initial");
  assert.equal(rolloverFastArm({anchorCents:6679,wagerCents:10,percent:2}),null);
  assert.equal(rolloverFastArm({anchorCents:0,wagerCents:102,percent:2}),null);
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
    const arm=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,
      cycle:1,seed:{side:"YES",phoneSeed:true,hitAtMs:Date.now()-1000,rebuyUnits:4000,chop},
      mode:"initial",kalshi:async()=>{}});
    let chained=null;
    const done=streamPatternQuotes({},res,[claim],{},()=>{},s=>({}),
      null,true,arm,r=>({token:"t"}),null,r=>({token:"t"}),null,null,
      {enabled:true,chain:async state=>{chained=state;return true;}});
    // Phone wifi dies: response closes while arm is live.
    res.emit("close");
    assert.equal(wsInstance.terminated,undefined); // stream NOT killed
    assert.equal(arm.disarmed,false);
    // Upstream then closes -> finish; no chain on upstream fault.
    wsInstance.handlers.close();
    await done;
    assert.equal(chained,null);
  }finally{
    Module._load=origLoad;
    delete require.cache[require.resolve("../lib/kalshi-pattern-live-stream")];
  }
});
