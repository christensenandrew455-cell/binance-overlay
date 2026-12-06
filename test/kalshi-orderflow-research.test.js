"use strict";
const test=require("node:test");
const assert=require("node:assert/strict");
const {remainingAverage,flow,depth,qualifies,configurations}=require("../tools/kalshi-orderflow-research");
test("remaining settlement threshold mirrors YES and NO",()=>{
 assert.equal(remainingAverage(54000,54001,30),53999);
 assert.equal(remainingAverage(54000,53999,30),54001);
 assert.equal(remainingAverage(54000,54001,59),53941);
 for(const n of [0,60,61,1.5,NaN])assert.ok(Number.isNaN(remainingAverage(54000,54001,n)));
});
test("volume only uses eligible earlier trades",()=>{
 assert.deepEqual(flow([{at:1000,qty:9,sell:true},{at:1500,qty:3,sell:true},{at:1800,qty:1,sell:false},{at:2100,qty:20,sell:false}],2000,1),{buy:1,sell:3,total:4});
});
test("depth compares identical price bands",()=>assert.equal(depth([[10,5],[11,6],[12,7]],10,11),11));
test("paper strategy rejects invalid, wide-spread and insufficient volume observations",()=>{
 const f={valid:true,flows:{3:{directionShare:.8,surge:4}},depletion:.4,distance:2,recentMove:3,ask:.2,spread:.02,askSize:1};
 const c={window:3,dominance:.75,surge:3,depletion:.3,reach:1};
 assert.ok(qualifies(f,c));
 for(const change of [{valid:false},{spread:.04},{askSize:.5},{distance:4},{depletion:.1},{ask:.4},{flows:{3:{directionShare:.7,surge:4}}}])assert.equal(qualifies({...f,...change},c),false);
 assert.equal(configurations.length,576);
 assert.equal(new Set(configurations.map(x=>x.id)).size,576);
});
