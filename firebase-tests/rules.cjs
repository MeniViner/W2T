const { initializeTestEnvironment, assertSucceeds, assertFails } = require('@firebase/rules-unit-testing')
const {getDoc, getDocs, doc, setDoc, collection, deleteDoc, writeBatch, Bytes} = require('firebase/firestore')
const assert = require('node:assert/strict')
async function test() {
  assert.match(process.env.FIRESTORE_EMULATOR_HOST || '', /^127\.0\.0\.1:/)
  const env = await initializeTestEnvironment({projectId:'demo-w2t-firebase',
    firestore: {rules:require('node:fs').readFileSync('firestore.rules','utf8')}})
  try {
    const login = (uid, provider='google.com') => env.authenticatedContext(uid,
      {email_verified:true,firebase:{sign_in_provider:provider}}).firestore()
    const a = login('alice'), b = login('bob'), guest = env.unauthenticatedContext().firestore()
    const path = 'users/alice/', hash = 'a'.repeat(64), item = path+'objects/'+hash, head = path+'heads/chat1'
    const put = (db,p,d) => setDoc(doc(db,p),d)
    const part = item+'/parts/0', chunk = {data:Bytes.fromUint8Array(new Uint8Array([1,2]))}
    const config = path+'preferences/settings', tg = path+'preferences/telegram'
    const reader = path+'reader/chat1'
    await assertSucceeds(put(a,reader,{self:'Dana'}))
    await assertSucceeds(put(a,reader,{self:''}))
    await assertFails(put(a,reader,{self:'a'.repeat(257)}))
    await assertFails(put(a,reader,{self:'Lee',phone:'unexpected'}))
    const info = {name:'Example',handle:'abc',last4:'1234',scope:hash}
    await assertSucceeds(put(a,tg,info))
    await assertSucceeds(put(a,config,{data:'{"version":1}'}))
    await assertFails(put(a,tg,{...info,scope:'c'.repeat(64)}))
    await assertFails(put(a,tg,{...info,phone:'123456789'}))
    await assertFails(put(a,config,{data:'okay',token:'bad'}))
    await assertSucceeds(put(a,part,chunk))
    await assertSucceeds(put(a,part,chunk))
    await assertFails(put(a,part,{data:Bytes.fromUint8Array(new Uint8Array([2]))}))
    await assertFails(put(a,item+'/parts/1',{data:Bytes.fromUint8Array(new Uint8Array(393217))}))
    const batch = writeBatch(a)
    batch.set(doc(a,item),{kind:'index-v1',bytes:2})
    batch.set(doc(a,head),{label:hash,generation:1})
    await assertSucceeds(batch.commit())
    await assertSucceeds(getDocs(collection(a,path+'objects')))
    await assertFails(put(a,head,{label:hash,generation:3}))
    await assertFails(put(a,path+'objects/'+'b'.repeat(64),{kind:'media',bytes:5}))
    await assertFails(deleteDoc(doc(a,item)))
    for (const db of [b,guest,login('alice','password')]) {
      for (const key of [item,head,part,tg,config,reader]) {
        await assertFails(getDoc(doc(db,key)))
        await assertFails(put(db,key,{data:'abc'}))
      }
      await assertFails(getDocs(collection(db,path+'objects')))
      await assertFails(getDocs(collection(db,path+'reader')))
    }
    console.log('PASS account isolation, manifest, chunk bounds, immutable link, sign-in provider')
  } finally { await env.cleanup() }
}
test().catch(e=>{console.error(e);process.exitCode=1})
