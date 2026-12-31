"use strict";
// Server-side filtered leave-10 BUY trigger inside the quote
// stream (Andrew 2026-12-30). First side ask <=10c locks; at the
// FIRST leave back up through 10c with <=150s left, every BTC
// filter must pass (all 24 hours, BTC within $34 of target,
// not falling prior 60s oriented, 5-min range < $190) and the
// $2,000/day profit cutoff (first day exempt) must not be hit,
// else no buy this market. Fire ONCE, taker IOC limit 99c.
const dz=require("./kalshi-deadzone");
const {orderPayload,format}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
const CACHE_TTL_MS=75000,REFRESH_MS=60000;
// One live buy arm per market: a new arm supersedes an older arm whose
// stream has not noticed disconnect yet (double-buy guard).
const liveBuyArms=new Map();
function definite(message){return Object.assign(new Error(message),{definite:true});}
class DeadZoneFastArm{
  // seed (optional): {side,hitAtMs,hitPrior,hit,phoneSeed}. No seed:
  // server detects the hit10 cross itself (an already-<=10c first
  // sample does not lock: first-hit history is unknown).
  constructor({claim,anchorCents,wagerCents,percent,cycle,seed=null,mode="initial",
               kalshi,readFunds,now=Date.now,strategyVersion,
               btc=null,btcSeed=null,sizingMode="full",
               dailyNetCents=0,firstDay=false,equityAnchorCents=null,dayKey=null}){
    if(strategyVersion!==dz.VERSION)throw definite("FAST_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("FAST_ARM_MARKET");
    if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
       !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||
       wagerCents>dz.STAKE_CAP_CENTS||
       !(mode==="initial"||mode==="slowbulk")|| // no repeats; slowbulk=1062 phone alias for initial (live 2026-12-28 mode mismatch 409 loop)
       !dz.validPercent(percent)||!dz.validMode(sizingMode)||
       !Number.isSafeInteger(dailyNetCents)||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000)throw definite("FAST_ARM_PARAMS");
    const close=Date.parse(claim.closeTime);
    this.claim=claim;this.closeMs=close;this.anchorCents=anchorCents;
    this.wagerCents=wagerCents;this.percent=percent;this.cycle=cycle;
    this.kalshi=kalshi;this.readFunds=readFunds;this.now=now;
    this.mode="initial";this.strategyVersion=strategyVersion;
    this.autoRepeat=false;this.autoSell=true;
    this.sizingMode=sizingMode;this.dailyNetCents=dailyNetCents;
    this.firstDay=firstDay===true;this.equityAnchorCents=equityAnchorCents;this.dayKey=dayKey;
    this.btc=btc;if(this.btc&&btcSeed)this.btc.seed(btcSeed);
    this.filterResult=null;
    this.side=null;this.hitPrior=null;this.hit=null;this.hitAtMs=null;
    this.crossed30Before=false;this.windowAtMs=null;
    this.eligible=null;this.idleReason=null;this.phoneSeed=false;
    // Compatibility fields for phone frames (no leave-10 meaning).
    this.lastLe30AtMs=null;this.cross40AtMs=null;this.dt30Ms=null;
    if(seed){
      if(!["YES","NO"].includes(seed.side))throw definite("FAST_ARM_SEED");
      this.side=seed.side;this.phoneSeed=seed.phoneSeed===true;
      if(seed.hitPrior||seed.hit){
        // Signed seed must show the hit10 cross in this market/window.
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
    }
    this.prev=null;this.fired=false;this.disarmed=false;this.cache=null;this.cacheAt=0;
    this.refreshing=null;this.timer=null;this.nextRefreshAt=0;this.refreshFailures=0;
    this.restingOrder=null; // {orderId,clientId,remaining} after placement
    this.cancelPromise=null;this.cancelSent=false;
  }
  register(){
    const prev=liveBuyArms.get(this.claim.ticker);
    if(prev&&prev!==this){
      // Rotation re-arm after the one buy attempt fired: adopt the
      // fired state instead of buying a second time this market
      // (once per market, even after a definite rejection).
      if(prev.fired&&prev.cycle===this.cycle&&
         (!this.side||this.side===prev.side)){
        this.side=prev.side;this.hitAtMs=prev.hitAtMs;
        this.hitPrior=prev.hitPrior;this.hit=prev.hit;
        this.windowAtMs=prev.windowAtMs;this.cross40AtMs=prev.cross40AtMs;
        this.eligible=true;this.fired=true;
        this.restingOrder=prev.restingOrder;
        prev.restingOrder=null; // ownership moved; prev stop won't cancel
        prev.disarmed=true;prev.stop({cancelResting:false});
      }else prev.disarm();
    }
    liveBuyArms.set(this.claim.ticker,this);
  }
  disarm(){this.disarmed=true;this.stop();}
  start(){
    this.register();
    void this.refresh();
    this.timer=setInterval(()=>void this.refresh(),REFRESH_MS);
    this.timer.unref?.();
  }
  // stop cancels any unfilled resting order by default (legacy
  // safety; leave-10 IOC orders never rest).
  stop({cancelResting=true}={}){
    if(this.timer)clearInterval(this.timer);this.timer=null;
    if(liveBuyArms.get(this.claim.ticker)===this)liveBuyArms.delete(this.claim.ticker);
    if(cancelResting)this.cancelRestingOrder();
  }
  cancelRestingOrder(){
    const o=this.restingOrder;
    if(!o?.orderId||o.remaining==="0.00"||this.cancelSent)return this.cancelPromise;
    this.cancelSent=true;
    this.cancelPromise=gateway.cancelResting(this.kalshi,o.orderId,this.claim.exchangeIndex)
      .then(r=>{console.warn("LEAVE10_RESTING_CANCELED",this.claim.ticker);return r;})
      .catch(e=>{
        // Already filled/expired/canceled upstream is not a failure
        // of the stop; log the category only, never retry blindly.
        console.warn("LEAVE10_RESTING_CANCEL_FAILED",this.claim.ticker,
          String(e?.message||"UNKNOWN").slice(0,60));
        return null;
      });
    return this.cancelPromise;
  }
  seedPrev(sample){
    if(sample&&sample.ticker===this.claim.ticker)this.prev=sample;
  }
  // The IOC limit price; frame field name kept from slow-bulk.
  currentBuyLineUnits(){return dz.BUY_UNITS;}
  classification(){
    return{side:this.side,hitAtMs:this.hitAtMs,crossed30Before:this.crossed30Before,
      windowAtMs:this.windowAtMs,eligible:this.eligible,
      lastLe30AtMs:null,cross40AtMs:this.cross40AtMs,dt30Ms:null};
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
  fire(sample,priorSample){
    this.fired=true;this.eligible=true;
    this.windowAtMs=sample.observedAt;this.cross40AtMs=sample.observedAt;
    const entryAsk=dz.ask(sample,this.side);
    return{rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,mode:"initial",
      triggerUnits:entryAsk,limitUnits:dz.BUY_UNITS,markUnits:entryAsk,
      resting:false,cycle:this.cycle,percent:this.percent,
      sizingMode:this.sizingMode,...this.classification()},
      hitPrior:this.hitPrior,hit:this.hit,prior:priorSample??sample,entry:sample,
      crossAt:sample.observedAt,phoneSeed:this.phoneSeed};
  }
  observe(sample){
    if(this.fired||this.disarmed||this.idleReason||sample.ticker!==this.claim.ticker)return null;
    if(sample.observedAt<this.closeMs-900000||sample.observedAt>=this.closeMs)return null;
    const prior=this.prev;
    if(!this.side){
      this.prev=sample;
      if(!prior)return null;
      for(const side of["YES","NO"]){
        const before=dz.ask(prior,side),after=dz.ask(sample,side);
        if(before>dz.HIT_UNITS&&before<10000&&after<=dz.HIT_UNITS){
          this.side=side;this.hitPrior=prior;this.hit=sample;
          this.hitAtMs=sample.observedAt;
          break;
        }
      }
      if(!this.side)return null;
      // Locked on this sample at ask <=10c: cannot leave on the
      // same sample; fall through harmlessly.
    }
    const ask=dz.ask(sample,this.side);
    if(ask<=0||ask>=10000)return null; // absent-ask sentinel; keep last valid prev
    const priorAsk=prior?dz.ask(prior,this.side):null;
    this.prev=sample;
    // Leave crossing inside the last 150s: prev <=10c, now >10c.
    // FIRST such crossing decides the market (model construction):
    // filters/cutoff fail here = no buy this market, no later retry.
    if(!dz.inWindow(this.closeMs,sample.observedAt))return null;
    if(!(priorAsk>=1&&priorAsk<=dz.HIT_UNITS&&ask>dz.HIT_UNITS))return null;
    if(dz.dailyCutoffHit(this.dailyNetCents,this.firstDay)){
      this.eligible=false;this.idleReason="DAILY_PROFIT_CUTOFF_2000";
      return null;
    }
    const check=this.btc?this.btc.filterCheck({side:this.side,
      targetUsd:this.claim.targetUsd,atMs:sample.observedAt})
      :{ok:false,reason:"BTC_DATA_MISSING"};
    this.filterResult=check;
    if(!check.ok){
      this.eligible=false;this.idleReason="FILTERED_"+check.reason;
      return null;
    }
    return this.fire(sample,prior);
  }
  async submit(attempt){
    if(this.disarmed)throw definite("FAST_ARM_SUPERSEDED");
    if(this.eligible!==true||!attempt?.rule||attempt.rule.id!==dz.RULE_ID||
       attempt.rule.side!==this.side)
      throw definite("PATTERN_NOT_MATCHED_INELIGIBLE");
    const submitStart=this.now();
    const entryAsk=dz.ask(attempt.entry,this.side);
    const priorAsk=dz.ask(attempt.prior,this.side);
    if(!dz.inWindow(this.closeMs,attempt.entry.observedAt)||
       !(priorAsk>=1&&priorAsk<=dz.HIT_UNITS&&entryAsk>dz.HIT_UNITS&&entryAsk<10000))
      throw definite("PATTERN_NOT_MATCHED_WINDOW");
    if(submitStart>=this.closeMs)throw definite("PATTERN_MARKET_CLOSED");
    // Only a FRESH cached position in THIS market blocks.
    if(this.cache&&this.cache.positions.some(p=>p?.ticker===this.claim.ticker)&&
       submitStart-this.cacheAt<=CACHE_TTL_MS)
      throw definite("OPEN_POSITION_EXISTS");
    const count=dz.contractsFor(this.wagerCents,entryAsk);
    if(count<1)throw definite("PATTERN_BUDGET_UNAVAILABLE");
    const funds=this.cache?.funds??{equityCents:0,cashCents:0,exchangeCashCents:0};
    // Taker IOC, limit 99c: fills at the current ask, never rests,
    // never post-only.
    const order=orderPayload({ticker:this.claim.ticker,side:this.side,action:"BUY",
      count:format(count*100,2),limit:format(dz.BUY_UNITS,4),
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
    // IOC receipt: filled (full/partial) or zero, remaining 0.
    const doneAt=this.now();
    const cacheAgeMs=this.cacheAt?submitStart-this.cacheAt:null;
    this.cache=null;this.cacheAt=0;
    return{order,receipt,rule:attempt.rule,resting:false,
      fillLog:{triggerAskUnits:entryAsk,triggerUnits:entryAsk,limitUnits:dz.BUY_UNITS,
        filled:receipt.filled,remaining:receipt.remaining,resting:false},
      ...this.classification(),
      classification:dz.classificationObject({...this.classification(),idleReason:this.idleReason}),
      strategyVersion:dz.VERSION,
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      limitUnits:dz.BUY_UNITS,peakUnits:entryAsk,fillUnits:entryAsk,
      budgetCents:this.wagerCents,equityCents:funds.equityCents,
      cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:doneAt-orderAt,cacheAgeMs,serverArm:true}};
  }
}
// No repeats: a sell fill never re-arms a buy this market.
function autoRepeatArm(){return null;}
module.exports={DeadZoneFastArm,Leave10BuyArm:DeadZoneFastArm,CACHE_TTL_MS,autoRepeatArm};
