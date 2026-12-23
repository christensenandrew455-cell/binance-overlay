"use strict";
// Server-side slow-bulk SELL trigger inside the quote stream: sell the
// whole position when ask < red sell line for that second. No sells
// at/after second 796 (hold to settlement). Floor = trigger line-3c, held on retries
// (never steps down). IOC fires on the triggering sample with no
// reads before it. One sell attempt per arm; phone re-arms on
// rotation/partial fill. Ask triggers, bid executes.
const dz=require("./kalshi-deadzone");
const {orderPayload,executionLimit,format,fixed}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
function definite(message){return Object.assign(new Error(message),{definite:true});}
// One live sell arm per market (double-sell guard).
const liveSellArms=new Map();
const bidOf=(q,side)=>side==="YES"?q.yesBid:10000-q.yesAsk;
const askOf=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
class DeadZoneSellArm{
  // Classification fields (hitAtMs/lastLe30AtMs/cross40AtMs/eligible)
  // seed the in-stream repeat buy after a full sell fill.
  constructor({claim,side,qty,mode,cycle,attempt,kalshi,now=Date.now,
               autoRepeat=false,anchorCents=null,wagerCents=null,percent=null,
               fillUnits=null,floorUnits=null,peakUnits=null,strategyVersion,
               hitAtMs=null,lastLe30AtMs=null,cross40AtMs=null,eligible=null}){
    if(strategyVersion!==dz.VERSION)throw definite("SELL_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("SELL_ARM_MARKET");
    let qtyUnits;
    try{qtyUnits=fixed(qty,2);}catch{throw definite("SELL_ARM_PARAMS");}
    if(!["YES","NO"].includes(side)||qtyUnits<1||qtyUnits>dz.MAX_CONTRACTS*100||
       ![undefined,"slowbulk"].includes(mode)||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||
       !Number.isSafeInteger(attempt)||attempt<1||attempt>1000)
      throw definite("SELL_ARM_PARAMS");
    this.claim=claim;this.closeMs=Date.parse(claim.closeTime);
    this.side=side;this.qtyUnits=qtyUnits;this.mode="slowbulk";
    this.cycle=cycle;this.attempt=attempt;this.strategyVersion=strategyVersion;
    this.peakUnits=Number.isSafeInteger(peakUnits)&&peakUnits>=1&&peakUnits<=10000?peakUnits:null;
    this.fillUnits=Number.isSafeInteger(fillUnits)&&fillUnits>=100&&fillUnits<=9900?fillUnits:null;
    this.floorUnits=Number.isSafeInteger(floorUnits)&&floorUnits>=100&&floorUnits<=9900?floorUnits:null;
    this.hitAtMs=hitAtMs;this.lastLe30AtMs=lastLe30AtMs;
    this.cross40AtMs=cross40AtMs;this.eligible=eligible;
    // Auto-repeat only with a recomputed-eligible classification.
    const cls=eligible===true?dz.classify({closeMs:this.closeMs,cross40AtMs,lastLe30AtMs}):null;
    this.dt30Ms=cls?.dt30Ms??null;
    this.autoRepeat=autoRepeat===true&&cls?.eligible===true&&
      Number.isSafeInteger(hitAtMs)&&Number.isSafeInteger(anchorCents)&&anchorCents>0&&
      Number.isSafeInteger(wagerCents)&&wagerCents>=dz.MIN_BUDGET_CENTS&&wagerCents<=14720&&
      dz.PERCENTS.includes(percent);
    this.anchorCents=anchorCents;this.wagerCents=wagerCents;this.percent=percent;
    this.kalshi=kalshi;this.now=now;this.fired=false;this.disarmed=false;this.idleReason=null;
    const prev=liveSellArms.get(claim.ticker);
    // Floor held across phone re-arms of the same cycle even when the
    // re-arm carries no floorUnits (phone sends floorRule only).
    if(this.floorUnits===null&&prev&&prev.cycle===cycle&&
       Number.isSafeInteger(prev.submittedFloorUnits))
      this.floorUnits=prev.submittedFloorUnits;
    if(prev&&prev!==this)prev.disarmed=true;
    liveSellArms.set(claim.ticker,this);
  }
  stop(){if(liveSellArms.get(this.claim.ticker)===this)liveSellArms.delete(this.claim.ticker);}
  disarm(){this.disarmed=true;this.stop();}
  currentSellLineUnits(atMs=this.now()){return dz.sellLineAt(this.closeMs,atMs);}
  classification(){
    return{hitAtMs:this.hitAtMs,lastLe30AtMs:this.lastLe30AtMs,
      cross40AtMs:this.cross40AtMs,dt30Ms:this.dt30Ms,eligible:this.eligible};
  }
  observe(sample){
    if(this.fired||this.disarmed||sample.ticker!==this.claim.ticker)return null;
    if(sample.observedAt<this.closeMs-900000||sample.observedAt>=this.closeMs)return null;
    if(dz.secondIntoMarket(this.closeMs,sample.observedAt)>=dz.TRADE_CUTOFF_SECOND){
      this.idleReason="SLOWBULK_CUTOFF_796_HOLD_TO_SETTLEMENT";return null;
    }
    const bid=bidOf(sample,this.side),ask=askOf(sample,this.side);
    if(bid<=0||bid>=10000||ask<=0||ask>=10000)return null; // sentinels
    if(this.peakUnits===null||ask>this.peakUnits)this.peakUnits=ask;
    const line=dz.sellLineAt(this.closeMs,sample.observedAt);
    if(line===null||ask>=line)return null;
    this.fired=true;
    return{reason:dz.SELL_REASON,side:this.side,bidUnits:bid,askUnits:ask,
      lineUnits:line,peakUnits:this.peakUnits,crossAt:sample.observedAt};
  }
  async submit(attempt){
    if(this.disarmed)throw definite("SELL_ARM_SUPERSEDED");
    if(attempt.side!==this.side||attempt.reason!==dz.SELL_REASON)
      throw definite("SELL_ARM_SIDE");
    if(!(attempt.bidUnits>0&&attempt.bidUnits<10000))throw definite("SELL_ARM_NO_BID");
    if(this.now()>=this.closeMs)throw definite("PATTERN_MARKET_CLOSED");
    // Floor = trigger line-3c, held: a phone-passed original floor
    // from an earlier attempt never steps down on retry.
    const floorUnits=Math.max(this.floorUnits??0,attempt.lineUnits-300,100);
    this.submittedFloorUnits=floorUnits;
    const limitUnits=Math.max(executionLimit(attempt.bidUnits,"SELL"),floorUnits);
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
      throw e; // unknown outcome: never retry, phone reviews
    }
    if(receipt.filled==="0.00"){
      try{
        const f=await gateway.fills(this.kalshi,{order,receipt,
          rule:{id:dz.RULE_ID,side:this.side},exchangeIndex:this.claim.exchangeIndex});
        if(f.quantity!=="0.00")receipt={...receipt,filled:f.quantity,zeroFillCorrected:true};
      }catch{receipt={...receipt,unverifiedZero:true};}
    }
    return{order,receipt,rule:{id:dz.RULE_ID,side:this.side},
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      reason:attempt.reason,attempt:this.attempt,cycle:this.cycle,qtyUnits:this.qtyUnits,
      peakUnits:this.peakUnits,fillUnits:this.fillUnits,lineUnits:attempt.lineUnits,sellLineUnits:attempt.lineUnits,
      ...this.classification(),classification:dz.classificationObject({...this.classification(),side:this.side,idleReason:this.idleReason}),strategyVersion:dz.VERSION,
      bidUnits:attempt.bidUnits,askUnits:attempt.askUnits??null,floorUnits,limitUnits,
      fillLog:{triggerBidUnits:attempt.bidUnits,triggerAskUnits:attempt.askUnits??null,
        lineUnits:attempt.lineUnits,peakUnits:this.peakUnits,floorUnits,limitUnits,
        filled:receipt.filled,reason:attempt.reason},
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:this.now()-orderAt,serverArm:true}};
  }
}
// Auto-arm in the SAME stream the moment a slow-bulk buy fills: no
// phone accounting/rotation gap with no exit armed. Sell line does
// not depend on fill price, so no fill-correction reads are needed.
function autoSellArm({claim,record,cycle,kalshi,seed=null}){
  const filled=record?.receipt?.filled,side=record?.rule?.side;
  if(!filled||filled==="0.00"||!["YES","NO"].includes(side))return null;
  return new DeadZoneSellArm({claim,side,qty:filled,mode:"slowbulk",
    peakUnits:record.peakUnits??null,fillUnits:record.fillUnits??null,
    cycle,attempt:1,kalshi,strategyVersion:dz.VERSION,
    autoRepeat:seed?.autoRepeat===true,anchorCents:seed?.anchorCents??null,
    wagerCents:seed?.wagerCents??null,percent:seed?.percent??null,
    hitAtMs:record.hitAtMs??seed?.hitAtMs??null,
    lastLe30AtMs:record.lastLe30AtMs??seed?.lastLe30AtMs??null,
    cross40AtMs:record.cross40AtMs??seed?.cross40AtMs??null,
    eligible:record.eligible??seed?.eligible??null});
}
module.exports={DeadZoneSellArm,SlowBulkSellArm:DeadZoneSellArm,bidOf,askOf,autoSellArm};
