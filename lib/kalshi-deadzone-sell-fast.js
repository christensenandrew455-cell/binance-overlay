"use strict";
// Server-side SELL trigger, mirroring the buy arm inside the quote
// stream. Chop system (2026-12-19): dead-zone exits (guard 45 passed
// -> bid<=40; no guard -> bid<=35), plus in chop markets a trail sell
// bid <= peak-so-far-5c when peak>=45. IOC fires on the
// triggering sample with NO balance, positions, or orderbook reads
// before it. One sell attempt per arm; phone re-arms on rotation/
// partial fill and suppresses its own dzSell while armed (no double).
// Legacy deadzone/reverse modes accepted only so an already-running
// old APK session can exit its position; new phone sends chop only.
// Limit is the observed bid minus 3c (executionLimit): the fill price
// is the resting bid at arrival, so the wider floor only converts a
// would-be fill-0-in-a-crash into a fill at the then-current bid.
const dz=require("./kalshi-deadzone");
const {orderPayload,executionLimit,format,fixed}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
function definite(message){return Object.assign(new Error(message),{definite:true});}
// One live sell arm per market: a replacement arm supersedes an older
// arm whose stream has not noticed the disconnect (double-sell guard,
// mirror of the buy-arm registry).
const liveSellArms=new Map();
const bidOf=(q,side)=>side==="YES"?q.yesBid:10000-q.yesAsk;
const askOf=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
class DeadZoneSellArm{
  // qty is the phone's remaining held quantity (fixed 2dp string),
  // bounded server-side by the signed buy receipt's filled quantity.
  constructor({claim,side,qty,guardPassed=false,mode,peakUnits,chop,cycle,attempt,kalshi,now=Date.now,
               autoBuyback=false,anchorCents=null,wagerCents=null,percent=null,bounces=null,fillUnits=null,floorUnits=null}){
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("SELL_ARM_MARKET");
    let qtyUnits;
    try{qtyUnits=fixed(qty,2);}catch{throw definite("SELL_ARM_PARAMS");}
    if(!["YES","NO"].includes(side)||qtyUnits<1||qtyUnits>dz.MAX_CONTRACTS*100||
       typeof guardPassed!=="boolean"||
       ![undefined,"deadzone","reverse","chop"].includes(mode)||
       ((mode==="reverse"||mode==="chop")&&(!Number.isSafeInteger(peakUnits)||peakUnits<1||peakUnits>10000))||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||
       !Number.isSafeInteger(attempt)||attempt<1||attempt>1000)
      throw definite("SELL_ARM_PARAMS");
    this.claim=claim;this.side=side;this.qtyUnits=qtyUnits;
    this.guardPassed=guardPassed;this.mode=mode||"deadzone";this.peakUnits=peakUnits??null;this.cycle=cycle;this.attempt=attempt;
    this.chop=dz.validChop(chop,Date.parse(claim.closeTime));
    if(!this.chop)throw definite("SELL_ARM_PARAMS");
    // Seed for in-stream auto buyback after a full trail-sell fill.
    // Opt-in (new phones); absent/invalid seed simply never auto-arms
    // and the phone rotation re-arm remains the fallback.
    this.autoBuyback=autoBuyback===true&&Number.isSafeInteger(anchorCents)&&anchorCents>0&&
      Number.isSafeInteger(wagerCents)&&wagerCents>=dz.MIN_BUDGET_CENTS&&wagerCents<=14720&&
      dz.PERCENTS.includes(percent)&&Number.isSafeInteger(bounces)&&bounces>=0&&bounces<=1000;
    this.fillUnits=Number.isSafeInteger(fillUnits)&&fillUnits>=100&&fillUnits<=9900?fillUnits:(peakUnits??dz.BUY_UNITS);this.anchorCents=anchorCents;this.wagerCents=wagerCents;
    this.percent=percent;this.bounces=bounces;
    this.floorUnits=Number.isSafeInteger(floorUnits)&&floorUnits>=100&&floorUnits<=9900?floorUnits:null;
    this.kalshi=kalshi;this.now=now;this.fired=false;this.disarmed=false;
    const prev=liveSellArms.get(claim.ticker);
    if(prev&&prev!==this)prev.disarmed=true;
    liveSellArms.set(claim.ticker,this);
  }
  stop(){if(liveSellArms.get(this.claim.ticker)===this)liveSellArms.delete(this.claim.ticker);}
  // Actual average fill confirmed after arming on the entry ask:
  // stop/trail-arm move to wherever it really bought (Andrew
  // 2026-12-22). Returns true when lines changed.
  correctFillUnits(units){
    if(this.fired||this.disarmed||!Number.isSafeInteger(units)||units<100||units>9900)return false;
    if(units===this.fillUnits)return false;
    this.fillUnits=units;
    this.guardPassed=this.peakUnits!==null&&this.peakUnits>=units+dz.TRAIL_ARM_OFFSET_UNITS;
    return true;
  }
  observe(sample){
    if(this.fired||this.disarmed||sample.ticker!==this.claim.ticker)return null;
    const bid=bidOf(sample,this.side),ask=askOf(sample,this.side);
    if(bid<=0||bid>=10000||ask<=0||ask>=10000)return null;
    // Andrew 2026-12-21: peak/dip on ASK (price he sees); bid spread
    // noise sold winners. Bid only executes the sell order.
    if(this.peakUnits===null||ask>this.peakUnits)this.peakUnits=ask;
    if(this.mode==="reverse"){
      if(ask>this.peakUnits-dz.TRAIL_UNITS)return null;
      this.fired=true;
      return {reason:"REVERSE_TRAIL_SELL",side:this.side,bidUnits:bid,askUnits:ask,
        peakUnits:this.peakUnits,crossAt:sample.observedAt};
    }
    // Trail arm is fill+16 exactly (Andrew 2026-12-22: buy 40, stop
    // 30 until 56): a seeded guardPassed must not bypass it.
    this.guardPassed=this.peakUnits>=this.fillUnits+dz.TRAIL_ARM_OFFSET_UNITS;
    const reason=this.guardPassed&&ask<=this.peakUnits-dz.TRAIL_UNITS?"CHOP_TRAIL_SELL"
      :ask<=this.fillUnits-dz.STOP_OFFSET_UNITS?"DEADZONE_STOP_SELL":null;
    if(!reason)return null;
    this.fired=true;
    return {reason,side:this.side,bidUnits:bid,askUnits:ask,
      peakUnits:this.peakUnits,crossAt:sample.observedAt};
  }
  async submit(attempt){
    if(this.disarmed)throw definite("SELL_ARM_SUPERSEDED");
    if(attempt.side!==this.side)throw definite("SELL_ARM_SIDE");
    if(!(attempt.bidUnits>0&&attempt.bidUnits<10000))throw definite("SELL_ARM_NO_BID");
    if(this.now()>=Date.parse(this.claim.closeTime))throw definite("PATTERN_MARKET_CLOSED");
    // Sell floor: never chase bid down on retry (live sold 16/5.8).
    // Floor = trigger line-3c, or phone-passed original floor.
    const lineUnits=attempt.reason==="DEADZONE_STOP_SELL"?this.fillUnits-dz.STOP_OFFSET_UNITS:this.peakUnits-dz.TRAIL_UNITS;
    const floorUnits=Math.max(this.floorUnits??0,lineUnits-300,100);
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
    // Zero-fill receipt can lie (live buy cycle7): verify before phone
    // treats position as still held / re-arms another sell attempt.
    if(receipt.filled==="0.00"){
      try{
        const f=await gateway.fills(this.kalshi,{order,receipt,
          rule:{id:dz.RULE_ID,side:this.side},exchangeIndex:this.claim.exchangeIndex});
        if(f.quantity!=="0.00")receipt={...receipt,filled:f.quantity,zeroFillCorrected:true};
      }catch{receipt={...receipt,unverifiedZero:true};}
    }
    return {order,receipt,rule:{id:dz.RULE_ID,side:this.side},
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      reason:attempt.reason,attempt:this.attempt,cycle:this.cycle,qtyUnits:this.qtyUnits,
      guardPassed:this.guardPassed,peakUnits:this.peakUnits,fillUnits:this.fillUnits,chop:{...this.chop},bidUnits:attempt.bidUnits,askUnits:attempt.askUnits??null,floorUnits,limitUnits,fillLog:{triggerBidUnits:attempt.bidUnits,triggerAskUnits:attempt.askUnits??null,peakUnits:this.peakUnits,floorUnits,limitUnits,filled:receipt.filled,reason:attempt.reason},
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:this.now()-orderAt,serverArm:true}};
  }
}
// Auto-arm in the SAME stream the moment a fast buy fills (live
// 2026-12-19 14:43: buy->phone accounting ~1.9s->stream rotation->sell
// arm left ~3s with no sell trigger; price gapped 36->24 in that
// window). Qty/side come from the server's own buy receipt, so bounds
// are at least as strong as the phone's signed-receipt arm. Attempt 1
// per cycle; client id includes cycle, so re-arms never collide.
function autoSellArm({claim,record,cycle,guardPassed=false,kalshi,seed=null}){
  const filled=record?.receipt?.filled,side=record?.rule?.side;
  if(!filled||filled==="0.00"||!["YES","NO"].includes(side))return null;
  // Peak starts at the buy entry ask (40c cross / buyback level);
  // stream then tracks bid peak from the freshest sample onward.
  const peakUnits=record.peakUnits??record.rule.limitUnits??dz.BUY_UNITS;
  const arm=new DeadZoneSellArm({claim,side,qty:filled,
    guardPassed:peakUnits>=(record.fillUnits??peakUnits)+dz.TRAIL_ARM_OFFSET_UNITS,mode:"chop",
    peakUnits,fillUnits:record.fillUnits??peakUnits,chop:record.chop,cycle,attempt:1,kalshi,
    autoBuyback:seed?.autoBuyback===true,anchorCents:seed?.anchorCents??null,
    wagerCents:seed?.wagerCents??null,percent:seed?.percent??null,
    bounces:seed?.bounces??null});
  // Arm immediately on the entry ask, then correct stop/trail-arm to
  // the ACTUAL average fill when fill history lands (it can lag/409).
  // Background only: never delays the exit arm. Bounded retries.
  if(typeof kalshi==="function"&&record.order&&record.receipt?.orderId){
    const delays=[0,1200,3000,8000];
    const attempt=i=>{
      if(arm.fired||arm.disarmed||i>=delays.length)return;
      const t=setTimeout(async()=>{
        if(arm.fired||arm.disarmed)return;
        try{
          const f=await gateway.fills(kalshi,{order:record.order,receipt:record.receipt,
            rule:record.rule,exchangeIndex:record.exchangeIndex});
          const qty=fixed(f.quantity,2);
          if(qty>0){
            const avg=Math.round(f.notionalMicros/qty);
            if(arm.correctFillUnits(avg))seed?.onFillCorrected?.(arm,avg);
            return;
          }
        }catch{/* fill history pending: retry */}
        attempt(i+1);
      },delays[i]);
      t.unref?.();
    };
    attempt(0);
  }
  return arm;
}
module.exports={DeadZoneSellArm,bidOf,askOf,autoSellArm};
