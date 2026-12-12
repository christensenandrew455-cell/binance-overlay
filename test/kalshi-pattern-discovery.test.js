"use strict";
const test=require("node:test"),a=require("node:assert/strict");
const {marketPath,selectMarket}=require("../lib/kalshi-pattern-discovery");
const now=Date.parse("2026-12-03T20:21:00Z");
const target=Date.parse("2026-12-03T20:45:00Z");
const current={ticker:"KXBTC15M-CURRENT",close_time:"2026-12-03T20:30:00Z",status:"active",exchange_index:2};
const next={ticker:"KXBTC15M-NEXT",close_time:"2026-12-03T20:45:00Z",status:"initialized",exchange_index:2};
test("next quarter uses exclusive close time bounds rather than guessing ticker",()=>{
 a.equal(marketPath("BTC",undefined,now),"/markets?series_ticker=KXBTC15M&status=open&limit=100");
 a.equal(marketPath("BTC",target,now),"/markets?series_ticker=KXBTC15M&min_close_ts="+(target/1000-1)+"&max_close_ts="+(target/1000+1)+"&limit=100");
 for(const bad of [target+1,target+900000,target-900000,null,""+target])a.equal(marketPath("BTC",bad,now),null);
 a.equal(marketPath("UNKNOWN",target,now),null);
});
test("prefetch selects exactly the expected coin and close, never an expired or ambiguous market",()=>{
 const raw={markets:[current,next,{...next,ticker:"KXETH15M-NEXT"}],cursor:""};
 a.equal(selectMarket(raw,"BTC",undefined,now),current);
 a.equal(selectMarket(raw,"BTC",target,now),next);
 a.equal(selectMarket({...raw,cursor:"more"},"BTC",target,now),null);
 a.equal(selectMarket({markets:[next,{...next,ticker:"KXBTC15M-DUPLICATE"}]},"BTC",target,now),null);
 for(const invalid of [{...next,status:"settled"},{...next,exchange_index:-1},{...next,close_time:current.close_time}])
  a.equal(selectMarket({markets:[invalid]},"BTC",target,now),null);
 a.equal(selectMarket({markets:[next]},"BTC",target,target),null);
 a.equal(selectMarket({markets:[next]},"BTC",undefined,now),null);
});

test("aligned prefetch crossing the quarter boundary is a harmless miss",()=>{
 const {rolloverMiss}=require("../lib/kalshi-pattern-discovery");
 const boundary=target-900000;
 a.equal(rolloverMiss("BTC",target,boundary+1),true);
 a.equal(rolloverMiss("BTC",target,boundary+10001),false);
 a.equal(rolloverMiss("BTC",target+1,boundary+1),false);
 a.equal(rolloverMiss("OTHER",target,boundary+1),false);
});
