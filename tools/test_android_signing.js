const test=require("node:test");
const assert=require("node:assert/strict");
const crypto=require("node:crypto");
const handler=require("../api/android-signing.js");
async function invoke(auth,method="POST") {
  const response={statusCode:200,body:null,headers:{}};
  const res={
    setHeader(k,v){response.headers[k]=v;return this},
    status(code){response.statusCode=code;return this},
    json(body){response.body=body;return this}
  };
  await handler({method,headers:auth?{authorization:"Bearer "+auth}:{}},res);
  return response;
}
test("unsigned requests never receive the Android signing key",async()=>{
  const noToken=await invoke(null);
  assert.equal(noToken.statusCode,401);
  assert.deepEqual(noToken.body,{error:"GITHUB_IDENTITY_NOT_AUTHORIZED"});
  const wrongMethod=await invoke(null,"GET");
  assert.equal(wrongMethod.statusCode,405);
});
test("only the verified GitHub workflow on main may retrieve signing materials",async()=>{
  const {publicKey,privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const jwk=publicKey.export({format:"jwk"});
  jwk.kid="test-oidc-2026";jwk.use="sig";
  const now=Math.floor(Date.now()/1000);
  const base={
    iss:"https://token.actions.githubusercontent.com",
    aud:"kalshi-android-release-signing",
    repository:"christensenandrew455-cell/binance-overlay",
    repository_id:"1448862212",
    ref:"refs/heads/main",
    sub:"repo:christensenandrew455-cell/binance-overlay:ref:refs/heads/main",
    workflow_ref:"christensenandrew455-cell/binance-overlay/.github/workflows/build-apk.yml@refs/heads/main",
    event_name:"push",iat:now,exp:now+200
  };
  const createJwt=(claims,signing=privateKey)=>{
    const header=Buffer.from(JSON.stringify({typ:"JWT",alg:"RS256",kid:jwk.kid})).toString("base64url");
    const payload=Buffer.from(JSON.stringify(claims)).toString("base64url");
    const signature=crypto.sign("RSA-SHA256",Buffer.from(header+"."+payload),signing).toString("base64url");
    return header+"."+payload+"."+signature;
  };
  const oldFetch=global.fetch;
  const oldKeystore=process.env.KALSHI_ANDROID_SIGNING_P12_B64;
  const oldPassword=process.env.KALSHI_ANDROID_SIGNING_PASSWORD;
  try {
    global.fetch=async()=>({ok:true,json:async()=>({keys:[jwk]})});
    process.env.KALSHI_ANDROID_SIGNING_P12_B64=Buffer.alloc(2500,5).toString("base64");
    process.env.KALSHI_ANDROID_SIGNING_PASSWORD="test-nonproduction-password-1234567890";
    const valid=await invoke(createJwt(base));
    assert.equal(valid.statusCode,200);
    assert.equal(valid.body.alias,"kalshi-release");
    assert.equal(valid.body.pkcs12Base64,process.env.KALSHI_ANDROID_SIGNING_P12_B64);
    const wrongRepo=await invoke(createJwt({...base,repository:"attacker/repo"}));
    assert.equal(wrongRepo.statusCode,401);
    const wrongBranch=await invoke(createJwt({...base,ref:"refs/heads/test"}));
    assert.equal(wrongBranch.statusCode,401);
    const wrongWorkflow=await invoke(createJwt({...base,workflow_ref:"attacker.yml"}));
    assert.equal(wrongWorkflow.statusCode,401);
    const wrongAudience=await invoke(createJwt({...base,aud:"other-audience"}));
    assert.equal(wrongAudience.statusCode,401);
    const wrongSignature=await invoke(createJwt(base,crypto.generateKeyPairSync("rsa",{modulusLength:2048}).privateKey));
    assert.equal(wrongSignature.statusCode,401);
    const expired=await invoke(createJwt({...base,exp:now-120}));
    assert.equal(expired.statusCode,401);
  }finally {
    global.fetch=oldFetch;
    for(const [name,value] of [
      ["KALSHI_ANDROID_SIGNING_P12_B64",oldKeystore],
      ["KALSHI_ANDROID_SIGNING_PASSWORD",oldPassword]
    ]){if(value===undefined) delete process.env[name];else process.env[name]=value;}
  }
});
