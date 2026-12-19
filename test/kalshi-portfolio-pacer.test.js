"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {createPortfolioPacer}=require("../lib/kalshi-portfolio-pacer");
test("portfolio reads serialized start-to-start >=1.1s",async()=>{
  let t=0;const starts=[];
  const pace=createPortfolioPacer({now:()=>t,sleep:async ms=>{t+=ms;}});
  await Promise.all([1,2,3].map(()=>pace(async()=>{starts.push(t);})));
  assert.deepEqual(starts,[0,1100,2200]);
});
