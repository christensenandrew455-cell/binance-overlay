"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {BtcSeries}=require("../lib/kalshi-btc");
// 2026-12-04 19:12 EST = 2026-12-05T00:12Z
const at=Date.parse("2026-12-05T00:12:30Z");
function series(fn,end=at){const b=new BtcSeries();
  for(let t=end-600000;t<=end;t+=1000)b.push(t,fn(t));return b;}

test("all 24 hours: after 9 PM ET passes filters (Andrew 2026-12-30)",()=>{
  for(const iso of ["2026-12-05T02:12:30Z","2026-12-05T05:12:30Z",
      "2026-12-05T10:12:30Z"]){ // 21:12, 00:12, 05:12 EST
    const end=Date.parse(iso);
    const b=series(()=>100000,end);
    assert.equal(b.filterCheck({side:"YES",targetUsd:100000,atMs:end}).ok,true,iso);
  }
});
test("distance: within $34 passes, $34.01 fails",()=>{
  assert.equal(series(()=>100034).filterCheck(
    {side:"YES",targetUsd:100000,atMs:at}).ok,true);
  assert.equal(series(()=>100034.01).filterCheck(
    {side:"YES",targetUsd:100000,atMs:at}).reason,"BTC_TOO_FAR_FROM_TARGET");
  assert.equal(series(()=>99966).filterCheck(
    {side:"NO",targetUsd:100000,atMs:at}).ok,true);
});
test("not falling 60s oriented: YES rising ok, NO rising fails",()=>{
  const rising=series(t=>100000+(t-(at-600000))/1000*0.01);
  assert.equal(rising.filterCheck({side:"YES",targetUsd:100000,atMs:at}).ok,true);
  assert.equal(rising.filterCheck({side:"NO",targetUsd:100000,atMs:at}).reason,
    "BTC_FALLING_60S");
});
test("5-min range < $190 passes, >= $190 fails",()=>{
  const wide=series(t=>(t>at-290000&&t<at-280000)?99810:100000);
  assert.equal(wide.filterCheck({side:"YES",targetUsd:100000,atMs:at}).reason,
    "BTC_RANGE_5M_TOO_WIDE");
  const ok=series(t=>(t>at-290000&&t<at-280000)?99811:100000);
  assert.equal(ok.filterCheck({side:"YES",targetUsd:100000,atMs:at}).ok,true);
});
test("EMA10 falling 15s oriented both sides; short history holds",()=>{
  const falling=series(t=>100050-(t-(at-600000))/1000*0.1);
  assert.equal(falling.emaFalling({side:"YES",targetUsd:100000,atMs:at}),true);
  assert.equal(falling.emaFalling({side:"NO",targetUsd:100000,atMs:at}),false);
  const rising=series(t=>99950+(t-(at-600000))/1000*0.1);
  assert.equal(rising.emaFalling({side:"NO",targetUsd:100000,atMs:at}),true);
  assert.equal(new BtcSeries().emaFalling(
    {side:"YES",targetUsd:100000,atMs:at}),false);
});
test("seed/export round-trip for arm history",()=>{
  const b=series(()=>100000);
  const c=new BtcSeries();c.seed(b.export());
  assert.equal(c.filterCheck({side:"YES",targetUsd:100000,atMs:at}).ok,true);
});
