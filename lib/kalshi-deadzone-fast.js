"use strict";
// Server-side dead-zone BUY trigger, living inside the existing quote
// stream function (Vercel maxDuration 300s, phone reconnects on rotation).
// The phone arms it per stream with its current state; the server watches
// the same Kalshi websocket it already relays, so a 40c cross fires the
// order with no phone hop and no trigger-time REST reads: funds/positions
// are pre-read at arm time and refreshed in the background, the stream
// book itself is the live book (no orderbook re-fetch), and evidence is
// validated locally from the observed samples. Chop system: buy cross
// up the rebuy level (40c first, climbing +2c per bounce peaking
// <48c, capped 48c; IOC limit level+2c); after EVERY sell (trail or
// stop) buyback arm fires crossing up through old peak-2c (level <90c,
// IOC limit level+2c), no cancel below 40c, no reset to cross-40.
// One buy attempt per arm; after a fill, a
// definite rejection, or a rotation the phone re-arms on a fresh stream.
const dz=require("./kalshi-deadzone");
const {orderPayload,format}=require("./kalshi-pattern-execution");
const gateway=require("./kalshi-pattern-gateway");
const CACHE_TTL_MS=75000,REFRESH_MS=60000;
// One live buy arm per market, server-side (live 2026-12-21 12:41: an
// earlier arm whose stream the phone had closed still fired the 40
// cross and bought 2; the replacement arm then rejected
// OPEN_POSITION_EXISTS and the fill had to be adopted). A new arm for
// the same ticker supersedes the old one even if its stream/function
// has not noticed the disconnect yet.
const liveBuyArms=new Map();
function definite(message){return Object.assign(new Error(message),{definite:true});}
class DeadZoneFastArm{
  // seed: {side,hitPrior,hit} when the phone already locked the side
  // (rotation/rebuy), else null and the server detects the 20c hit itself.
  constructor({claim,anchorCents,wagerCents,percent,cycle,seed=null,mode="initial",
               bounces=null,autoBuyback=false,kalshi,readFunds,now=Date.now}){
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("FAST_ARM_MARKET");
    if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
       !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||wagerCents>14720||!["initial","buyback"].includes(mode)||
       !dz.PERCENTS.includes(percent)||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000)throw definite("FAST_ARM_PARAMS");
    if(mode==="buyback"){
      // Buyback seed: authenticated phone state (locked side + old
      // peak-2 level from its last sell, trail or stop). Server only
      // fires on its own observed cross up through the level.
      if(!seed||!["YES","NO"].includes(seed.side)||
         !Number.isSafeInteger(seed.levelUnits)||
         seed.levelUnits<=0||seed.levelUnits>=dz.CAP_UNITS)
        throw definite("FAST_ARM_SEED");
    }else if(seed&&seed.phoneSeed){
      // Phone-watch seed: phone observed hit-20 on public quotes while the
      // server stream was off (hosting usage). Authenticated session only;
      // bounded by market window. Server still requires its own observed
      // cross into 40..42 before firing.
      const close=Date.parse(claim.closeTime);
      if(!["YES","NO"].includes(seed.side)||!Number.isSafeInteger(seed.hitAtMs)||
         seed.hitAtMs<close-900000||seed.hitAtMs>now()+5000)
        throw definite("FAST_ARM_SEED");
    }else if(seed){
      // Signed seed must actually show the hit-20 cross on the locked
      // side, in this market/window; shape-only validation let a no-hit
      // seed level-fire a buy (audit probe 2026-12-19).
      const close=Date.parse(claim.closeTime);
      if(!["YES","NO"].includes(seed.side)||!dz.valid(seed.hitPrior)||!dz.valid(seed.hit)||
         seed.hitPrior.ticker!==claim.ticker||seed.hit.ticker!==claim.ticker||
         seed.hitPrior.closeTime!==claim.closeTime||seed.hit.closeTime!==claim.closeTime||
         seed.hitPrior.exchangeIndex!==claim.exchangeIndex||seed.hit.exchangeIndex!==claim.exchangeIndex||
         seed.hitPrior.observedAt>seed.hit.observedAt||
         seed.hit.observedAt<close-900000||seed.hit.observedAt>=close||
         !(dz.ask(seed.hitPrior,seed.side)>dz.HIT_UNITS&&dz.ask(seed.hitPrior,seed.side)<10000&&
           dz.ask(seed.hit,seed.side)<=dz.HIT_UNITS))
        throw definite("FAST_ARM_SEED");
    }
    this.claim=claim;this.anchorCents=anchorCents;this.wagerCents=wagerCents;
    this.percent=percent;this.cycle=cycle;this.kalshi=kalshi;
    this.readFunds=readFunds;this.now=now;
    this.mode=mode;this.levelUnits=seed?.levelUnits??null;
    this.rebuyUnits=seed?.rebuyUnits??dz.BUY_UNITS;
    if(!dz.validRebuy(this.rebuyUnits))throw definite("FAST_ARM_SEED");
    this.chop=dz.validChop(seed?.chop,Date.parse(claim.closeTime));
    if(!this.chop)throw definite("FAST_ARM_SEED");
    // Bounces before this cycle's sell, so an in-stream auto buyback
    // after a trail sell computes the same climbing rebuy the phone
    // would. Older phones omit it: derive from the rebuy level (48c
    // cap ambiguity is harmless: reset/increment both stay correct).
    this.bounces=0;
    if(!Number.isSafeInteger(this.bounces)||this.bounces<0||this.bounces>1000||
       this.rebuyUnits!==dz.BUY_UNITS)throw definite("FAST_ARM_SEED");
    this.autoBuyback=autoBuyback===true;
    this.side=seed?.side??null;this.phoneSeed=!!seed?.phoneSeed;
    this.hitPrior=seed?.hitPrior??null;this.hit=seed?.hit??null;
    this.hitAtMs=seed?.hitAtMs??seed?.hit?.observedAt??null; // autonomous chain re-seed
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
  // Seed the pre-cross sample (the trail-sell trigger tick, ask below
  // the buyback level) so a cross during the sell round-trip fires on
  // the freshest sample instead of being invisible to a fresh arm.
  seedPrev(sample){
    if(sample&&sample.ticker===this.claim.ticker)this.prev=sample;
  }
  async refresh(){
    if(this.refreshing)return this.refreshing;
    if(this.now()<this.nextRefreshAt)return null; // 429 backoff, no burst
    if(this.cache&&this.now()-this.cacheAt<REFRESH_MS)return null; // recent enough
    this.refreshing=(async()=>{
      try{
        // Positions only. Funds read (balance+subaccounts) was advisory
        // receipt data and cost 2 portfolio reads per arm/re-arm; size
        // is pre-armed from phone stake, balance checked after trade.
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
  observe(sample){
    if(this.fired||this.disarmed||sample.ticker!==this.claim.ticker)return null;
    // Andrew 2026-12-21: no buys in last 2 minutes.
    if(sample.observedAt>=Date.parse(this.claim.closeTime)-120000){this.prev=sample;return null;}
    const prior=this.prev;this.prev=sample;
    if(!this.side){
      if(!prior)return null;
      for(const side of ["YES","NO"]){
        const before=dz.ask(prior,side),after=dz.ask(sample,side);
        if(before>dz.HIT_UNITS&&before<10000&&after<=dz.HIT_UNITS){
          this.side=side;this.hitPrior=prior;this.hit=sample;break;
        }
      }
      return null;
    }
    if(this.mode==="buyback"){
      const ask=dz.ask(sample,this.side);
      if(ask<=0||ask>=10000)return null; // absent-ask sentinel
      dz.observeChop(this.chop,ask,sample.observedAt);
      const prevAsk=prior?dz.ask(prior,this.side):null;
      // No cancel below 40, no reset to 40: only cross UP peak.
      if(this.levelUnits!==null){
        // Level-fire first sample in level..level+2 (cross beat rotation).
        const crossed=prevAsk!==null&&prevAsk<this.levelUnits&&ask>=this.levelUnits;
        const levelFire=prevAsk===null&&ask>=this.levelUnits&&ask<=this.levelUnits+200;
        if((crossed||levelFire)&&ask<=this.levelUnits+200){
          this.fired=true;
          return {rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,mode:"buyback",
            triggerUnits:this.levelUnits,limitUnits:this.levelUnits,markUnits:this.levelUnits,cycle:this.cycle,percent:this.percent},
            hitPrior:this.hitPrior,hit:this.hit,prior:prior??sample,entry:sample,
            crossAt:sample.observedAt,phoneSeed:this.phoneSeed,levelSeed:levelFire};
        }
        if(crossed)return null; // gapped past level+2: wait for a fresh cross
        return null;
      }
      return null;
    }
    const after0=dz.ask(sample,this.side);
    if(after0>0&&after0<10000)dz.observeChop(this.chop,after0,sample.observedAt);
    if(!prior){
      // Jump beat stream startup: first server sample already in buy zone.
      // Fire level-triggered within limit (42) instead of missing the cross.
      if((this.phoneSeed||this.hit)&&after0>=this.rebuyUnits&&after0<=this.rebuyUnits+200){
        this.fired=true;
        return {rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,
          mode:"initial",triggerUnits:this.rebuyUnits,limitUnits:this.rebuyUnits,markUnits:this.rebuyUnits,cycle:this.cycle,percent:this.percent},
          hitPrior:this.hitPrior,hit:this.hit,prior:sample,entry:sample,crossAt:sample.observedAt,phoneSeed:this.phoneSeed,levelSeed:true};
      }
      return null;
    }
    const before=dz.ask(prior,this.side),after=after0;
    if(before<this.rebuyUnits&&after>=this.rebuyUnits&&after<=this.rebuyUnits+200){
      this.fired=true;
      return {rule:{id:dz.RULE_ID,mirrored:this.side==="NO",side:this.side,
        mode:"initial",triggerUnits:this.rebuyUnits,limitUnits:this.rebuyUnits,markUnits:this.rebuyUnits,cycle:this.cycle,percent:this.percent},
        hitPrior:this.hitPrior,hit:this.hit,prior,entry:sample,crossAt:sample.observedAt,phoneSeed:this.phoneSeed};
    }
    return null;
  }
  async submit(attempt){
    if(this.disarmed)throw definite("FAST_ARM_SUPERSEDED");
    const submitStart=this.now();
    if(attempt.rule.mode==="buyback"){
      const entryAsk=dz.ask(attempt.entry,this.side);
      if(entryAsk<attempt.rule.triggerUnits||entryAsk>attempt.rule.triggerUnits+200)
        throw definite("PATTERN_NOT_MATCHED_BUYBACK_CROSS");
    }else if(attempt.cancelledBuyback){
      const entryAsk=dz.ask(attempt.entry,this.side);
      if(entryAsk<this.rebuyUnits||entryAsk>this.rebuyUnits+200)
        throw definite("PATTERN_NOT_MATCHED_BUY_CROSS");
    }else if(attempt.phoneSeed||attempt.levelSeed){
      // Level fire on first armed sample (cross happened during stream
      // rotation/re-arm): hit evidence was validated at arm construction;
      // entry must still be inside 40..42.
      const entryAsk=dz.ask(attempt.entry,this.side);
      if(entryAsk<this.rebuyUnits||entryAsk>this.rebuyUnits+200)throw definite("PATTERN_NOT_MATCHED_PHONE_SEED_ENTRY");
    }else{
      const checked=dz.evidenceWithReason(attempt.hitPrior,attempt.hit,attempt.prior,attempt.entry,
        {id:dz.RULE_ID,mirrored:attempt.rule.mirrored,markUnits:this.rebuyUnits,
         cycle:this.cycle,percent:this.percent});
      if(!checked.rule)throw definite("PATTERN_NOT_MATCHED_"+checked.reason);
    }
    if(submitStart>=Date.parse(this.claim.closeTime)-120000)throw definite("PATTERN_LAST_2MIN_NO_BUY");
    // Andrew 2026-12-18: no balance fetch in the trigger path. Size is
    // pre-armed from the phone's percent stake (wagerCents); funds are
    // checked after the trade to set the next size. Pre-armed safety caps
    // still apply: 160 contracts, limit 42c, stake never above wager.
    // A cached open position (from arm-time read) still blocks.
    // Only a FRESH cache blocks: a stale position snapshot must not reject
    // crosses forever (refresh runs in background every 30s).
    // Only a position in THIS market blocks: a stale/settling position
    // in another market must not reject this cross (phone exposure
    // gate already prevents arming over a live position).
    if(this.cache&&this.cache.positions.some(p=>p?.ticker===this.claim.ticker)&&
       submitStart-this.cacheAt<=CACHE_TTL_MS)
      throw definite("OPEN_POSITION_EXISTS");
    const entryAsk=dz.ask(attempt.entry,this.side);
    const limitUnits=dz.buyLimit(attempt.rule.triggerUnits);
    // Percent stake per buy; count from buy limit + 2c fee
    // reserve. Stake too small for 1 contract at this price: no trade,
    // never rounded up.
    const maxCount=Math.min(dz.MAX_CONTRACTS,
      Math.floor(this.wagerCents*100/(limitUnits+200)));
    if(maxCount<1)throw definite("PATTERN_BUDGET_UNAVAILABLE");
    const funds=this.cache?.funds??{equityCents:0,cashCents:0,exchangeCashCents:0};
    const budget={budgetCents:this.wagerCents,maxCount};
    const order=orderPayload({ticker:this.claim.ticker,side:this.side,action:"BUY",
      count:format(budget.maxCount*100,2),limit:format(limitUnits,4),
      clientId:gateway.stableId(`deadzone-entry:${this.claim.ticker}:${this.cycle}`),
      exchangeIndex:this.claim.exchangeIndex});
    const orderAt=this.now();
    let receipt;
    try{receipt=await gateway.submit(this.kalshi,order);}
    catch(e){
      // Definite upstream rejection: safe to report, phone may re-arm.
      if(/^KALSHI_ORDER_REJECTED_|^KALSHI_RATE_LIMITED$/.test(e?.message||""))
        throw definite(e.message);
      throw e; // unknown outcome: never retry, phone reviews
    }
    // Zero-fill receipt can lie (live 2026-12-19 cycle7 filled 1, held
    // to settlement, every later cycle OPEN_POSITION_EXISTS). Verify
    // actual fills once, only on zero; adopt the real quantity. A failed
    // check flags unverifiedZero so the phone stands this market down
    // instead of rebuying over a possible hidden position.
    if(receipt.filled==="0.00"){
      try{
        let f=await gateway.fills(this.kalshi,{order,receipt,rule:attempt.rule,exchangeIndex:this.claim.exchangeIndex});
        if(f.quantity==="0.00"){
          // Fills reads lag (live 2026-12-19 cycle3: zero-fill really
          // filled 2, immediate fills read still 0, settlement 12 vs
          // 14). One delayed re-read before believing zero; phone
          // re-verifies again on receipt.
          await new Promise(r=>setTimeout(r,1200));
          f=await gateway.fills(this.kalshi,{order,receipt,rule:attempt.rule,exchangeIndex:this.claim.exchangeIndex});
        }
        if(f.quantity!=="0.00")receipt={...receipt,filled:f.quantity,zeroFillCorrected:true};
      }catch{receipt={...receipt,unverifiedZero:true};}
    }
    const doneAt=this.now();
    // Balance check AFTER the trade: refresh cached funds/positions in
    // the background so the next arm/size uses post-trade numbers.
    const cacheAgeMs=this.cacheAt?submitStart-this.cacheAt:null;
    this.cache=null;this.cacheAt=0; // no refresh burst; phone re-arms fresh stream
    if(!this.chop.firstBuyAtMs&&receipt.filled!=="0.00"){
      this.chop.firstBuyAtMs=attempt.crossAt;
      this.chop.above40=entryAsk>dz.BUY_UNITS;
    }
    return {order,receipt,rule:attempt.rule,fillLog:{triggerAskUnits:entryAsk,triggerUnits:attempt.rule.triggerUnits,limitUnits,filled:receipt.filled,zeroFill:receipt.filled==="0.00"},chop:{...this.chop},closeTime:this.claim.closeTime,
      exchangeIndex:this.claim.exchangeIndex,limitUnits,peakUnits:entryAsk,fillUnits:entryAsk,
      budgetCents:budget.budgetCents,equityCents:funds.equityCents,
      cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,
      timing:{crossAt:attempt.crossAt,triggerToOrderMs:orderAt-attempt.crossAt,
        orderRoundTripMs:doneAt-orderAt,cacheAgeMs,
        serverArm:true}};
  }
}
// Auto-arm the buyback in the SAME stream the moment a trail OR stop
// sell fills fully (Andrew 2026-12-21: buyback after every sell) (live 2026-12-20 17:15: sell filled 68c, phone
// drained 37 frames + rotated ~1s, buyback level 70 already 72-73 on
// first sample, outside level..level+2, cross-up never fired, ran to
// 99.9 flat, missed ~+$0.80). Mirrors autoSellArm. Level/limit rules
// buyback at peak (Andrew 2026-12-21), <90c, IOC limit level+2 —
// no chasing above the limit. Partial fills never auto-arm (position
// may remain; phone rotation path owns it).
// No start(): the arm-time positions refresh could read the just-sold
// position as still open and block the buyback; the server knows this
// sell filled fully and this arm is the one owner.
function autoBuybackArm({claim,record,cycle,bounces,anchorCents,wagerCents,percent,kalshi,prevSample=null}){
  if(!record||!["CHOP_TRAIL_SELL","DEADZONE_STOP_SELL"].includes(record.reason))return null;
  if(!Number.isSafeInteger(cycle))return null;
  const filled=record.receipt?.filled,side=record.rule?.side,peakUnits=record.peakUnits;
  if(!filled||filled==="0.00"||!["YES","NO"].includes(side)||
     !Number.isSafeInteger(peakUnits)||peakUnits<=0)return null; // level=peak must be >0
  if(record.qtyUnits!=null){
    let filledUnits;try{filledUnits=require("./kalshi-pattern-execution").fixed(filled,2);}catch{return null;}
    if(filledUnits<record.qtyUnits)return null; // partial: still holding
  }
  if(!Number.isSafeInteger(bounces)||bounces<0||bounces>1000)return null;
  const newBounces=0;
  const rebuyUnits=dz.rebuyUnits(newBounces);
  const levelUnits=peakUnits-dz.BUYBACK_UNITS;
  if(levelUnits>=dz.CAP_UNITS)return null;
  let arm;
  try{
    arm=new DeadZoneFastArm({claim,anchorCents,wagerCents,percent,cycle:cycle+1,
      mode:"buyback",bounces:newBounces,autoBuyback:true,
      seed:{side,levelUnits,rebuyUnits,chop:record.chop},kalshi});
  }catch{return null;}
  arm.seedPrev(prevSample);
  arm.register();
  return arm;
}
module.exports={DeadZoneFastArm,CACHE_TTL_MS,autoBuybackArm};
