"use strict";
// Kalshi portfolio reads share a ~1/sec bucket with no burst. Serialize
// GET /portfolio/* start-to-start >=1.1s within this function instance.
// Order POSTs bypass: trigger latency matters and writes are separate.
function createPortfolioPacer({gapMs=1100,now=Date.now,sleep=ms=>new Promise(r=>setTimeout(r,ms))}={}){
  let chain=Promise.resolve(),lastStart=-gapMs;
  return function pace(fn){
    const run=async()=>{
      const wait=lastStart+gapMs-now();
      if(wait>0)await sleep(wait);
      lastStart=now();
      return fn();
    };
    const result=chain.then(run,run);
    chain=result.then(()=>{},()=>{});
    return result;
  };
}
const pacePortfolio=createPortfolioPacer();
module.exports={createPortfolioPacer,pacePortfolio};
