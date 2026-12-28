"use strict";
// Maker-30 has NO sells: positions hold to settlement. This module
// keeps the old sell-arm shape so stream/API wiring fails safe
// instead of breaking: observe() never fires, submit() always
// rejects definite, autoSellArm() returns null. The API also refuses
// sellArm requests outright; this is defense in depth.
const dz=require("./kalshi-deadzone");
const {fixed}=require("./kalshi-pattern-execution");
function definite(message){return Object.assign(new Error(message),{definite:true});}
const bidOf=(q,side)=>side==="YES"?q.yesBid:10000-q.yesAsk;
const askOf=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
class DeadZoneSellArm{
  constructor({claim,side,qty,cycle,attempt,strategyVersion,
               hitAtMs=null,eligible=null}={}){
    if(strategyVersion!==dz.VERSION)throw definite("SELL_ARM_VERSION");
    if(!claim||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
       !Number.isSafeInteger(claim.exchangeIndex)||claim.exchangeIndex<0||
       !Number.isFinite(Date.parse(claim.closeTime)))throw definite("SELL_ARM_MARKET");
    let qtyUnits;
    try{qtyUnits=fixed(qty,2);}catch{throw definite("SELL_ARM_PARAMS");}
    if(!["YES","NO"].includes(side)||qtyUnits<1||qtyUnits>dz.MAX_CONTRACTS*100||
       !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||
       !Number.isSafeInteger(attempt)||attempt<1||attempt>1000)
      throw definite("SELL_ARM_PARAMS");
    this.claim=claim;this.closeMs=Date.parse(claim.closeTime);
    this.side=side;this.qtyUnits=qtyUnits;this.mode="maker30-hold";
    this.cycle=cycle;this.attempt=attempt;this.strategyVersion=strategyVersion;
    this.peakUnits=null;this.fillUnits=null;this.floorUnits=null;
    this.hitAtMs=hitAtMs;this.eligible=eligible;
    this.lastLe30AtMs=null;this.cross40AtMs=null;this.dt30Ms=null;
    this.autoRepeat=false;
    this.fired=false;this.disarmed=false;
    this.idleReason="MAKER30_HOLD_TO_SETTLEMENT_NO_SELL";
  }
  stop(){}
  disarm(){this.disarmed=true;}
  currentSellLineUnits(){return null;}
  classification(){
    return{hitAtMs:this.hitAtMs,lastLe30AtMs:null,cross40AtMs:null,
      dt30Ms:null,eligible:this.eligible};
  }
  observe(){return null;} // never sells; hold to settlement
  async submit(){throw definite("SELL_DISABLED_MAKER30_HOLD_TO_SETTLEMENT");}
}
function autoSellArm(){return null;}
module.exports={DeadZoneSellArm,Maker30SellArm:DeadZoneSellArm,bidOf,askOf,autoSellArm};
