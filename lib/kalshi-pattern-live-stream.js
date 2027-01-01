"use strict";
const crypto=require("node:crypto");
const {Orderbook}=require("./kalshi-quote-stream");
const autonomousLib=require("./kalshi-autonomous");
const {BtcSeries}=require("./kalshi-btc");
const {parseBrti}=require("./kalshi-brti-stream");
// Sequence is subscription-wide, not per market. Never bridge gaps using a
// REST snapshot or fabricate a new timestamp to order same-ms changes.
class PatternBooks {
  constructor(tickers) {
    this.allowed=new Set(tickers);
    this.books=new Map();
    this.seq=null;
    this.sid=null;
  }
  apply(event) {
    if(!event||typeof event!=="object"||typeof event.type!=="string")throw Error("INVALID_EVENT_ENVELOPE");
    // An update_subscription acknowledgement can itself consume a sequence.
    // Check it without treating it as a price observation.
    const isBook=["orderbook_snapshot","orderbook_delta"].includes(event.type);
    if(!isBook){
      // subscribed/ok/error acks arrive in varying shapes (seq/sid may be
      // absent, nested, or not yet assigned). They are not price data:
      // never tear the stream down over one. Consume the sequence only
      // when it is exactly the next one for this subscription.
      if(Number.isSafeInteger(event.seq)&&Number.isSafeInteger(event.sid)&&
         (this.seq===null||(event.sid===this.sid&&event.seq===this.seq+1))){
        this.seq=event.seq;this.sid=event.sid;
      }
      return null;
    }
    if(!Number.isSafeInteger(event.seq)||event.seq<1||!Number.isSafeInteger(event.sid)||event.sid<1)
      throw Error("INVALID_BOOK_SEQUENCE");
    if(this.seq!==null&&event.type!=="orderbook_snapshot"&&
       (event.sid!==this.sid||event.seq!==this.seq+1))throw Error("SEQUENCE_GAP");
    if(this.seq!==null&&event.type==="orderbook_snapshot"&&event.sid!==this.sid&&event.seq!==1)
      throw Error("SEQUENCE_GAP");
    const ticker=event.msg?.market_ticker;
    if(!this.allowed.has(ticker))throw Error("UNEXPECTED_BOOK_TICKER");
    let book=this.books.get(ticker);
    if(event.type==="orderbook_snapshot") {
      book=new Orderbook(ticker,false);
      this.books.set(ticker,book);
    }
    if(!book)throw Error("DELTA_BEFORE_SNAPSHOT");
    const quote=book.apply(event);
    this.seq=event.seq;this.sid=event.sid;
    return {ticker,...quote,snapshot:event.type==="orderbook_snapshot"};
  }
}
function sampleFor(claim,q,observedAt,exchangeAt,streamId,streamSeq,lookbackMs=120000) {
  const close=Date.parse(claim.closeTime);
  if(!Number.isSafeInteger(exchangeAt))throw Error("MISSING_EXCHANGE_TIMESTAMP");
  if(observedAt-exchangeAt>2000||exchangeAt-observedAt>2000)throw Error("UPSTREAM_STALE");
  if(observedAt<close-lookbackMs||observedAt>=close)return null;
  if(q.yes===null&&q.no===null)return null;
  const yesBid=q.no===null?0:10000-Math.round(Number(q.no)*10000);
  const yesAsk=q.yes===null?10000:Math.round(Number(q.yes)*10000);
  // Never sign a crossed/locked or out-of-range book as an observation:
  // downstream evidence and phone state both assume bid < ask.
  if(!Number.isSafeInteger(yesBid)||!Number.isSafeInteger(yesAsk)||
     yesBid<0||yesAsk>10000||yesBid>=yesAsk||
     (q.yes!==null&&(yesAsk<1||yesAsk>9999))||
     (q.no!==null&&(yesBid<1||yesBid>9999)))return null;
  return {ticker:claim.ticker,closeTime:claim.closeTime,exchangeIndex:claim.exchangeIndex,
    observedAt,exchangeAt,streamId,streamSeq,yesBid,yesAsk};
}
// The `fast` slot is shared: legacy managed-cycle arms carry a cycle
// OBJECT (observe/expireCheckpoint/acceptInitial), while DeadZoneFastArm
// carries its integer cycle NUMBER. Treating the number as the object
// threw "cycle.observe is not a function" on the first quote of every
// armed stream (live 2026-12-18, build 990), killing the fast trigger.
function managedCycleOf(fast){
  const c=fast?.cycle;
  return c&&typeof c==="object"&&typeof c.observe==="function"&&
    typeof c.expireCheckpoint==="function"?c:null;
}
function boundaryTimes(close,now) {
  return [close-120000,close-60000].filter(at=>at>now);
}
// Audit continuation (live 1121, 2027-01-01): a classified/filtered
// market turns the phone stream off at classification, long before
// close. The last-150s audit must still record to close, so an
// autonomous stream survives the phone disconnect even with no arm
// left, and chains audit-only on rotation/upstream fault instead
// of dying with partial rows and no final header.
function auditContinuation({autonomousEnabled,now,close,reason,clientGone,hasArm}) {
  const auditIncomplete=now<close-2000;
  return {
    clientCloseContinues:autonomousEnabled===true&&(hasArm===true||now<close),
    chain:autonomousEnabled===true&&reason!=="SESSION_EXPIRED"&&
      (clientGone===true||!["STREAM_ROTATE","CLIENT_CLOSED","RELAY_BACKPRESSURE"].includes(reason))&&
      (hasArm===true||reason==="MARKET_CLOSED"||auditIncomplete),
    auditOnly:hasArm!==true&&reason!=="MARKET_CLOSED"&&auditIncomplete,
  };
}
async function streamPatternQuotes(req,res,claims,headers,verifySession,sign,preview=null,adaptive=false,fast=null,signReceipt=null,sellArm=null,signSellReceipt=null,makeAutoSellArm=null,makeAutoBuybackArm=null,autonomous=null) {
  const WebSocket=require("ws");
  const streamId=crypto.randomUUID();
  const byTicker=new Map(claims.map(c=>[c.ticker,c]));
  const books=new PatternBooks([...byTicker.keys()]);
  const close=Date.parse(claims[0].closeTime);
  const lookbackMs=adaptive?900000:120000; // dead-zone full 15m window
  const windowStart=close-lookbackMs;
  res.status(200);
  res.setHeader("Content-Type","application/x-ndjson; charset=utf-8");
  res.setHeader("Cache-Control","no-store, no-transform");
  res.setHeader("X-Accel-Buffering","no");
  res.flushHeaders?.();
  await new Promise(resolve=>{
    let done=false,ws,timer,heartbeat,relaySeq=0,upstreamAt=Date.now();
    const boundaries=[];
    let submitting=0,deferredEnd=null,lastSample=null;
    // Build 1048 server autonomy: phone disconnect (wifi) must not kill
    // an armed takeover/exposure stream. clientGone keeps ws+arms alive
    // to rotation/close, then autonomous.chain re-invokes this endpoint
    // with serialized arm state. Only streams the phone opened as
    // autonomous (takeover or holding) continue; ordinary rotation /
    // phone-watch-off closes end exactly as before.
    let clientGone=false,chained=false;
    let flatKnown=!sellArm,positionToken=autonomous?.positionToken??null;
    let zeroBuy=null,zeroSell=null;
    const lastStake={anchorCents:fast?.anchorCents??sellArm?.anchorCents??null,
      wagerCents:fast?.wagerCents??sellArm?.wagerCents??null,
      percent:fast?.percent??sellArm?.percent??null};
    // One BTC series per stream, shared by buy+sell arms, seeded
    // from the phone/chain history so 5-min filters work across
    // 285s rotations. BRTI ticks arrive on this same websocket.
    const btc=(fast?.btc)||(sellArm?.btc)||new BtcSeries();
    // Audit-only continuation has no arm to carry BTC history:
    // seed from the chain/registry so audit BTC/EMA rows continue.
    if(!fast?.btc&&!sellArm?.btc&&autonomous?.btcSeed)btc.merge(autonomous.btcSeed);
    if(fast&&!fast.btc)fast.btc=btc;
    if(sellArm&&!sellArm.btc)sellArm.btc=btc;
    let dailyNetCents=fast?.dailyNetCents??sellArm?.dailyNetCents??0;
    const firstDay=(fast?.firstDay??sellArm?.firstDay)===true;
    const sizingMode=fast?.sizingMode??sellArm?.sizingMode??"full";
    let lastBrtiRelayMs=0,lastBrtiSourceMs=0;
    // Light/fast (Andrew 2026-12-31): while both sides are far
    // from the 10c/90c zone (>25c), >5 min left, nothing locked
    // or held, evaluate the arm at most every 250ms and relay
    // nothing to the phone. Side <=25c, final 5 minutes, a lock,
    // or a held position = fast: every tick, full relay.
    let lightMode=true,lastLightEvalMs=0;
    // Last-150s audit rows, 1/sec: [secLeft,observedAtMs,yesAskC,
    // noAskC,btcUsd,btcEma10,yesEma10C,noEma10C] — everything the
    // decision used, millisecond timing included (Andrew 2026-12-31).
    let auditSeed=autonomous?.auditState??null;
    const auditRows=Array.isArray(auditSeed?.rows)?[...auditSeed.rows]:[];let lastAuditSec=-1;
    let yesEma=null,noEma=null;
    const ema10Btc=atMs=>{
      const rows=btc.samples.filter(s=>s.t<=atMs);
      if(rows.length<10)return null;
      const alpha=2/11;let ema=rows[0].p;
      for(let i=1;i<rows.length;i++)ema=alpha*rows[i].p+(1-alpha)*ema;
      return Math.round(ema*100)/100;
    };
    // Capture the classification verdict into the audit seed the
    // moment it exists. Live 1120 bug: in-tick classification
    // (FILTERED_BTC_TOO_FAR_FROM_TARGET) nulled the arm without
    // seeding, so the final header logged side=null reason=NO_HIT10
    // for a market that hit 10c and was classified. The seeded-arm
    // path captured; the in-tick path did not. First verdict wins.
    const captureVerdict=()=>{
      if(!fast)return;
      auditSeed={...(auditSeed??{}),
        side:auditSeed?.side??fast.side??sellArm?.side??null,
        hitAtMs:auditSeed?.hitAtMs??fast.hitAtMs??sellArm?.hitAtMs??null,
        eligible:auditSeed?.eligible??fast.eligible??null,
        idleReason:auditSeed?.idleReason??fast.idleReason??null,
        filter:auditSeed?.filter??fast.filterResult??null,
        buyFired:auditSeed?.buyFired===true||fast.fired===true,
        sellFired:auditSeed?.sellFired===true||sellArm?.fired===true};
    };
    const buildAudit=reason=>{captureVerdict();return({
      ticker:claims[0].ticker,closeTime:claims[0].closeTime,
      targetUsd:claims[0].targetUsd??fast?.claim?.targetUsd??auditSeed?.targetUsd??null,
      at:Date.now(),endReason:reason,
      // Final only at/after close: early finishes (rotation,
      // supersede) are partials that merge, never the header.
      final:reason==="MARKET_CLOSED"||Date.now()>=close-2000,
      side:fast?.side??sellArm?.side??auditSeed?.side??null,
      hitAtMs:fast?.hitAtMs??sellArm?.hitAtMs??auditSeed?.hitAtMs??null,
      eligible:fast?.eligible??auditSeed?.eligible??null,
      idleReason:fast?.idleReason??auditSeed?.idleReason??null,
      buyFired:fast?.fired===true||auditSeed?.buyFired===true,
      sellFired:sellArm?.fired===true||auditSeed?.sellFired===true,
      sellGate:auditSeed?.sellGate??null,
      filter:fast?.filterResult??auditSeed?.filter??null,rows:auditRows});};
    const openedAt=upstreamAt;
    const previous=new Map();
    const cycle=managedCycleOf(fast);
    const cycleNotice=notice=>emit({type:"fast_cycle",ticker:claims[0].ticker,at:Date.now(),...notice});
    const chainState=reason=>{
      const stakeArm=fast&&!fast.fired?fast:(sellArm&&!sellArm.fired?sellArm:(zeroBuy||zeroSell));
      let fastArm=autonomousLib.serializeFastArm(fast);
      if(!fastArm&&zeroBuy)fastArm={...zeroBuy,cycle:zeroBuy.cycle+1};
      let sellArmBody=autonomousLib.serializeSellArm(sellArm,positionToken);
      if(!sellArmBody&&zeroSell)sellArmBody={...zeroSell,attempt:zeroSell.attempt+1};
      return {reason,ticker:claims[0].ticker,closeTime:claims[0].closeTime,
        flatKnown,fastArm,sellArm:sellArmBody,
        anchorCents:stakeArm?.anchorCents??lastStake.anchorCents,
        wagerCents:stakeArm?.wagerCents??lastStake.wagerCents,
        percent:stakeArm?.percent??lastStake.percent,
        sizingMode,dailyNetCents,firstDay,
        equityAnchorCents:stakeArm?.equityAnchorCents??fast?.equityAnchorCents??sellArm?.equityAnchorCents??null,
        dayKey:stakeArm?.dayKey??fast?.dayKey??sellArm?.dayKey??null,
        btcHistory:btc.export(Date.now()-420000),auditState:buildAudit(reason)};
    };
    const finish=(reason="STREAM_END")=>{
      if(done)return;
      if(submitting>0&&!["CLIENT_CLOSED","RELAY_BACKPRESSURE"].includes(reason)){deferredEnd=reason;return;}
      // Autonomous chain: at rotation/close with the phone gone, hand
      // the arm state to a fresh invocation instead of dying. STOP
      // disarm / session expiry never chains. Chain failure is logged
      // and the stream ends as before (stated limit, not silent).
      // Server-only (Andrew 2026-12-31): chain on rotation/close
      // with the phone gone, on market close regardless (phone may
      // be dark with TCP still open; supersede + stable client ids
      // prevent duplicates), and on ANY upstream fault — a dead
      // Kalshi socket must restart the server watcher, never wait
      // for the phone. Session expiry/disarm never chains.
      const continuation=auditContinuation({autonomousEnabled:!!autonomous?.chain,
        now:Date.now(),close,reason,clientGone,
        hasArm:!!(fast||sellArm||zeroBuy||zeroSell)});
      if(autonomous?.chain&&!chained&&continuation.chain){
        chained=true;
        const state=chainState(reason);
        state.auditOnly=continuation.auditOnly&&!state.fastArm&&!state.sellArm;
        if(state.fastArm||state.sellArm||reason==="MARKET_CLOSED"||state.auditOnly){
          void Promise.resolve().then(()=>autonomous.chain(state))
            .then(ok=>console.warn("SERVER_AUTONOMOUS_CHAIN",state.ticker,reason,ok?"ok":"failed"))
            .catch(()=>console.warn("SERVER_AUTONOMOUS_CHAIN",state.ticker,reason,"failed"))
            .finally(()=>finish(reason));
          return;
        }
      }
      // Maker-30: stop cancels an unfilled resting order (STOP /
      // market end / session expiry), except on a plain rotation,
      // where the order keeps resting to its close expiration and
      // the re-armed stream adopts it.
      // Audit every market's last 150s into the registry (phone
      // fetches into copy-logs) and emit live when connected.
      try{autonomous?.btcRecord?.(btc.export(Date.now()-420000));}catch{}
      try{
        const audit=buildAudit(reason);
        autonomous?.audit?.(audit);
        if(!clientGone&&!res.writableEnded&&!res.destroyed&&!res.writableNeedDrain)
          res.write(JSON.stringify({type:"market_audit",audit})+"\n");
      }catch{}
      done=true;preview?.stop();fast?.stop?.({cancelResting:reason!=="STREAM_ROTATE"});sellArm?.stop?.();clearTimeout(timer);clearInterval(heartbeat);for(const boundary of boundaries)clearTimeout(boundary);
      if(ws)ws.terminate();
      if(!res.writableEnded&&!res.destroyed){
        if(!res.writableNeedDrain){
          if(fast&&!fast.fired)res.write(JSON.stringify({type:"fast_idle",ticker:claims[0].ticker,at:Date.now(),reason})+"\n");
          // sell_idle is definite proof no sell order was sent; it also
          // carries the server's guard state so the phone re-seeds the
          // replacement arm without losing a guard pass it queued past.
          if(sellArm&&!sellArm.fired)res.write(JSON.stringify({type:"sell_idle",ticker:claims[0].ticker,at:Date.now(),reason,peakUnits:sellArm.peakUnits,lineUnits:sellArm.currentSellLineUnits?.()??null})+"\n");
          res.write(JSON.stringify({type:"end",reason,at:Date.now()})+"\n");
        }
        res.end();
      }
      resolve();
    };
    const emit=(frame)=>{
      if(done||clientGone)return;
      if(!res.write(JSON.stringify(frame)+"\n"))finish("RELAY_BACKPRESSURE");
    };
    const fireBuy=(arm,attempt,sample)=>{
      submitting++;
      void arm.submit(attempt).then(record=>{
        cycle?.acceptInitial(record);
        const signedBuy=signReceipt(record);
        // Maker-30 resting receipt: filled 0 with remaining>0 is a
        // live resting order, NOT flat and NOT a zero-fill re-arm.
        // Only filled 0 AND remaining 0 is definite flat.
        const restingLeft=record.receipt?.remaining&&record.receipt.remaining!=="0.00";
        if((record.receipt?.filled&&record.receipt.filled!=="0.00")||restingLeft){
          flatKnown=false;positionToken=signedBuy?.token??positionToken;zeroBuy=null;
        }else{
          // Once per market: a definite zero/zero receipt never
          // re-arms a second placement.
          flatKnown=true;zeroBuy=null;
        }
        auditSeed={...(auditSeed??{}),buyFired:true};
        emit({type:"fast_result",ticker:sample.ticker,at:Date.now(),side:attempt.rule.side,peakUnits:record.peakUnits,result:signedBuy});
        // Auto-arm the sell trigger in this same stream on fill:
        // no phone accounting/rotation gap with no exit armed.
        if(makeAutoSellArm&&!sellArm&&!done){
          try{sellArm=makeAutoSellArm(record,arm,btc);}catch{sellArm=null;}
          if(sellArm){
            emit({type:"sell_armed",ticker:sample.ticker,at:Date.now(),side:sellArm.side,attempt:sellArm.attempt,peakUnits:sellArm.peakUnits,fillUnits:sellArm.fillUnits,lineUnits:sellArm.currentSellLineUnits?.()??null,sellLineUnits:sellArm.currentSellLineUnits?.()??null,classification:require("./kalshi-deadzone").classificationObject({side:sellArm.side,hitAtMs:sellArm.hitAtMs,eligible:sellArm.eligible}),auto:true});
            // Level-trigger on the freshest sample: already below
            // the sell line sells now, not seconds later.
            if(lastSample){const sa=sellArm.observe(lastSample);if(sa)fireSell(sa,lastSample);}
          }
        }
      }).catch(e=>{
        // Definite rejection (no order placed) vs unknown outcome.
        // Neither is retried; unknown keeps the phone's durable claim.
        // Definite eligible-cross rejection is the phone's failure-alert signal.
        if(e?.definite)emit({type:"fast_rejected",ticker:sample.ticker,at:Date.now(),side:attempt.rule.side,reason:String(e.message).slice(0,80)});
        else emit({type:"fast_unknown",ticker:sample.ticker,at:Date.now(),side:attempt.rule.side});
      }).finally(()=>{submitting--;if(deferredEnd)finish(deferredEnd);});
    };
    const fireSell=(attempt,triggerSample)=>{
      const arm=sellArm;
      submitting++;
      void arm.submit(attempt).then(record=>{
        const filledUnits=Math.round(Number(record.receipt?.filled||0)*100);
        if(filledUnits>0&&Number.isSafeInteger(record.fillUnits)&&
           Number.isSafeInteger(record.bidUnits))
          dailyNetCents+=Math.round(filledUnits/100*(record.bidUnits-record.fillUnits)/100);
        if(filledUnits>0&&filledUnits>=(record.qtyUnits??arm.qtyUnits)){flatKnown=true;zeroSell=null;}
        else{flatKnown=false;
          zeroSell=autonomousLib.serializeSellArm({...arm,fired:false,disarmed:false},positionToken);}
        // Sell arm is nulled below; capture fired+gate for audit.
        auditSeed={...(auditSeed??{}),sellFired:true,sellGate:record.sellGate??attempt.sellGate??null};
        emit({type:"sell_result",ticker:attempt.ticker||claims[0].ticker,at:Date.now(),side:attempt.side,reason:attempt.reason,result:signSellReceipt(record)});
        if(sellArm===arm)sellArm=null;
        // Auto-arm the repeat buy in this same stream on a full
        // slow-bulk sell fill: no phone drain/rotation gap. Seeded
        // with the sell trigger tick so a cross up through the buy
        // line during the sell round-trip fires on the next sample.
        if(makeAutoBuybackArm&&arm.autoRepeat&&!done){
          let bb=null;
          try{bb=makeAutoBuybackArm(record,arm,triggerSample);}catch{bb=null;}
          if(bb){
            fast?.stop?.();fast=bb;
            emit({type:"buyback_armed",ticker:claims[0].ticker,at:Date.now(),side:bb.side,cycle:bb.cycle,mode:"repeat",levelUnits:bb.currentBuyLineUnits?.()??null,classification:require("./kalshi-deadzone").classificationObject({side:bb.side,hitAtMs:bb.hitAtMs,crossed30Before:bb.crossed30Before,windowAtMs:bb.windowAtMs,eligible:bb.eligible}),auto:true});
            if(lastSample&&lastSample!==triggerSample){
              let ba=null;
              try{verifySession();ba=bb.observe(lastSample);}catch{ba=null;}
              if(ba)fireBuy(bb,ba,lastSample);
            }else if(lastSample){
              bb.observe(lastSample); // seed prev; cross needs a later tick
            }
          }
        }
      }).catch(e=>{
        if(e?.definite)emit({type:"sell_rejected",ticker:claims[0].ticker,at:Date.now(),side:attempt.side,reason:String(e.message).slice(0,80),peakUnits:arm.peakUnits,lineUnits:arm.currentSellLineUnits?.()??null});
        else emit({type:"sell_unknown",ticker:claims[0].ticker,at:Date.now(),side:attempt.side});
      }).finally(()=>{submitting--;if(deferredEnd)finish(deferredEnd);});
    };
    res.on("close",()=>{
      if(done||clientGone)return;
      // Continue past phone disconnect even with no arm left:
      // classified/filtered markets turn the phone stream off at
      // classification, and the audit must record to close
      // (live 1121: filtered markets had partial rows, no header).
      if(auditContinuation({autonomousEnabled:autonomous?.enabled,
          now:Date.now(),close,reason:"CLIENT_CLOSED",clientGone,
          hasArm:!!(fast||sellArm||submitting>0)}).clientCloseContinues){
        clientGone=true;
        console.warn("SERVER_AUTONOMOUS_CLIENT_GONE",claims[0].ticker,
          "stream continues without phone until rotation/close");
        return;
      }
      finish("CLIENT_CLOSED");
    });
    if(preview){emit({type:"fast_preview_mode",mode:"READ_ONLY",at:Date.now()});preview.start();}
    if(fast?.idleReason){
      // Seeded crossed-30-before/ineligible: idle now so the phone
      // stops server-arming this market without waiting for a tick.
      emit({type:"fast_idle",ticker:claims[0].ticker,at:Date.now(),reason:fast.idleReason,
        classification:require("./kalshi-deadzone").classificationObject({side:fast.side,hitAtMs:fast.hitAtMs,crossed30Before:fast.crossed30Before,windowAtMs:fast.windowAtMs,eligible:fast.eligible,idleReason:fast.idleReason})});
      // Keep the seeded verdict for the audit header: nulling the
      // arm here made filtered markets log filter=null/eligible=null.
      captureVerdict();fast.stop?.();fast=null;
    }
    // Rotate before Vercel's 300s function limit. A reconnect uses new
    // signed observations; the phone keeps only same-market lookback history.
    const lifetime=Math.max(0,close-Date.now());
    timer=setTimeout(()=>finish(adaptive&&lifetime>285000?"STREAM_ROTATE":"MARKET_CLOSED"),adaptive?Math.min(285000,lifetime):lifetime);
    heartbeat=setInterval(()=>{
      try{verifySession();}catch(e){
        // Audit-only recording (no arm, nothing can order) must
        // not die when the phone opens the next market's stream
        // and supersedes this one before close. STOP disarm and
        // real session expiry still end it.
        if(!(e?.message==="SESSION_SUPERSEDED"&&!fast&&!sellArm&&Date.now()<close)){
          finish("SESSION_EXPIRED");return;
        }
      }
      if(Date.now()-upstreamAt>25000||(books.books.size<claims.length&&Date.now()-openedAt>15000)){
        finish("UPSTREAM_TIMEOUT");return;
      }
      try{autonomous?.btcRecord?.(btc.export(Date.now()-420000));}catch{}
      // Record audit rows into the registry as they accumulate,
      // not only at finish: a dead instance must not take the
      // whole market's rows with it.
      try{autonomous?.audit?.(buildAudit("RECORDING"));}catch{}
      emit({type:"heartbeat",at:Date.now(),ready:books.books.size});
    },10000);
    // The two actual window boundaries need fresh replacement snapshots
    // even if the price has not changed. This is not periodic REST polling.
    const checkpoints=boundaryTimes(close,Date.now());
    if(cycle&&cycle.checkpoint>Date.now())checkpoints.push(cycle.checkpoint);
    for(const at of checkpoints)boundaries.push(setTimeout(()=>{
      if(done||ws?.readyState!==WebSocket.OPEN||books.sid===null)return;
      ws.send(JSON.stringify({id:at===close-240000?4:at===close-120000?2:at===close-45000?5:3,cmd:"update_subscription",params:{
        sids:[books.sid],action:"get_snapshot",market_tickers:[...byTicker.keys()]}}));
    },Math.max(0,at-Date.now())));
    if(cycle)boundaries.push(setTimeout(()=>{
      const notice=cycle.expireCheckpoint();if(notice&&!done)cycleNotice(notice);
    },Math.max(0,cycle.checkpoint+1001-Date.now())));
    try{
      ws=new WebSocket("wss://external-api-ws.kalshi.com/trade-api/ws/v2",
        {headers,handshakeTimeout:7000,maxPayload:2*1024*1024,perMessageDeflate:false});
      ws.on("open",()=>{
        if(done)return;
        upstreamAt=Date.now();
        ws.send(JSON.stringify({id:1,cmd:"subscribe",params:{
          channels:["orderbook_delta"],market_tickers:[...byTicker.keys()],update_interval_ms:0}}));
        // BTC index on the same socket for filters/EMA sell gate.
        ws.send(JSON.stringify({id:2,cmd:"subscribe",params:{
          channels:["cfbenchmarks_value_5hz"],index_ids:["BRTI"]}}));
      });
      ws.on("ping",()=>{upstreamAt=Date.now();});
      ws.on("close",()=>finish("UPSTREAM_CLOSED"));
      ws.on("error",()=>finish("UPSTREAM_ERROR"));
      ws.on("message",data=>{
        if(done)return;
        const observedAt=Date.now();
        try{
          const event=JSON.parse(data.toString());
          if(event.type!=="cfbenchmarks_value_5hz")upstreamAt=observedAt;
          if(event.type==="cfbenchmarks_value_5hz"){
            const tick=parseBrti(event);
            if(tick&&tick.sourceMs>lastBrtiSourceMs&&
               observedAt-tick.sourceMs<=10000&&tick.sourceMs-observedAt<=2000){
              lastBrtiSourceMs=tick.sourceMs;
              btc.push(tick.sourceMs,Number(tick.price));
              // Relay 1/s even in light mode: the phone BTC tracker
                // seeds every re-arm, and light-mode starvation reset
                // it to 1-10 samples -> HISTORY_SHORT missed winners.
                if(observedAt-lastBrtiRelayMs>=1000){
                lastBrtiRelayMs=observedAt;
                emit({type:"brti",at:observedAt,sourceMs:tick.sourceMs,price:tick.price});
              }
            }
            return;
          }
          if(["error","unsubscribed"].includes(event.type)){finish("SUBSCRIPTION_ERROR");return;}
          const q=books.apply(event);
          if(!q)return;
          if(observedAt<windowStart||observedAt>=close)return;
          // Sending timestamp and delta timestamp are optional. Missing timestamps
          // must not tear down the subscription or authorize an entry. Apply the
          // sequenced book update, withhold the quote and wait for a fresh event.
          const exchangeAt=event.sending_ts_ms??event.msg.ts_ms;
          if(!Number.isSafeInteger(exchangeAt)){
            preview?.invalidate(q.ticker);
            previous.delete(q.ticker);
            relaySeq++;
            console.warn("PATTERN_STREAM_MISSING_EXCHANGE_TIMESTAMP",q.ticker,event.type);
            emit({type:"unavailable",ticker:q.ticker,seq:relaySeq,at:observedAt});
            return;
          }
          const sample=sampleFor(byTicker.get(q.ticker),q,observedAt,exchangeAt,streamId,relaySeq+1,lookbackMs);
          const signature=String(q.yes)+":"+String(q.no);
          if(!sample){
            previous.delete(q.ticker);
            relaySeq++;
            preview?.invalidate(q.ticker);
            emit({type:"unavailable",ticker:q.ticker,seq:relaySeq,at:observedAt});
            return;
          }
          lastSample=sample;
          const secLeft=Math.floor((close-observedAt)/1000);
          if(secLeft<=150&&secLeft>=0&&secLeft!==lastAuditSec){
            lastAuditSec=secLeft;
            const btcNow=btc.latestAtOrBefore(observedAt);
            const a10=2/11;
            yesEma=yesEma===null?sample.yesAsk/100:a10*(sample.yesAsk/100)+(1-a10)*yesEma;
            const noAskC=(10000-sample.yesBid)/100;
            noEma=noEma===null?noAskC:a10*noAskC+(1-a10)*noEma;
            auditRows.push([secLeft,observedAt,sample.yesAsk/100,noAskC,
              btcNow?Math.round(btcNow.p*100)/100:null,ema10Btc(observedAt),
              Math.round(yesEma*100)/100,Math.round(noEma*100)/100]);
          }
          const minAskUnits=Math.min(sample.yesAsk,10000-sample.yesBid);
          lightMode=!sellArm&&!fast?.side&&close-observedAt>300000&&minAskUnits>2500;
          if(lightMode&&observedAt-lastLightEvalMs<250)return;
          if(lightMode)lastLightEvalMs=observedAt;
          // Rule 94: evaluate and submit on the server BEFORE signing or relaying the quote.
          if(fast&&!fast.fired){
            let attempt=null;
            try{verifySession();attempt=fast.observe(sample);}
            catch(fe){
              // A fast-trigger fault with no order sent must not kill the
              // quote stream or lock the market: disarm server-side and
              // let the phone state machine trade this market instead.
              const cat=String(fe?.message||fe?.name||"FAST_ERROR").replace(/[^A-Za-z0-9_]/g,"_").slice(0,60);
              console.warn("LEAVE10_FAST_DISARMED",cat);
              emit({type:"fast_rejected",ticker:sample.ticker,at:Date.now(),side:fast.side||"PENDING",reason:"FAST_DISARMED_"+cat});
              captureVerdict();fast.stop?.();fast=null;
            }
            if(attempt)fireBuy(fast,attempt,sample);
            else if(fast?.idleReason){
              // Crossed 30 before the window / missed window: never
              // buy this market. Existing fast_idle frame tells the
              // phone to stop server-arming it (next market).
              emit({type:"fast_idle",ticker:sample.ticker,at:Date.now(),reason:fast.idleReason,
                classification:require("./kalshi-deadzone").classificationObject({side:fast.side,hitAtMs:fast.hitAtMs,crossed30Before:fast.crossed30Before,windowAtMs:fast.windowAtMs,eligible:fast.eligible,idleReason:fast.idleReason})});
              captureVerdict();fast.stop?.();fast=null;
            }
          }
          // Server sell trigger: same no-reads-before-order rule as the
          // buy arm. A fault disarms to phone-side dzSell, never locks.
          if(sellArm&&!sellArm.fired){
            let attempt=null;
            try{verifySession();attempt=sellArm.observe(sample);}
            catch(se){
              const cat=String(se?.message||se?.name||"SELL_ERROR").replace(/[^A-Za-z0-9_]/g,"_").slice(0,60);
              console.warn("LEAVE10_SELL_DISARMED",cat);
              emit({type:"sell_rejected",ticker:sample.ticker,at:Date.now(),side:sellArm.side,reason:"FAST_DISARMED_"+cat,peakUnits:sellArm.peakUnits,lineUnits:sellArm.currentSellLineUnits?.()??null});
              sellArm.stop?.();sellArm=null;
            }
            if(attempt)fireSell(attempt,sample);
            else if(sellArm?.idleReason&&!sellArm.idleEmitted){
              sellArm.idleEmitted=true;
              emit({type:"sell_idle",ticker:sample.ticker,at:Date.now(),reason:sellArm.idleReason,
                peakUnits:sellArm.peakUnits,lineUnits:null});
            }
          }
          // Evaluate on the server before relay deduplication: repeated best
          // prices and checkpoint snapshots can be fresh eligible observations.
          if(cycle&&submitting===0){
            const action=cycle.observe(sample);
            if(action?.notice)cycleNotice(action.notice);
            if(action?.order&&!done){
              verifySession();submitting++;
              const pending=cycle.submit(action);
              cycleNotice({stage:action.kind+"_TRIGGER",side:action.side,limitUnits:action.limit});
              void pending.then(cycleNotice).catch(()=>{
                cycleNotice({stage:"MANAGED_WRITE_UNCERTAIN",side:action.side,kind:action.kind});
                deferredEnd="MANAGED_WRITE_UNCERTAIN";
              }).finally(()=>{submitting--;if(deferredEnd)finish(deferredEnd);});
            }
          }
          const repeated=!q.snapshot&&previous.get(q.ticker)===signature;
          // Usage cut (2026-12-18, Vercel free quota exhausted): never relay
          // or sign a quote whose best prices are unchanged. Server arms
          // above already evaluated this tick; the phone state machine only
          // acts on price changes, and heartbeats prove liveness. This cuts
          // relay bandwidth + signing CPU by the repeat share (majority of
          // book deltas) with zero trigger change.
          if(repeated)return;
          previous.set(q.ticker,signature);
          relaySeq++;
          // Preview is still strictly read-only.
          let candidate=null;
          if(preview){
            verifySession();
            candidate=preview.observe(sample);
          }
          if(lightMode)return; // light: server watches, phone gets heartbeats only
          emit({type:"quote",seq:relaySeq,at:observedAt,auditOnly:false,sample:{...sample,proof:sign(sample)}});
          if(candidate){
            const {order,...diagnostic}=candidate;
            emit({type:"fast_preview",mode:"READ_ONLY",at:Date.now(),...diagnostic});
          }
        }catch(e){
          const reasons={
            "invalid fixed-point number":"INVALID_FIXED_POINT",
            "unexpected negative number":"NEGATIVE_UNSIGNED_VALUE",
            "invalid precision":"INVALID_BOOK_PRECISION",
            "invalid price":"INVALID_BOOK_PRICE",
            "invalid orderbook event":"INVALID_BOOK_ENVELOPE",
            "orderbook sequence gap":"BOOK_SEQUENCE_GAP",
            "unexpected replacement snapshot":"UNEXPECTED_SNAPSHOT",
            "invalid snapshot levels":"INVALID_SNAPSHOT_LEVELS",
            "invalid level":"INVALID_PRICE_LEVEL",
            "duplicate level":"DUPLICATE_PRICE_LEVEL",
            "delta without snapshot":"INVALID_DELTA_SIDE_OR_SNAPSHOT",
            "negative book depth":"NEGATIVE_BOOK_DEPTH"
          };
          const reason=["SEQUENCE_GAP","DELTA_BEFORE_SNAPSHOT","UPSTREAM_STALE","MISSING_EXCHANGE_TIMESTAMP",
            "INVALID_EVENT_ENVELOPE","INVALID_BOOK_SEQUENCE","UNEXPECTED_BOOK_TICKER"].includes(e.message)
            ?e.message:Object.hasOwn(reasons,e.message)?reasons[e.message]
            :"INVALID_BOOK_EVENT_"+String(e?.name||"Error").replace(/[^A-Za-z0-9_]/g,"_").slice(0,40)+
              (e?.name==="TypeError"||e?.name==="ReferenceError"
                ?"_"+String(e.message||"").replace(/[^A-Za-z0-9]+/g,"_").slice(0,48):"");
          // Fixed categories only; never log raw upstream messages or secrets.
          console.warn("PATTERN_STREAM_PARSE_FAILURE",reason);
          finish(reason);
        }
      });
    }catch{finish("UPSTREAM_CONNECT_FAILED");}
  });
}
module.exports={PatternBooks,sampleFor,boundaryTimes,streamPatternQuotes,managedCycleOf,auditContinuation};
