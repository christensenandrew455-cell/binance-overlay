"use strict";
// Server-side SELL trigger (Andrew 2026-12-30): sell the whole
// position when bid <=7c AND BTC EMA10 oriented toward the held
// side is falling over 15s. Continuous watch after the buy;
// otherwise hold to settlement. No other sells/stops, no repeat
// buy after a sell. IOC limit 1c fills at the bid.
const dz=require("./kalshi-deadzone");
const {orderPayload,format,fixed}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
function definite(message){return Object.assign(new Error(message),{definite:true});}
const liveSellArms=new Map();
const bidOf=(q,side)=>side==="YES"?q.yesBid:10000-q.yesAsk;
const askOf=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
class DeadZoneSellArm{
  constructor({claim,side,qty,cycle,attempt,strategyVersion,
               btc=null,btcSeed=null,anchorCents=null,wagerCents=null,
               percent=null,sizingMode="full",dailyNetCents=0,
               firstDay=false,hitAtMs=null,eligible=null,equityAnchorCents=null,dayKey=null,
               fillUnits=null,now=Date.now,kalshi=null}={}){
    if(strategyVersion!==dz.VERSION)throw definite("SELL_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("SELL_ARM_MARKET");
    let qtyUnits;
    try{qtyUnits=fixed(qty,2);}catch{throw definite("SELL_ARM_PARAMS");}
    if(!["YES","NO"].includes(side)||qtyUnits<1||qtyUnits>dz.MAX_CONTRACTS*100||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||
       !Number.isSafeInteger(attempt)||attempt<1||attempt>1000||
       !dz.validMode(sizingMode)||!Number.isSafeInteger(dailyNetCents))
      throw definite("SELL_ARM_PARAMS");
    this.claim=claim;this.closeMs=Date.parse(claim.closeTime);
    this.side=side;this.qtyUnits=qtyUnits;this.mode="sell7ema";
    this.cycle=cycle;this.attempt=attempt;this.strategyVersion=strategyVersion;
    this.btc=btc;if(this.btc&&btcSeed)this.btc.seed(btcSeed);
    this.anchorCents=anchorCents;this.wagerCents=wagerCents;
    this.percent=percent;this.sizingMode=sizingMode;
    this.dailyNetCents=dailyNetCents;this.firstDay=firstDay===true;
    this.equityAnchorCents=equityAnchorCents;this.dayKey=dayKey;
    this.hitAtMs=hitAtMs;this.eligible=eligible;
    this.fillUnits=Number.isSafeInteger(fillUnits)?fillUnits:null;
    this.peakUnits=null;this.floorUnits=100;
    this.lastLe30AtMs=null;this.cross40AtMs=null;this.dt30Ms=null;
    this.autoRepeat=false;this.kalshi=kalshi;this.now=now;
    this.fired=false;this.disarmed=false;this.idleReason=null;
    const prev=liveSellArms.get(claim.ticker);
    if(prev&&prev!==this)prev.disarmed=true;
    liveSellArms.set(claim.ticker,this);
  }
  stop(){if(liveSellArms.get(this.claim.ticker)===this)liveSellArms.delete(this.claim.ticker);}
  disarm(){this.disarmed=true;this.stop();}
  currentSellLineUnits(){return dz.SELL_UNITS;}
  classification(){
    return{hitAtMs:this.hitAtMs,lastLe30AtMs:null,cross40AtMs:null,
      dt30Ms:null,eligible:this.eligible};
  }
  observe(sample){
    if(this.fired||this.disarmed||sample.ticker!==this.claim.ticker)return null;
    if(sample.observedAt<this.closeMs-900000||sample.observedAt>=this.closeMs)return null;
    const bid=bidOf(sample,this.side),ask=askOf(sample,this.side);
    if(bid<=0||bid>=10000||ask<=0||ask>=10000)return null;
    if(this.peakUnits===null||ask>this.peakUnits)this.peakUnits=ask;
    if(bid>dz.SELL_UNITS)return null;
    const gate=this.btc?this.btc.emaDetail({side:this.side,
        targetUsd:this.claim.targetUsd,atMs:sample.observedAt})
      :{falling:false,emaNow:null,emaAgo:null};
    // First time bid reached the line vs when the EMA gate let it
    // sell: separates coded-rule gate delay from execution lag.
    if(!this.firstLe7)this.firstLe7={atMs:sample.observedAt,bidUnits:bid,
      emaNow:gate.emaNow,emaAgo:gate.emaAgo,falling:gate.falling};
    if(!gate.falling)return null;
    this.fired=true;
    return{reason:dz.SELL_REASON,side:this.side,bidUnits:bid,askUnits:ask,
      lineUnits:dz.SELL_UNITS,peakUnits:this.peakUnits,crossAt:sample.observedAt,
      sellGate:{firstLe7:this.firstLe7,emaNow:gate.emaNow,emaAgo:gate.emaAgo}};
  }
  async submit(attempt){
    if(this.disarmed)throw definite("SELL_ARM_SUPERSEDED");
    if(attempt.side!==this.side||attempt.reason!==dz.SELL_REASON)
      throw definite("SELL_ARM_SIDE");
    if(!(attempt.bidUnits>0&&attempt.bidUnits<=dz.SELL_UNITS))
      throw definite("SELL_ARM_NO_BID");
    if(this.now()>=this.closeMs)throw definite("PATTERN_MARKET_CLOSED");
    const limitUnits=100;
    const order=orderPayload({ticker:this.claim.ticker,side:this.side,action:"SELL",
      count:format(this.qtyUnits,2),limit:format(limitUnits,4),
      clientId:gateway.stableId(`deadzone-fast-exit:${this.claim.ticker}:${this.cycle}:${this.attempt}`),
      exchangeIndex:this.claim.exchangeIndex});
    const orderAt=this.now();
    let receipt;
    try{receipt=await gateway.submit(this.kalshi,order);}
    catch(e){
      if(/^KALSHI_ORDER_REJECTED_|^KALSHI_RATE_LIMITED$/.test(e?.message||""))
        throw definite(e.message);
      throw e;
    }
    if(receipt.filled==="0.00"){
      try{
        const f=await gateway.fills(this.kalshi,{order,receipt,
          rule:{id:dz.RULE_ID,side:this.side},exchangeIndex:this.claim.exchangeIndex});
        if(f.quantity!=="0.00")receipt={...receipt,filled:f.quantity,zeroFillCorrected:true};
      }catch{receipt={...receipt,unverifiedZero:true};}
    }
    const doneAt=this.now();
    return{order,receipt,rule:{id:dz.RULE_ID,side:this.side},
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      reason:attempt.reason,attempt:this.attempt,cycle:this.cycle,qtyUnits:this.qtyUnits,
      peakUnits:this.peakUnits,fillUnits:this.fillUnits,lineUnits:dz.SELL_UNITS,
      sellLineUnits:dz.SELL_UNITS,
      ...this.classification(),
      classification:dz.classificationObject({side:this.side,hitAtMs:this.hitAtMs,
        eligible:this.eligible}),
      strategyVersion:dz.VERSION,
      bidUnits:attempt.bidUnits,askUnits:attempt.askUnits??null,
      floorUnits:limitUnits,limitUnits,
      sellGate:attempt.sellGate??null,
      fillLog:{triggerBidUnits:attempt.bidUnits,triggerAskUnits:attempt.askUnits??null,
        lineUnits:dz.SELL_UNITS,peakUnits:this.peakUnits,floorUnits:limitUnits,
        limitUnits,filled:receipt.filled,reason:attempt.reason,
        sellGate:attempt.sellGate??null},
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:doneAt-orderAt,serverArm:true}};
  }
}
function autoSellArm(record,buyArm,btc){
  const filled=Number(record?.receipt?.filled||0);
  if(!(filled>0)||!buyArm)return null;
  return new DeadZoneSellArm({
    claim:buyArm.claim,side:buyArm.side,qty:String(filled),
    cycle:buyArm.cycle,attempt:1,strategyVersion:dz.VERSION,
    btc:btc??buyArm.btc,anchorCents:buyArm.anchorCents,
    wagerCents:buyArm.wagerCents,percent:buyArm.percent,
    sizingMode:buyArm.sizingMode,dailyNetCents:buyArm.dailyNetCents,
    firstDay:buyArm.firstDay,hitAtMs:buyArm.hitAtMs,eligible:true,
    equityAnchorCents:buyArm.equityAnchorCents??null,dayKey:buyArm.dayKey??null,
    fillUnits:record.fillUnits??null,kalshi:buyArm.kalshi,now:buyArm.now});
}
module.exports={DeadZoneSellArm,Leave10SellArm:DeadZoneSellArm,bidOf,askOf,autoSellArm};
