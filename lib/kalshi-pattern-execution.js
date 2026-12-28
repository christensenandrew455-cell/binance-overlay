"use strict";
// Kalshi V2 single YES-price order adapter. No network call in this module.
const {coinForTicker}=require("./kalshi-pattern-schedule");
function fixed(s,places) {
 if(typeof s!=="string"||!new RegExp("^\\d{1,8}(?:\\.\\d{1,"+places+"})?$").test(s))throw Error("INVALID_FIXED_POINT");
 const [w,f=""]=s.split(".");
 return Number(w)*10**places+Number(f.padEnd(places,"0"));
}
function format(n,places){if(!Number.isSafeInteger(n)||n<0)throw Error("INVALID_UNITS");return (n/10**places).toFixed(places);}
// Limit adverse execution movement to three cents per fresh quote.
// Round toward the quote onto whole-cent levels, without exceeding tolerance.
// Keep the actual observed price if it is already beyond 1c/99c.
function executionLimit(quoteUnits,action){
 if(!Number.isSafeInteger(quoteUnits)||quoteUnits<1||quoteUnits>9999||!["BUY","SELL"].includes(action))
  throw Error("INVALID_EXECUTION_QUOTE");
 return action==="BUY"
  ?Math.max(quoteUnits,Math.floor(Math.min(9900,quoteUnits+300)/100)*100)
  :Math.min(quoteUnits,Math.ceil(Math.max(100,quoteUnits-300)/100)*100);
}
// Kalshi tick: 0.1c below 10c / above 90c, whole cents 10-90c. A limit
// like 10.7c (buyback entry 8.7c + 2c cushion) or 89.99c cap is rejected
// INVALID_PRICE (live 2026-12-19 cycle36). Snap the YES price onto a
// valid tick, never worse than intended: bid floors, ask ceils.
function tickSnap(yesUnits,book){
 const tick=yesUnits<1000||yesUnits>9000?10:100;
 return book==="bid"?Math.floor(yesUnits/tick)*tick:Math.ceil(yesUnits/tick)*tick;
}
// Default: IOC taker order (unchanged shape). resting:true builds the
// maker-30 resting order instead: good_till_canceled + post_only with
// expiration_time (epoch seconds, the market close). Resting is
// BUY-only; a resting sell is never authorized. Price conversion is
// the same V2 single-YES-price mapping: YES buy 30c = bid 0.3000,
// NO buy 30c = ask 0.7000.
function orderPayload({ticker,side,action,count,limit,clientId,exchangeIndex,resting=false,expirationTimeSec=null}){
 if(!coinForTicker(ticker)||!["YES","NO"].includes(side)||!["BUY","SELL"].includes(action)||
 !/^[A-Za-z0-9_-]{8,64}$/.test(clientId||"")||!Number.isSafeInteger(exchangeIndex)||exchangeIndex<0)throw Error("INVALID_PATTERN_ORDER");
 if(resting!==false&&resting!==true)throw Error("INVALID_PATTERN_ORDER");
 if(resting&&(action!=="BUY"||!Number.isSafeInteger(expirationTimeSec)||expirationTimeSec<=0))
  throw Error("INVALID_PATTERN_ORDER");
 const qty=fixed(count,2),px=fixed(limit,4);
 if(qty<1||qty>100000||px<1||px>9999)throw Error("INVALID_PATTERN_ORDER");
 const buy=action==="BUY",yes=side==="YES",book=buy===yes?"bid":"ask";
 const yesPx=tickSnap(yes?px:10000-px,book);
 if(yesPx<1||yesPx>9999)throw Error("INVALID_PATTERN_ORDER");
 if(resting)return {ticker,client_order_id:clientId,side:book,count:format(qty,2),
  price:format(yesPx,4),time_in_force:"good_till_canceled",post_only:true,
  expiration_time:expirationTimeSec,
  self_trade_prevention_type:"taker_at_cross",cancel_order_on_pause:true,
  reduce_only:false,exchange_index:exchangeIndex};
 return {ticker,client_order_id:clientId,side:book,count:format(qty,2),
 price:format(yesPx,4),time_in_force:"immediate_or_cancel",
 self_trade_prevention_type:"taker_at_cross",cancel_order_on_pause:true,
 reduce_only:!buy,exchange_index:exchangeIndex};
}
function conservativeBudget({equityCents,cashCents,exchangeCashCents,anchorCents,wagerCents,openExposureCents,limitUnits=10000,manual=false,feeReserveUnits=1000}){
 const values=[equityCents,cashCents,exchangeCashCents,anchorCents,wagerCents,openExposureCents];
 if(!Number.isSafeInteger(feeReserveUnits)||feeReserveUnits<200||!Number.isSafeInteger(limitUnits)||limitUnits<1||limitUnits>10000||values.some(x=>!Number.isSafeInteger(x)||x<0)||anchorCents<=0||cashCents>equityCents||exchangeCashCents>cashCents)throw Error("INVALID_RISK_STATE");
 if(equityCents<=Math.floor(anchorCents/2))return {locked:true,budgetCents:0,maxCount:0};
 // Initial policy: one live position at a time; no multiplication of the existing 30% cap.
 if(openExposureCents>0||(!manual&&equityCents<10000))return {locked:false,budgetCents:0,maxCount:0};
 const budgetCents=Math.min(wagerCents,manual?Number.MAX_SAFE_INTEGER:Math.floor(equityCents*.30),manual?Number.MAX_SAFE_INTEGER:60000,cashCents,exchangeCashCents);
 // Use the actual observed limit plus a conservative per-contract fee reserve.
 // 100 price units per cent; the count is rounded down.
 return {locked:false,budgetCents,maxCount:Math.min(1000,Math.floor(budgetCents*100/(limitUnits+feeReserveUnits)))};
}
// Preserve the affordable whole-contract count and use only spare budget for
// a bounded 2c IOC price cushion. A lower execution price is still preferred.
// Never relax the observed-ask signal threshold or exceed the all-in stake.
function directEntryLimit(observedUnits,budget){
 if(!Number.isSafeInteger(observedUnits)||observedUnits<2000||observedUnits>9999||
    !Number.isSafeInteger(budget?.maxCount)||budget.maxCount<1||
    !Number.isSafeInteger(budget?.budgetCents)||budget.budgetCents<0)throw Error("INVALID_ENTRY_BUDGET");
 const affordable=BigInt(budget.budgetCents)*100n/BigInt(budget.maxCount)-200n;
 if(affordable<BigInt(observedUnits))throw Error("INVALID_ENTRY_BUDGET");
 const cap=Number(affordable>9999n?9999n:affordable);
 // Use whole-cent increments for the cushion; preserve a valid sub-cent ask.
 return Math.max(observedUnits,Math.floor(Math.min(observedUnits+200,cap,9900)/100)*100);
}
function confirmedIOC(raw,order){
 const o=raw?.order??raw;
 const filled=fixed(o?.fill_count,2),remaining=fixed(o?.remaining_count,2),requested=fixed(order.count,2);
 if(typeof o.order_id!=="string"||!o.order_id||o.client_order_id!==order.client_order_id||
 filled>requested||remaining!==0||
 (order.time_in_force==="fill_or_kill"&&filled!==0&&filled!==requested))throw Error("ORDER_STATUS_UNCERTAIN");
 return {orderId:o.order_id,clientId:o.client_order_id,filled:format(filled,2),remaining:format(remaining,2),requested:order.count};
}
// Resting (GTC post-only) receipt: filled may be partial or zero and
// remaining may be >0 while the order rests. filled+remaining must
// equal the requested count; status, when present, must be a known
// resting/final state. Receipt fields mirror confirmedIOC plus
// resting/status so the phone can show an unfilled resting order.
function confirmedResting(raw,order){
 const o=raw?.order??raw;
 const filled=fixed(o?.fill_count,2),remaining=fixed(o?.remaining_count,2),requested=fixed(order.count,2);
 if(typeof o.order_id!=="string"||!o.order_id||o.client_order_id!==order.client_order_id||
 filled+remaining!==requested||
 (o.status!=null&&!["resting","executed","canceled"].includes(o.status)))
  throw Error("ORDER_STATUS_UNCERTAIN");
 return {orderId:o.order_id,clientId:o.client_order_id,filled:format(filled,2),
  remaining:format(remaining,2),requested:order.count,
  resting:remaining>0,status:o.status??(remaining>0?"resting":"executed")};
}
function reconcileFills(rows,order,receipt,heldSide){
 if(!Array.isArray(rows)||!["YES","NO"].includes(heldSide))throw Error("INVALID_FILLS");
 let qty=0,cost=0,fees=0;
 const ids=new Set();
 const action=order.reduce_only?"sell":"buy";
 for(const f of rows){
  if(typeof f.fill_id!=="string"||!f.fill_id||ids.has(f.fill_id)||f.order_id!==receipt.orderId||
     (f.ticker??f.market_ticker)!==order.ticker||
     (f.exchange_index!=null&&f.exchange_index!==order.exchange_index))throw Error("FILL_IDENTITY_MISMATCH");
  // Prefer the V2 book-side field. Older records may instead expose outcome/action.
  if(f.book_side!=null ? f.book_side!==order.side :
      (f.outcome_side??f.side)!==heldSide.toLowerCase()||f.action!==action)throw Error("FILL_SIDE_MISMATCH");
  ids.add(f.fill_id);
  const q=fixed(f.count_fp,2);
  const yes=f.yes_price_dollars==null?10000-fixed(f.no_price_dollars,4):fixed(f.yes_price_dollars,4);
  const px=heldSide==="YES"?yes:10000-yes;
  // Preserve micro-dollar precision; do not round each fee separately.
  const fee=fixed(f.fee_cost,6);
  if(q<=0||yes<=0||yes>=10000)throw Error("FILL_PRICE_MISMATCH");
  if(f.no_price_dollars!=null&&fixed(f.no_price_dollars,4)!==10000-yes)throw Error("FILL_PRICE_MISMATCH");
  const limit=heldSide==="YES"?fixed(order.price,4):10000-fixed(order.price,4);
  if(action==="buy"?px>limit:px<limit)throw Error("FILL_LIMIT_MISMATCH");
  qty+=q;cost+=q*px;fees+=fee;
  if(!Number.isSafeInteger(cost)||!Number.isSafeInteger(fees))throw Error("FILL_OVERFLOW");
 }
 const expected=fixed(receipt.filled,2),requested=fixed(order.count??receipt.requested??receipt.filled,2);
 if(qty<expected)throw Error("FILL_HISTORY_PENDING");
 // Receipt fill_count can under-report (live 2026-12-19 cycle7: receipt
 // 0.00, fills/position/settlement proved 1 filled and held to a $1 win).
 // Actual fills are truth, bounded by the requested quantity.
 if(qty>requested)throw Error("FILL_COUNT_MISMATCH");
 return {quantity:format(qty,2),notionalMicros:cost,feeMicros:fees};
}
module.exports={executionLimit,tickSnap,orderPayload,conservativeBudget,directEntryLimit,confirmedIOC,confirmedResting,reconcileFills,fixed,format};
