"use strict";
// Read-only research model. Integer price units = $0.0001; cash = microdollars.
// Full contract quantities, conservative cent-rounded fees, no order API.
const START=1000000, STAKE=100000;
const LEVELS=Object.freeze(Array.from({length:20},(_,i)=>(i+1)*10)); // 0.1c..2.0c
const fee=(p,n)=>Math.ceil(7*n*p*(10000-p)/100000000)*10000;
const cost=(p,n)=>p*n*100+fee(p,n);
function quantity(p,budget,depth){
 let n=Math.min(Math.floor(budget/(p*100)),Math.floor(depth));
 while(n>0&&cost(p,n)>budget)n--;
 return n;
}
class PaperExperiment {
 constructor({delayMs=250,sellDelayMs=250,emit=()=>{}}={}){
  this.cash=START;this.delayMs=delayMs;this.sellDelayMs=sellDelayMs;this.emit=emit;
  this.positions=new Map();this.pending=new Map();this.stats=new Map();this.last=new Map();
 }
 stat(level){if(!this.stats.has(level))this.stats.set(level,{attempts:0,missed:0,entries:0,quoteTouches:0,exits:0,expired:0,pnlMicros:0});return this.stats.get(level);}
 locked(level){const s=this.stat(level);return s.exits+s.expired>=10&&s.pnlMicros<=0;}
 log(type,data){this.emit({type,...data,cashMicros:this.cash});}
 // Received time, not exchange time, controls decisions. Side-specific book size must exist.
 observe(q){
  const {ticker,receivedAt:t,closeAt}=q;
  if(!Number.isSafeInteger(t)||!Number.isSafeInteger(closeAt)||t>=closeAt||closeAt-t>120000)return;
  if(!Number.isSafeInteger(q.exchangeAt)||t-q.exchangeAt>1000||q.exchangeAt-t>1000)return;
  const old=this.last.get(ticker);
  if(old&&t<old.receivedAt)return;
  this.last.set(ticker,q);
  const p=this.positions.get(ticker);
  if(p){
   const b=q[p.side];
   if(t>=p.sellAt&&b?.bid>=p.level*2&&!p.touched){p.touched=true;this.stat(p.level).quoteTouches++;this.log("target_touch",{ticker,level:p.level,t});}
   // Quote-cross proxy only, not a claim that a real resting order filled.
   if(t>=p.sellAt&&b?.bid>p.level*2&&b.bidSize>=p.n){
    const revenue=p.level*2*p.n*100-fee(p.level*2,p.n);
    this.cash+=revenue;const s=this.stat(p.level);s.exits++;s.pnlMicros+=revenue-p.paid;
    this.positions.delete(ticker);this.log("paper_exit",{ticker,level:p.level,t,n:p.n,pnlMicros:revenue-p.paid});
   }
   return;
  }
  const wait=this.pending.get(ticker);
  if(wait){
   if(t<wait.due)return;
   this.pending.delete(ticker);
   const b=q[wait.side],s=this.stat(wait.level);
   if(t-wait.due>1000||!b||b.ask!==wait.level||!Number.isFinite(b.askSize)||this.locked(wait.level)||this.cash<STAKE){
    s.missed++;this.log("entry_missed",{ticker,level:wait.level,t});return;
   }
   const n=quantity(wait.level,Math.min(STAKE,this.cash),b.askSize);
   if(!n){s.missed++;return;}
   const paid=cost(wait.level,n);this.cash-=paid;s.entries++;
   this.positions.set(ticker,{...wait,n,paid,sellAt:t+this.sellDelayMs,touched:false,closeAt});
   this.log("paper_entry",{ticker,level:wait.level,t,n,paidMicros:paid,signalAt:wait.signalAt,sellAt:t+this.sellDelayMs});
   return;
  }
  if(this.cash<STAKE)return;
  const side=q.yes?.ask!=null&&(q.no?.ask==null||q.yes.ask<=q.no.ask)?"yes":"no";
  const b=q[side],level=b?.ask;
  if(!LEVELS.includes(level)||!Number.isFinite(b.askSize)||b.askSize<1||this.locked(level))return;
  // Only an observed transition into the level; unchanged book updates don't retry.
  if(old?.[side]?.ask===level)return;
  this.stat(level).attempts++;
  this.pending.set(ticker,{level,side,signalAt:t,due:t+this.delayMs,closeAt});
  this.log("signal",{ticker,side,level,t,closeAt});
 }
 expire(ticker,at,reason="unfilled_at_close"){
  const pending=this.pending.get(ticker);
  if(pending){this.stat(pending.level).missed++;this.pending.delete(ticker);}
  const p=this.positions.get(ticker);
  if(p){
   const s=this.stat(p.level);s.expired++;s.pnlMicros-=p.paid;
   this.positions.delete(ticker);
   // No settlement credit without authoritative result; mark worst-case explicitly.
   this.log("paper_worst_case",{ticker,level:p.level,t:at,reason,pnlMicros:-p.paid});
  }
  this.last.delete(ticker);
 }
 report(){return {mode:"paper_only",cashMicros:this.cash,openRiskMicros:[...this.positions.values()].reduce((a,p)=>a+p.paid,0),pending:this.pending.size,levels:LEVELS.map(level=>({entryCents:level/100,targetCents:level/50,...this.stat(level),paused:this.locked(level)}))};}
}
module.exports={PaperExperiment,fee,cost,quantity,LEVELS,START,STAKE};
