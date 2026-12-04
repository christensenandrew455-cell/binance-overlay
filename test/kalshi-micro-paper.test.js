"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {PaperExperiment,fee,cost,quantity,LEVELS}=require("../lib/kalshi-micro-paper");
const at=1700000000000;
const q=(time,ask,bid,ticker="KXBTC15M-TEST",size=1000)=>({ticker,receivedAt:at+time,exchangeAt:at+time,closeAt:at+90000,
 yes:{ask,bid,askSize:size,bidSize:size},no:{ask:10000-bid,bid:10000-ask,askSize:size,bidSize:size}});
test("price units and cent-rounded taker fees fit all-in ten cents",()=>{
 assert.equal(LEVELS[0],10);assert.equal(LEVELS.at(-1),200);
 assert.equal(fee(100,10),10000);
 assert.equal(quantity(100,100000,1000),9);
 for(const p of LEVELS){const n=quantity(p,100000,10000);assert.ok(cost(p,n)<=100000);assert.ok(cost(p,n+1)>100000);}
});
test("no simulated entry if ask moved before delay",()=>{
 const x=new PaperExperiment();x.observe(q(0,100,90));x.observe(q(250,110,90));
 assert.equal(x.cash,1000000);assert.equal(x.stat(100).missed,1);
});
test("resting target touch is not a fill, strict crossing with depth is separate",()=>{
 const x=new PaperExperiment();x.observe(q(0,100,90));x.observe(q(250,100,90));
 assert.equal(x.cash,900000);assert.equal(x.stat(100).entries,1);
 x.observe(q(500,210,200));assert.equal(x.stat(100).quoteTouches,1);assert.equal(x.stat(100).exits,0);
 x.observe(q(501,220,210,"KXBTC15M-TEST",1));assert.equal(x.stat(100).exits,0);
 x.observe(q(502,220,210));assert.equal(x.stat(100).exits,1);
 // Nine contracts at 2c return 18c less 2c conservative exit fee.
 assert.equal(x.cash,1060000);
});
test("shared dollar budget cannot be overdrawn by concurrent entries",()=>{
 const x=new PaperExperiment();
 for(let i=0;i<20;i++)x.observe(q(0,100,90,"KXBTC15M-"+i));
 for(let i=0;i<20;i++)x.observe(q(250,100,90,"KXBTC15M-"+i));
 assert.equal(x.cash,0);assert.equal(x.positions.size,10);
 for(const ticker of [...x.positions.keys()])x.expire(ticker,at+90000);
 assert.equal(x.stat(100).pnlMicros,-1000000);assert.equal(x.locked(100),true);
});
test("stale and early observations are not eligible",()=>{
 const x=new PaperExperiment();const bad=q(0,100,90);bad.exchangeAt-=2000;
 x.observe(bad);assert.equal(x.pending.size,0);
 x.observe({...q(0,100,90),closeAt:at+150000});assert.equal(x.pending.size,0);
});
