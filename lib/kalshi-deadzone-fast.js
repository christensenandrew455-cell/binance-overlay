"use strict";
// Server-side maker-30 BUY trigger inside the quote stream. The phone
// arms it per stream with its lock state; the server watches the same
// Kalshi websocket it relays.
// - First side ask <=10c (cross from >10c) locks the side.
// - Locked ask >=30c before 5 min left: ineligible, idleReason set so
//   the stream emits fast_idle and the phone stops arming this market.
// - In the window (5-0 min left), locked + not crossed-30-before +
//   ask <30c: fire ONCE, place resting GTC post-only buy at exactly
//   30c expiring at market close. Ask >=30c at the first window
//   observation: missed, idle, never buy.
// - No sells, no repeats, no stop. Hold to settlement. Disarm/stop
//   after placement cancels the unfilled resting order (STOP/market
//   end); expiration at close also cancels it.
const dz=require("./kalshi-deadzone");
const {orderPayload,format}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
const CACHE_TTL_MS=75000,REFRESH_MS=60000;
// One live buy arm per market: a new arm supersedes an older arm whose
// stream has not noticed disconnect yet (double-buy guard).
const liveBuyArms=new Map();
function definite(message){return Object.assign(new Error(message),{definite:true});}
class DeadZoneFastArm{
  // seed (optional): {side,hitAtMs,hitPrior,hit,phoneSeed,
  // crossed30Before,eligible}. No seed: server detects the hit10
  // cross itself (an already-<=10c first sample does not lock: the
  // first-hit/crossed-30 history is unknown). Seeded crossed30Before
  // (or eligible=false classification): arm is born idle/ineligible.
  constructor({claim,anchorCents,wagerCents,percent,cycle,seed=null,mode="initial",
               kalshi,readFunds,now=Date.now,strategyVersion}){
    if(strategyVersion!==dz.VERSION)throw definite("FAST_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("FAST_ARM_MARKET");
    if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
       !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||
       wagerCents>dz.STAKE_CAP_CENTS||
       !(mode==="initial"||mode==="slowbulk")|| // no repeats; slowbulk=1062 phone alias for initial (live 2026-12-28 mode mismatch 409 loop)
       !dz.PERCENTS.includes(percent)||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000)throw definite("FAST_ARM_PARAMS");
    const close=Date.parse(claim.closeTime);
    this.claim=claim;this.closeMs=close;this.anchorCents=anchorCents;
    this.wagerCents=wagerCents;this.percent=percent;this.cycle=cycle;
    this.kalshi=kalshi;this.readFunds=readFunds;this.now=now;
    this.mode="initial";this.strategyVersion=strategyVersion;
    this.autoRepeat=false;this.autoSell=false;
    this.side=null;this.hitPrior=null;this.hit=null;this.hitAtMs=null;
    this.crossed30Before=false;this.windowAtMs=null;
    this.eligible=null;this.idleReason=null;this.phoneSeed=false;
    // Compatibility fields for phone frames (no maker-30 meaning).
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
      if(seed.crossed30Before===true||seed.eligible===false){
        this.crossed30Before=true;this.eligible=false;
        this.idleReason="MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW";
      }
    }
    this.prev=null;this.fired=false;this.disarmed=false;this.cache=null;this.cacheAt=0;
    this.refreshing=null;this.timer=null;this.nextRefreshAt=0;this.refreshFailures=0;
    this.restingOrder=null; // {orderId,clientId,remaining} after placement
    this.cancelPromise=null;this.cancelSent=false;
  }
  register(){
    const prev=liveBuyArms.get(this.claim.ticker);
    if(prev&&prev!==this){
      // Rotation re-arm of the same cycle after placement: adopt the
      // resting order instead of canceling it and placing a second
      // one (same client id would also collide on Kalshi). A
      // different cycle/side supersedes and cancels the old order.
      if(prev.restingOrder&&prev.cycle===this.cycle&&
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
  // stop cancels the unfilled resting order by default (STOP, market
  // end, supersede). The stream passes cancelResting:false on a plain
  // rotation so the order keeps resting to its close expiration while
  // the phone/autonomous chain re-arms and adopts it.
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
      .then(r=>{console.warn("MAKER30_RESTING_CANCELED",this.claim.ticker);return r;})
      .catch(e=>{
        // Already filled/expired/canceled upstream is not a failure
        // of the stop; log the category only, never retry blindly.
        console.warn("MAKER30_RESTING_CANCEL_FAILED",this.claim.ticker,
          String(e?.message||"UNKNOWN").slice(0,60));
        return null;
      });
    return this.cancelPromise;
  }
  seedPrev(sample){
    if(sample&&sample.ticker===this.claim.ticker)this.prev=sample;
  }
  // The resting buy price; frame field name kept from slow-bulk.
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
  fire(sample){
    this.fired=true;this.eligible=true;
    this.windowAtMs=sample.observedAt;this.cross40AtMs=sample.observedAt;
    return{rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,mode:"initial",
      triggerUnits:dz.BUY_UNITS,limitUnits:dz.BUY_UNITS,markUnits:dz.BUY_UNITS,
      resting:true,cycle:this.cycle,percent:this.percent,...this.classification()},
      hitPrior:this.hitPrior,hit:this.hit,prior:this.prev??sample,entry:sample,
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
      // Locked on this sample: fall through. A lock inside the
      // window has ask <=10c <30c, so it fires on this same sample.
    }
    const ask=dz.ask(sample,this.side);
    if(ask<=0||ask>=10000)return null; // absent-ask sentinel; keep last valid prev
    if(sample.observedAt<dz.windowStartMs(this.closeMs)){
      this.prev=sample;
      if(ask>=dz.BUY_UNITS){
        this.crossed30Before=true;this.eligible=false;
        this.idleReason="MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW";
      }
      return null;
    }
    // In the window: first observation at/above 30c is a miss (the
    // maker order cannot be placed); below 30c places it, once.
    if(ask>=dz.BUY_UNITS){
      this.prev=sample;this.eligible=false;
      this.idleReason="MAKER30_MISSED_WINDOW_ASK_GE_30";
      return null;
    }
    const attempt=this.fire(sample);
    this.prev=sample;
    return attempt;
  }
  async submit(attempt){
    if(this.disarmed)throw definite("FAST_ARM_SUPERSEDED");
    if(this.eligible!==true||!attempt?.rule||attempt.rule.id!==dz.RULE_ID||
       attempt.rule.side!==this.side)
      throw definite("PATTERN_NOT_MATCHED_INELIGIBLE");
    const submitStart=this.now();
    const entryAsk=dz.ask(attempt.entry,this.side);
    if(!dz.inWindow(this.closeMs,attempt.entry.observedAt)||
       !(entryAsk>=1&&entryAsk<dz.BUY_UNITS))
      throw definite("PATTERN_NOT_MATCHED_WINDOW");
    if(submitStart>=this.closeMs)throw definite("PATTERN_MARKET_CLOSED");
    // Only a FRESH cached position in THIS market blocks.
    if(this.cache&&this.cache.positions.some(p=>p?.ticker===this.claim.ticker)&&
       submitStart-this.cacheAt<=CACHE_TTL_MS)
      throw definite("OPEN_POSITION_EXISTS");
    const count=dz.contractsFor(this.wagerCents);
    if(count<1)throw definite("PATTERN_BUDGET_UNAVAILABLE");
    const funds=this.cache?.funds??{equityCents:0,cashCents:0,exchangeCashCents:0};
    const order=orderPayload({ticker:this.claim.ticker,side:this.side,action:"BUY",
      count:format(count*100,2),limit:format(dz.BUY_UNITS,4),resting:true,
      expirationTimeSec:Math.floor(this.closeMs/1000),
      clientId:gateway.stableId(`deadzone-entry:${this.claim.ticker}:${this.cycle}`),
      exchangeIndex:this.claim.exchangeIndex});
    const orderAt=this.now();
    let receipt;
    try{receipt=await gateway.submitResting(this.kalshi,order);}
    catch(e){
      if(/^KALSHI_ORDER_REJECTED_|^KALSHI_RATE_LIMITED$/.test(e?.message||""))
        throw definite(e.message);
      throw e; // unknown outcome: never retry, phone reviews
    }
    // Resting receipt: filled may be 0/partial, remaining rests until
    // fill, cancel (STOP/market end), or expiration at close.
    this.restingOrder={orderId:receipt.orderId,clientId:receipt.clientId,
      remaining:receipt.remaining};
    const doneAt=this.now();
    const cacheAgeMs=this.cacheAt?submitStart-this.cacheAt:null;
    this.cache=null;this.cacheAt=0;
    return{order,receipt,rule:attempt.rule,resting:true,
      fillLog:{triggerAskUnits:entryAsk,triggerUnits:dz.BUY_UNITS,limitUnits:dz.BUY_UNITS,
        filled:receipt.filled,remaining:receipt.remaining,resting:receipt.remaining!=="0.00"},
      ...this.classification(),
      classification:dz.classificationObject({...this.classification(),idleReason:this.idleReason}),
      strategyVersion:dz.VERSION,
      closeTime:this.claim.closeTime,exchangeIndex:this.claim.exchangeIndex,
      limitUnits:dz.BUY_UNITS,peakUnits:entryAsk,fillUnits:dz.BUY_UNITS,
      budgetCents:this.wagerCents,equityCents:funds.equityCents,
      cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:doneAt-orderAt,cacheAgeMs,serverArm:true}};
  }
}
// No repeats in maker-30: a sell fill never re-arms a buy (there are
// no sells at all). Kept as an exported null-returning stub so stream
// wiring stays inert instead of breaking.
function autoRepeatArm(){return null;}
module.exports={DeadZoneFastArm,Maker30BuyArm:DeadZoneFastArm,CACHE_TTL_MS,autoRepeatArm};
