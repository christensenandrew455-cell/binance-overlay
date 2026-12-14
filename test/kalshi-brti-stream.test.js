"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {parseBrti}=require("../lib/kalshi-brti-stream");
test("accept only actual BRTI ticks with valid source time",()=>{
 const msg={index_id:"BRTI",value_usd:"90001.12345678",source_ts_ms:1760000000200};
 assert.deepEqual(parseBrti({type:"cfbenchmarks_value_5hz",msg}),{sourceMs:1760000000200,price:"90001.12345678"});
 for(const change of [{index_id:"ETHUSD_RTI"},{value_usd:"NaN"},{value_usd:"0"},{source_ts_ms:0}]){
  assert.equal(parseBrti({type:"cfbenchmarks_value_5hz",msg:{...msg,...change}}),null);
 }
 assert.equal(parseBrti({type:"trade",msg}),null);
});
