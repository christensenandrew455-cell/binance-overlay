"use strict";
// Server-side slow-bulk BUY trigger inside the quote stream. The phone
// arms it per stream with its classification state; the server watches
// the same Kalshi websocket it relays, so a blue-line cross fires
// with no phone hop and no trigger-time REST reads (positions pre-read
// at arm, refreshed in background). One buy attempt per arm; after a
// fill/rejection/rotation the phone (or in-stream auto-repeat after a
// sell) re-arms. Fast/minute-gate/hour-gate/unknown classification is terminal for the
// market: idleReason is set so the stream emits the existing fast_idle
// frame and the phone stops arming a server stream for it.
const dz=require("./kalshi-deadzone");
const {orderPayload,format}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
const CACHE_TTL_MS=75000,REFRESH_MS=60000;
// One live buy arm per market: a new arm supersedes an older arm whose
// stream has not noticed disconnect yet (double-buy guard).
const liveBuyArms=new Map();
function definite(message){return Object.assign(new Error(message),{definite:true});}
class DeadZoneFastArm{
  // seed (all optional except as noted): {side,hitAtMs,lastLe30AtMs,
  // cross40AtMs,eligible,hitPrior,hit,phoneSeed}. No seed: server
  // detects hit20 itself. Seeded side without cross40: server tracks
  // last-<=30/cross40 from its own samples (seed lastLe30AtMs if the
  // phone already saw <=30, else unknown timing stands down).
  // Seeded cross40: eligibility is recomputed server-side; an
  // ineligible seed is rejected definite, never armed.
  constructor({claim,anchorCents,wagerCents,percent,cycle,seed=null,mode="initial",
               autoRepeat=false,kalshi,readFunds,now=Date.now,strategyVersion}){
    if(strategyVersion!==dz.VERSION)throw definite("FAST_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("FAST_ARM_MARKET");
    if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
       !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||wagerCents>14720||
       !["initial","repeat","slowbulk"].includes(mode)||
       !dz.PERCENTS.includes(percent)||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000)throw definite("FAST_ARM_PARAMS");
    const close=Date.parse(claim.closeTime);
    this.claim=claim;this.closeMs=close;this.anchorCents=anchorCents;
    this.wagerCents=wagerCents;this.percent=percent;this.cycle=cycle;
    this.kalshi=kalshi;this.readFunds=readFunds;this.now=now;
    this.mode=mode==="slowbulk"?"initial":mode;this.strategyVersion=strategyVersion;
    this.autoRepeat=autoRepeat===true; // in-stream repeat after sell
    this.side=null;this.hitPrior=null;this.hit=null;this.hitAtMs=null;
    this.lastLe30AtMs=null;this.cross40AtMs=null;this.dt30Ms=null;
    this.eligible=null;this.idleReason=null;this.phoneSeed=false;
    if(seed){
      if(!["YES","NO"].includes(seed.side))throw definite("FAST_ARM_SEED");
      this.side=seed.side;this.phoneSeed=seed.phoneSeed===true;
      if(seed.hitPrior||seed.hit){
        // Signed seed must show the hit20 cross in this market/window.
        if(!dz.valid(seed.hitPrior)||!dz.valid(seed.hit)||
           seed.hitPrior.ticker!==claim.ticker||seed.hit.ticker!==claim.ticker||
           seed.hitPrior.closeTime!==claim.closeTime||seed.hit.closeTime!==claim.closeTime||
           seed.hitPrior.exchangeIndex!==claim.exchangeIndex||seed.hit.exchangeIndex!==claim.exchangeIndex||
           seed.hitPrior.observedAt>seed.hit.observedAt||
           seed.hit.observedAt<close-900000||seed.hit.observedAt>=close||
           !(dz.ask(seed.hitPrior,seed.side)>dz.HIT_UNITS&&dz.ask(seed.hitPrior,seed.side)<10000&&
             dz.ask(seed.hit,seed.side)<=dz.HIT_UNITS))
          throw definite("FAST_ARM_SEED");
        this.hitPrior=seed.hitPrior;this.hit=seed.hit;
        this.hitAtMs=seed.hit.observedAt;
      }
      if(seed.hitAtMs!=null){
        if(!Number.isSafeInteger(seed.hitAtMs)||seed.hitAtMs<close-900000||
           seed.hitAtMs>=close||seed.hitAtMs>now()+5000)throw definite("FAST_ARM_SEED");
        if(this.hitAtMs!==null&&this.hitAtMs!==seed.hitAtMs)throw definite("FAST_ARM_SEED");
        this.hitAtMs=seed.hitAtMs;
      }
      if(this.hitAtMs===null)throw definite("FAST_ARM_SEED"); // locked side needs hit time
      if(seed.lastLe30AtMs!=null){
        if(!Number.isSafeInteger(seed.lastLe30AtMs)||seed.lastLe30AtMs<close-900000||
           seed.lastLe30AtMs>=close||seed.lastLe30AtMs>now()+5000)
          throw definite("FAST_ARM_SEED");
        this.lastLe30AtMs=seed.lastLe30AtMs;
      }
      if(seed.cross40AtMs!=null){
        const cls=dz.classify({closeMs:close,cross40AtMs:seed.cross40AtMs,
          lastLe30AtMs:this.lastLe30AtMs});
        if(!cls.eligible)throw definite("FAST_ARM_INELIGIBLE_"+cls.reason);
        if(seed.eligible!=null&&seed.eligible!==cls.eligible)
          throw definite("FAST_ARM_SEED");
        if(seed.cross40AtMs<this.hitAtMs)throw definite("FAST_ARM_SEED");
        this.cross40AtMs=seed.cross40AtMs;this.dt30Ms=cls.dt30Ms;this.eligible=true;
      }else if(seed.eligible!=null){
        throw definite("FAST_ARM_SEED"); // eligibility only from cross40
      }
    }
    if(mode==="repeat"&&this.eligible!==true)throw definite("FAST_ARM_SEED");
    if(!dz.hourEligible(close)&&this.eligible!==true){
      // Hour gate is known at market open: never watch this market.
      this.eligible=false;this.idleReason="SLOWBULK_INELIGIBLE_HOUR_GATE";
    }
    this.prev=null;this.fired=false;this.disarmed=false;this.cache=null;this.cacheAt=0;
    this.refreshing=null;this.timer=null;this.nextRefreshAt=0;this.refreshFailures=0;
  }
  register(){
    const prev=liveBuyArms.get(this.claim.ticker);
    if(prev&&prev!==this)prev.disarm();
    liveBuyArms.set(this.claim.ticker,this);
  }
  disarm(){this.disarmed=true;this.stop();}
  start(){
    this.register();
    void this.refresh();
    this.timer=setInterval(()=>void this.refresh(),REFRESH_MS);
    this.timer.unref?.();
  }
  stop(){if(this.timer)clearInterval(this.timer);this.timer=null;
    if(liveBuyArms.get(this.claim.ticker)===this)liveBuyArms.delete(this.claim.ticker);}
  // Seed the pre-cross sample (sell trigger tick, ask below sell line)
  // so a cross during the sell round-trip fires on the next sample.
  seedPrev(sample){
    if(sample&&sample.ticker===this.claim.ticker)this.prev=sample;
  }
  currentBuyLineUnits(atMs=this.now()){return dz.buyLineAt(this.closeMs,atMs);}
  classification(){
    return{side:this.side,hitAtMs:this.hitAtMs,lastLe30AtMs:this.lastLe30AtMs,
      cross40AtMs:this.cross40AtMs,dt30Ms:this.dt30Ms,eligible:this.eligible};
  }
  async refresh(){
    if(this.refreshing)return this.refreshing;
    if(this.now()<this.nextRefreshAt)return null; // 429 backoff, no burst
    if(this.cache&&this.now()-this.cacheAt<REFRESH_MS)return null;
    this.refreshing=(async()=>{
      try{
        const positions=await gateway.accountPositions(this.kalshi);
        this.cache={positions,funds:{equityCents:0,cashCents:0,exchangeCashCents:0}};
        this.cacheAt=this.now();this.refreshFailures=0;
      }catch{
        this.refreshFailures++;
        this.nextRefreshAt=this.now()+Math.min(120000,15000*2**(this.refreshFailures-1));
      }
      finally{this.refreshing=null;}
    })();
    return this.refreshing;
  }
  fire(sample,line,immediate){
    this.fired=true;
    return{rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,mode:this.mode,
      triggerUnits:line,limitUnits:dz.NO_LIMIT_UNITS,markUnits:line,
      cycle:this.cycle,percent:this.percent,...this.classification()},
      hitPrior:this.hitPrior,hit:this.hit,prior:this.prev??sample,entry:sample,
      crossAt:sample.observedAt,phoneSeed:this.phoneSeed,levelSeed:immediate===true};
  }
  observe(sample){
    if(this.fired||this.disarmed||this.idleReason||sample.ticker!==this.claim.ticker)return null;
    if(sample.observedAt<this.closeMs-900000||sample.observedAt>=this.closeMs)return null;
    if(dz.secondIntoMarket(this.closeMs,sample.observedAt)>=dz.TRADE_CUTOFF_SECOND){
      this.idleReason="SLOWBULK_CUTOFF_796_NO_BUY";return null;
    }
    const prior=this.prev;
    if(!this.side){
      this.prev=sample;
      if(!prior)return null;
      for(const side of["YES","NO"]){
        const before=dz.ask(prior,side),after=dz.ask(sample,side);
        if(before>dz.HIT_UNITS&&before<10000&&after<=dz.HIT_UNITS){
          this.side=side;this.hitPrior=prior;this.hit=sample;
          this.hitAtMs=sample.observedAt;this.lastLe30AtMs=sample.observedAt;
          break;
        }
      }
      return null; // no buy before/at hit20
    }
    const ask=dz.ask(sample,this.side);
    if(ask<=0||ask>=10000)return null; // absent-ask sentinel; keep last valid prev
    if(this.eligible===null){
      // Not yet classified: track last <=30 (falls reset it), then the
      // first cross up through 40 classifies slow/fast + minute/hour gates.
      if(ask<=dz.DT30_LEVEL_UNITS)this.lastLe30AtMs=sample.observedAt;
      this.prev=sample;
      if(ask<dz.CROSS40_UNITS)return null;
      this.cross40AtMs=sample.observedAt;
      const cls=dz.classify({closeMs:this.closeMs,cross40AtMs:this.cross40AtMs,
        lastLe30AtMs:this.lastLe30AtMs});
      this.dt30Ms=cls.dt30Ms;this.eligible=cls.eligible;
      if(!cls.eligible){
        this.idleReason="SLOWBULK_INELIGIBLE_"+cls.reason;
        return null; // never buy this market; stream idles the arm
      }
      const line=dz.buyLineAt(this.closeMs,sample.observedAt);
      // Already above the blue line at classification: buy now.
      if(line!==null&&ask>=line)return this.fire(sample,line,true);
      return null;
    }
    // Eligible: buy crossing UP through the line for this second.
    // prev null (seeded eligible / rotation / repeat re-arm): already
    // above the line fires immediately, cross beat the re-arm.
    const line=dz.buyLineAt(this.closeMs,sample.observedAt);
    const prevAsk=prior?dz.ask(prior,this.side):null;
    this.prev=sample;
    if(line===null||ask<line)return null;
    if(prevAsk!==null&&prevAsk>=line)return null; // was already above; no cross
    return this.fire(sample,line,prevAsk===null);
  }
  async submit(attempt){
    if(this.disarmed)throw definite("FAST_ARM_SUPERSEDED");
    if(this.eligible!==true||!attempt?.rule||attempt.rule.id!==dz.RULE_ID)
      throw definite("PATTERN_NOT_MATCHED_INELIGIBLE");
    const submitStart=this.now();
    const entryAsk=dz.ask(attempt.entry,this.side);
    const line=dz.buyLineAt(this.closeMs,attempt.entry.observedAt);
    if(line===null||attempt.rule.triggerUnits!==line||entryAsk<line||entryAsk>=10000)
      throw definite("PATTERN_NOT_MATCHED_BUY_CROSS");
    if(submitStart>=this.closeMs)throw definite("PATTERN_MARKET_CLOSED");
    // Only a FRESH cached position in THIS market blocks.
    if(this.cache&&this.cache.positions.some(p=>p?.ticker===this.claim.ticker)&&
       submitStart-this.cacheAt<=CACHE_TTL_MS)
      throw definite("OPEN_POSITION_EXISTS");
    const limitUnits=dz.NO_LIMIT_UNITS; // no buy limit: fills wherever ask is
    // Fixed dollars per buy (pinned per market by phone): count from
    // buy-line+2c reference, never rounded up, 160 cap. Too small
    // for 1 contract at this line: no trade.
    const maxCount=Math.min(dz.MAX_CONTRACTS,
      Math.floor(this.wagerCents*100/dz.sizingUnits(attempt.rule.triggerUnits)));
    if(maxCount<1)throw definite("PATTERN_BUDGET_UNAVAILABLE");
    const funds=this.cache?.funds??{equityCents:0,cashCents:0,exchangeCashCents:0};
    const order=orderPayload({ticker:this.claim.ticker,side:this.side,action:"BUY",
      count:format(maxCount*100,2),limit:format(limitUnits,4),
      clientId:gateway.stableId(`deadzone-entry:${this.claim.ticker}:${this.cycle}`),
      exchangeIndex:this.claim.exchangeIndex});
    const orderAt=this.now();
    let receipt;
    try{receipt=await gateway.submit(this.kalshi,order);}
    catch(e){
      if(/^KALSHI_ORDER_REJECTED_|^KALSHI_RATE_LIMITED$/.test(e?.message||""))
        throw definite(e.message);
      throw e; // unknown outcome: never retry, phone reviews
    }
    // Zero-fill receipt can lie: verify actual fills, adopt real qty;
    // a failed check flags unverifiedZero so the phone stands down.
    if(receipt.filled==="0.00"){
      try{
        let f=await gateway.fills(this.kalshi,{order,receipt,rule:attempt.rule,exchangeIndex:this.claim.exchangeIndex});
        if(f.quantity==="0.00"){
          await new Promise(r=>setTimeout(r,1200));
          f=await gateway.fills(this.kalshi,{order,receipt,rule:attempt.rule,exchangeIndex:this.claim.exchangeIndex});
        }
        if(f.quantity!=="0.00")receipt={...receipt,filled:f.quantity,zeroFillCorrected:true};
      }catch{receipt={...receipt,unverifiedZero:true};}
    }
    const doneAt=this.now();
    const cacheAgeMs=this.cacheAt?submitStart-this.cacheAt:null;
    this.cache=null;this.cacheAt=0;
    return{order,receipt,rule:attempt.rule,
      fillLog:{triggerAskUnits:entryAsk,triggerUnits:attempt.rule.triggerUnits,limitUnits,filled:receipt.filled,zeroFill:receipt.filled==="0.00"},
      ...this.classification(),classification:dz.classificationObject({...this.classification(),side:this.side,idleReason:this.idleReason}),strategyVersion:dz.VERSION,
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      limitUnits,peakUnits:entryAsk,fillUnits:entryAsk,
      budgetCents:this.wagerCents,equityCents:funds.equityCents,
      cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:doneAt-orderAt,cacheAgeMs,serverArm:true}};
  }
}
// Auto-arm the repeat buy in the SAME stream the moment a slow-bulk
// sell fills fully. Unlimited repeats; partial fills never auto-arm
// (position may remain; phone rotation path owns it). No start(): the
// arm-time positions refresh could read the just-sold position open.
function autoRepeatArm({claim,record,cycle,anchorCents,wagerCents,percent,kalshi,prevSample=null}){
  if(!record||record.reason!==dz.SELL_REASON||record.eligible!==true)return null;
  if(!Number.isSafeInteger(cycle))return null;
  const filled=record.receipt?.filled,side=record.rule?.side;
  if(!filled||filled==="0.00"||!["YES","NO"].includes(side))return null;
  if(record.qtyUnits!=null){
    let filledUnits;try{filledUnits=require("./kalshi-pattern-execution").fixed(filled,2);}catch{return null;}
    if(filledUnits<record.qtyUnits)return null; // partial: still holding
  }
  let arm;
  try{
    arm=new DeadZoneFastArm({claim,anchorCents,wagerCents,percent,cycle:cycle+1,
      mode:"repeat",autoRepeat:true,strategyVersion:dz.VERSION,kalshi,
      seed:{side,hitAtMs:record.hitAtMs,lastLe30AtMs:record.lastLe30AtMs,
        cross40AtMs:record.cross40AtMs,eligible:true}});
  }catch{return null;}
  arm.seedPrev(prevSample);
  arm.register();
  return arm;
}
module.exports={DeadZoneFastArm,SlowBulkBuyArm:DeadZoneFastArm,CACHE_TTL_MS,autoRepeatArm};
