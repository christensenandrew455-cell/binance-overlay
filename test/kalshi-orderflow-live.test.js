"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),fs=require("node:fs"),os=require("node:os"),path=require("node:path");
const {buildOrder,createLive}=require("../lib/kalshi-orderflow-live");
const now=1700000000000,market={ticker:"KXBTC15M-23NOV141715-15",exchangeIndex:0,closeAt:now+10000};
const signal={market:market.ticker,side:"no",price:.2,at:now};
test("one contract, no chase, correct NO and YES V2 prices",()=>{
 const n=buildOrder(market,signal,"test-00001"),y=buildOrder(market,{...signal,side:"yes"},"test-00002");
 assert.equal(n.side,"ask");assert.equal(n.price,"0.8000");
 assert.equal(y.side,"bid");assert.equal(y.price,"0.2000");
 assert.equal(n.count,"1.00");assert.equal(n.time_in_force,"immediate_or_cancel");
 assert.throws(()=>buildOrder(market,{...signal,price:.31},"test-00003"));
});
test("paper cannot post; uncertain live write persists and is never retried",async()=>{
 const dir=fs.mkdtempSync(path.join(os.tmpdir(),"flow-test-"));let posts=0;
 const opts={apiKeyId:"offline-test",dir,now:()=>now,log:()=>{},get:async p=>p.includes("positions")?{market_positions:[]}:{balance:500},post:async()=>{posts++;throw Error("network timeout");}};
 try{
  const paper=createLive({...opts,enabled:false});paper.onSignal(market,signal,()=>true);await paper.drain();assert.equal(posts,0);
  const live=createLive({...opts,enabled:true});live.onSignal(market,signal,()=>true);await live.drain();assert.equal(posts,1);
  assert.equal(live.state.attempt.status,"UNKNOWN");
  live.onSignal(market,signal,()=>true);await live.drain();assert.equal(posts,1);
  const restarted=createLive({...opts,enabled:true});restarted.onSignal(market,signal,()=>true);await restarted.drain();assert.equal(posts,1);
 }finally{fs.rmSync(dir,{recursive:true,force:true});}
});
